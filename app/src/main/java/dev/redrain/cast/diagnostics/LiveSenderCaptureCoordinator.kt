package dev.redrain.cast.diagnostics

import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class LiveSenderCaptureState internal constructor(
    val owner: Any, val captureEpoch: Long, val captureId: String, val state: State
) {
    enum class State { ACTIVE, DRAINING, RETIRED }
    val revision: Int get() = state.ordinal + 1
    val collecting: Boolean get() = state == State.ACTIVE
}

internal interface LiveSenderWork : AutoCloseable {
    interface Ticket { fun cancel() }
    fun schedule(delayNs: Long, action: () -> Unit): Ticket
    fun sample(action: () -> Unit): Boolean
    fun lane(action: () -> Unit): Boolean
    fun reader(action: () -> Unit): Boolean
    fun cleanup(action: () -> Unit): Boolean
}

internal interface LiveSenderLane : AutoCloseable {
    fun write(bytes: ByteArray, deadlineNs: Long)
    fun readHandshake(deadlineNs: Long): ByteArray
    fun readFrame(deadlineNs: Long): ByteArray
}

internal interface LiveSenderTransport {
    fun connect(cast: LiveSenderSessions.Admitted, deadlineNs: Long, valid: () -> Boolean): LiveSenderLane
}

/** Real transport is only entered through an explicit runtime gate; constructors perform no I/O. */
internal class LiveSenderCaptureCoordinator(
    private val recorder: DiagnosticRecorder,
    private val sessions: LiveSenderSessions,
    private val consentValid: () -> Boolean,
    private val clock: () -> Long = System::nanoTime,
    private val runtimeEnabled: () -> Boolean = { LiveSummaryFeature.available },
    suppliedWork: LiveSenderWork? = null,
    suppliedTransport: LiveSenderTransport? = null,
    private val onCaptureState: (LiveSenderCaptureState) -> Unit = {}
) : AutoCloseable {
    private val work = suppliedWork ?: BoundedLiveSenderWork(runtimeEnabled)
    private val transport = suppliedTransport ?: NativeLiveSenderTransport(work, clock, runtimeEnabled)
    private val lock = Any()
    private var active: Attempt? = null
    private val retirementRegistration: AutoCloseable
    @Volatile private var closed = false

    private class Attempt(
        val cast: LiveSenderSessions.Admitted, val owner: AtomicBoolean,
        val reservation: DiagnosticRecorder.LiveReservation, val epoch: Long,
        val pairId: String, val connectionValid: () -> Boolean
    ) {
        @Volatile var lane: LiveSenderLane? = null
        @Volatile var capture: LiveCaptureSession? = null
        var binding: LiveSummaryWire.Binding? = null
        var senderCursor = 0L
        @Volatile var committed = false
        val reportedState = AtomicInteger()
        @Volatile var closeCollector: (() -> Unit)? = null
        val cleanupQueued = AtomicBoolean()
        val released = AtomicBoolean()
        val pumpPending = AtomicBoolean()
        var pump: LiveSenderWork.Ticket? = null
        var heartbeat: LiveSenderWork.Ticket? = null
        var watchdog: LiveSenderWork.Ticket? = null
    }

    init {
        retirementRegistration = sessions.onRetirement { cast ->
            synchronized(lock) { active?.takeIf { it.cast === cast } }?.let(::dispatchCleanup)
        }
    }

    fun protocol(acceptedNs: Long, connectionValid: () -> Boolean): LiveCollectorProtocol =
        protocol(acceptedNs, connectionValid, consentValid)

    fun protocol(
        acceptedNs: Long, connectionValid: () -> Boolean, consentFence: () -> Boolean
    ): LiveCollectorProtocol {
        lateinit var engine: LiveCollectorProtocol
        engine = LiveCollectorProtocol(recorder.clockId, object : LiveCastAttachment {
            override fun inspect(): LiveCastIdentity {
                if (!runtimeEnabled() || !consentValid() || !connectionValid() || !consentFence())
                    throw DiagnosticError("PERMISSION_REQUIRED")
                val cast = sessions.admitted()
                if (sessions.endpoint(cast, clock()) == null) throw DiagnosticError("STATE_UNAVAILABLE")
                return sessions.identity(cast, recorder.clockId)
            }
            override fun attach(deadlineNs: Long, expected: LiveCastIdentity): LiveCaptureSession =
                attachCurrent(deadlineNs, expected) { connectionValid() && consentFence() }.also {
                    matching(it).closeCollector = engine::close
                }
            override fun attached(capture: LiveCaptureSession) {
                val attempt = matching(capture)
                notifyState(attempt, LiveSenderCaptureState.State.ACTIVE)
                if (!work.reader { receive(attempt) }) throw DiagnosticError("ATTACH_UNCONFIRMED")
                armPump(attempt)
                armHeartbeat(attempt)
                armWatchdog(attempt)
            }
            override fun enqueueFinalSample(capture: LiveCaptureSession): Boolean {
                val attempt = matching(capture)
                notifyState(attempt, LiveSenderCaptureState.State.DRAINING)
                return work.sample {
                    if (valid(attempt)) try {
                        recorder.prepareLiveSummaryStop(attempt.reservation.captureId)
                        // A bounded asynchronous request, never wait on a media worker.
                        recorder.end(attempt.reservation.captureId, "requested")
                        pump(attempt, draining = true)
                    } catch (_: Exception) { fail(attempt) }
                }
            }
            override fun enqueueReceiverStop(capture: LiveCaptureSession): Boolean {
                val attempt = matching(capture)
                armWatchdog(attempt)
                return work.lane {
                    if (valid(attempt)) try { sendControl(attempt, "STOP") }
                    catch (_: Exception) { fail(attempt) }
                }
            }
            override fun detached(capture: LiveCaptureSession) {
                synchronized(lock) { active?.takeIf { it.capture === capture } }?.let(::release)
            }
        }, { !closed && consentValid() && consentFence() && connectionValid() }, clock, acceptedNs)
        return engine
    }

    private fun valid(attempt: Attempt): Boolean =
        !closed && attempt.owner.get() && consentValid() && attempt.connectionValid() &&
            sessions.isCurrent(attempt.cast) && sessions.endpoint(attempt.cast, clock()) != null &&
            synchronized(lock) { active === attempt }

    private fun matching(capture: LiveCaptureSession): Attempt =
        synchronized(lock) { active?.takeIf { it.capture === capture } }
            ?: throw DiagnosticError("STATE_UNAVAILABLE")

    private fun before(attempt: Attempt, deadlineNs: Long) {
        if (!valid(attempt)) throw DiagnosticError("SESSION_ENDED")
        if (clock() >= deadlineNs) throw DiagnosticError("ATTACH_UNCONFIRMED")
    }

    private fun attachCurrent(deadlineNs: Long, expected: LiveCastIdentity,
                              connectionValid: () -> Boolean): LiveCaptureSession {
        if (!consentValid()) throw DiagnosticError("PERMISSION_REQUIRED")
        val cast = sessions.admitted()
        sessions.commitExpected(cast, expected, recorder.clockId) {}
        // Reserve credentials even for local BUSY, disabled-runtime and missing-capability failures.
        val epoch = cast.epochs.reserveSenderAttempt()
        val attachToken = LiveCredentials.freshAttachToken()
        val pair = UUID.randomUUID().toString()
        if (!runtimeEnabled()) throw DiagnosticError("STATE_UNAVAILABLE")
        if (sessions.endpoint(cast, clock()) == null) throw DiagnosticError("ATTACH_UNCONFIRMED")
        val owner = AtomicBoolean(true)
        if (closed || !consentValid() || !connectionValid()) throw DiagnosticError("PERMISSION_REQUIRED")
        val attempt = sessions.commitExpected(cast, expected, recorder.clockId) {
            synchronized(lock) {
                if (closed) throw DiagnosticError("PERMISSION_REQUIRED")
                if (active != null) throw DiagnosticError("BUSY")
                val reservation = try { recorder.reserveLiveSummary("sender", cast.session, owner, liveConsent = true) }
                catch (error: DiagnosticError) {
                    if (error.code in setOf("CAPTURE_ACTIVE", "RETAINED_CAPTURE_EXISTS"))
                        throw DiagnosticError("BUSY")
                    throw error
                }
                Attempt(cast, owner, reservation, epoch, pair, connectionValid).also { active = it }
            }
        }
        try {
            before(attempt, deadlineNs)
            val lane = transport.connect(cast, deadlineNs) { valid(attempt) }
            attempt.lane = lane
            before(attempt, deadlineNs)
            val hello = JSONObject().put("role", "diagnostic-live").put("version", 1)
                .put("pairId", pair).put("captureEpoch", epoch.toString())
                .put("ownerToken", cast.mediaOwnerToken).put("attachToken", attachToken).put("leaseMs", 60_000)
                .put("expected", expected.json())
            sessions.commitExpected(cast, expected, recorder.clockId) {}
            lane.write(LiveSummaryWire.encodeHandshake(1, cast.session, hello), deadlineNs)
            val ack = LiveSummaryWire.decodeHandshake(lane.readHandshake(deadlineNs), cast.session)
            if (ack.type == 5) throw DiagnosticError(ack.payload.getString("code"))
            val provisional = LiveSummaryWire.Binding(pair, epoch, cast.session, "provisional", "provisional", "receiver")
            LiveSummaryWire.validateHandshakeBinding(ack, provisional)
            require(ack.payload.opt("state") == "reserved")
            before(attempt, deadlineNs)
            val attach = JSONObject().put("v", 1).put("type", "ATTACH").put("session", cast.session.toString())
                .put("pairId", pair).put("captureEpoch", epoch.toString()).put("attachToken", attachToken)
                .put("leaseMs", 60_000)
                .put("expected", expected.json())
            sessions.commitExpected(cast, expected, recorder.clockId) {}
            lane.write(LiveSummaryWire.encodeLengthFrame(attach), deadlineNs)
            val ready = LiveSummaryWire.decodeLengthFrame(lane.readFrame(deadlineNs))
            val binding = LiveSummaryWire.Binding(pair, epoch, cast.session,
                LiveSummaryWire.identifier(ready.opt("captureId")), LiveSummaryWire.identifier(ready.opt("clockId")), "receiver")
            if (binding.clockId != expected.peer.receiverClockId) throw DiagnosticError("PROTOCOL")
            val receiverTracks = LiveSummaryWire.validateReady(ready, binding)
            val combined = cast.applicability.combine(LiveTrackApplicability(receiverTracks.video, receiverTracks.audio))
            before(attempt, deadlineNs)
            attempt.binding = binding
            val capture = LiveCaptureSession(pair, epoch, cast.session,
                LiveCaptureSession.Source(attempt.reservation.captureId, recorder.clockId),
                LiveCaptureSession.Source(binding.captureId, binding.clockId), combined,
                { valid(attempt) }, clock, deadlineNs,
                commitSource = { committedNs ->
                    if (!valid(attempt)) throw DiagnosticError("SESSION_ENDED")
                    sessions.commitExpected(cast, expected, recorder.clockId) {
                        if (!localCurrent(attempt)) throw DiagnosticError("SESSION_ENDED")
                        recorder.commitLiveReservation(attempt.reservation, committedNs = committedNs,
                            applicability = combined, queueSources = cast.queueSources)
                        attempt.committed = true
                    }
                },
                renewSource = { committedNs ->
                    if (!valid(attempt)) throw DiagnosticError("SESSION_ENDED")
                    sessions.commit(cast) {
                        if (!localCurrent(attempt)) throw DiagnosticError("SESSION_ENDED")
                        recorder.commitLiveLease(attempt.reservation.captureId, committedNs)
                    }
                },
                stopSource = { committedNs, deadlineNs ->
                    if (!valid(attempt)) throw DiagnosticError("SESSION_ENDED")
                    sessions.commit(cast) {
                        if (!localCurrent(attempt)) throw DiagnosticError("SESSION_ENDED")
                        recorder.fenceLiveSummaryAdmissions(attempt.reservation.captureId, committedNs, deadlineNs)
                    }
                })
            attempt.capture = capture
            return capture
        } catch (error: Exception) {
            release(attempt)
            throw when (error) {
                is DiagnosticError -> error
                is IllegalArgumentException -> DiagnosticError("PROTOCOL")
                else -> DiagnosticError("IO_ERROR")
            }
        }
    }

    private fun pump(attempt: Attempt, draining: Boolean = false) {
        val capture = attempt.capture ?: return
        val pages = if (draining) (DiagnosticRecorder.MAX_RECORDS + 31) / 32 else 1
        repeat(pages) {
            if (!valid(attempt) || !capture.responseFence()) { release(attempt); return }
            if (capture.state != LiveCaptureSession.State.ACTIVE &&
                capture.state != LiveCaptureSession.State.DRAINING) return
            val page = recorder.liveLaneSnapshot(attempt.reservation.captureId, attempt.senderCursor, 32)
            page.records.forEach { bytes ->
                if (!valid(attempt) || !capture.responseFence()) return
                val record = LiveSummaryWire.decodeObject(bytes, 2048, 7)
                if (record.getString("kind") == "diagnostic_stopped") {
                    if (!page.terminalPinned || !capture.admitLoss("sender", page.watermarks)) return
                }
                capture.admitRecord("sender", record)
                // Consume each source cursor, including activity excluded by its local STOP fence.
                attempt.senderCursor = record.getString("seq").toLong()
            }
            if (capture.state == LiveCaptureSession.State.ACTIVE) capture.admitLoss("sender", page.watermarks)
            if (!page.hasMore) return
        }
    }

    private fun receive(attempt: Attempt) {
        try {
            val capture = checkNotNull(attempt.capture)
            val binding = checkNotNull(attempt.binding)
            val mask = LiveSummaryWire.TrackApplicability(capture.applicability.video, capture.applicability.audio)
            while (valid(attempt) && capture.responseFence()) {
                val frame = checkNotNull(attempt.lane).readFrame(capture.readDeadlineNs())
                if (!valid(attempt)) break
                val value = LiveSummaryWire.decodeLengthFrame(frame)
                LiveSummaryWire.validateLane(value, binding, mask)
                when (value.getString("type")) {
                    "LOSS" -> capture.admitLoss("receiver", value.getJSONArray("watermarks"))
                    "RECORD" -> capture.admitRecord("receiver", value.getJSONObject("record"))
                    else -> throw DiagnosticError("PROTOCOL")
                }
            }
        } catch (_: Exception) { fail(attempt) }
    }

    private fun sendControl(attempt: Attempt, type: String) {
        val capture = checkNotNull(attempt.capture)
        if (!valid(attempt) || !capture.responseFence()) return
        val binding = checkNotNull(attempt.binding)
        val value = JSONObject().put("v", 1).put("type", type).put("session", binding.session.toString())
            .put("pairId", binding.pairId).put("captureEpoch", binding.captureEpoch.toString())
            .put("captureId", binding.captureId)
        checkNotNull(attempt.lane).write(LiveSummaryWire.encodeLengthFrame(value), capture.readDeadlineNs())
    }

    private fun armPump(attempt: Attempt) {
        attempt.pump = work.schedule(5_000_000_000L) {
            if (!valid(attempt)) { release(attempt); return@schedule }
            if (attempt.capture?.state == LiveCaptureSession.State.ACTIVE &&
                attempt.pumpPending.compareAndSet(false, true)) {
                if (!work.sample {
                    try { pump(attempt) } catch (_: Exception) { fail(attempt) }
                    finally { attempt.pumpPending.set(false) }
                }) attempt.pumpPending.set(false)
            }
            if (valid(attempt)) armPump(attempt)
        }
    }

    private fun armHeartbeat(attempt: Attempt) {
        attempt.heartbeat = work.schedule(20_000_000_000L) {
            if (!valid(attempt)) { release(attempt); return@schedule }
            if (!work.lane {
                try { sendControl(attempt, "HEARTBEAT") } catch (_: Exception) { fail(attempt) }
            }) { fail(attempt); return@schedule }
            if (valid(attempt)) armHeartbeat(attempt)
        }
    }

    private fun armWatchdog(attempt: Attempt) {
        val capture = attempt.capture ?: return
        val remaining = try { liveQueueAgeNs(capture.watchdogDeadlineNs(), clock()) }
        catch (_: DiagnosticError) { null }
        if (remaining == null || remaining == 0L) { fail(attempt); return }
        attempt.watchdog?.cancel()
        attempt.watchdog = work.schedule(remaining) {
            if (!valid(attempt) || !capture.tick()) release(attempt)
            else armWatchdog(attempt)
        }
    }

    private fun fail(attempt: Attempt) = release(attempt)

    private fun localCurrent(attempt: Attempt): Boolean =
        !closed && attempt.owner.get() && attempt.cast.alive.get() &&
            synchronized(lock) { active === attempt }

    private fun notifyState(attempt: Attempt, state: LiveSenderCaptureState.State) {
        if (!attempt.committed) return
        if (state == LiveSenderCaptureState.State.ACTIVE && !attempt.owner.get()) return
        val revision = state.ordinal + 1
        while (true) {
            val previous = attempt.reportedState.get()
            if (previous >= revision) return
            if (attempt.reportedState.compareAndSet(previous, revision)) break
        }
        // Consumers fence exact capture identity and revision; callbacks never run under cast locks.
        try {
            onCaptureState(LiveSenderCaptureState(attempt.cast.owner, attempt.epoch,
                attempt.reservation.captureId, state))
        } catch (_: Exception) {
            android.util.Log.e("RemoteDiagnostics", "Live capture observer failed")
        }
    }

    /** Revocation must be called by the process-only consent owner, never by a media thread. */
    fun revoke() { synchronized(lock) { active }?.let(::dispatchCleanup) }

    private fun dispatchCleanup(attempt: Attempt) {
        // This atomic alone immediately invalidates every pending source/response/transport fence.
        attempt.owner.set(false)
        notifyState(attempt, LiveSenderCaptureState.State.RETIRED)
        if (!attempt.cleanupQueued.compareAndSet(false, true)) return
        if (!work.cleanup {
            release(attempt)
            if (closed) work.close()
        }) android.util.Log.e("RemoteDiagnostics", "Live cleanup admission failed")
    }

    private fun release(attempt: Attempt) {
        attempt.owner.set(false)
        notifyState(attempt, LiveSenderCaptureState.State.RETIRED)
        if (!attempt.released.compareAndSet(false, true)) return
        val closeCollector = synchronized(attempt) {
            attempt.closeCollector.also { attempt.closeCollector = null }
        }
        attempt.capture?.retire()
        attempt.pump?.cancel()
        attempt.heartbeat?.cancel()
        attempt.watchdog?.cancel()
        try { attempt.lane?.close() } catch (_: Exception) { /* No cast cleanup. */ }
        recorder.releaseLiveReservation(attempt.reservation)
        recorder.retireLiveCapture(attempt.reservation.captureId, attempt.owner)
        synchronized(lock) { if (active === attempt) active = null }
        closeCollector?.invoke()
    }

    override fun close() {
        closed = true
        retirementRegistration.close()
        val attempt = synchronized(lock) { active }
        if (attempt == null) work.close() else dispatchCleanup(attempt)
    }
}

private class BoundedLiveSenderWork(private val enabled: () -> Boolean) : LiveSenderWork {
    private var samples: ThreadPoolExecutor? = null
    private var writes: ThreadPoolExecutor? = null
    private var cleanup: ThreadPoolExecutor? = null
    private var timers: java.util.concurrent.ScheduledExecutorService? = null
    private val reading = AtomicBoolean()
    private var closed = false

    @Synchronized private fun initialize() {
        check(!closed && enabled())
        if (timers != null) return
        samples = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1))
        writes = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1))
        cleanup = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1))
        timers = ScheduledThreadPoolExecutor(1).apply {
            removeOnCancelPolicy = true
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        }
    }
    override fun schedule(delayNs: Long, action: () -> Unit): LiveSenderWork.Ticket {
        require(delayNs >= 0)
        initialize()
        val future = checkNotNull(timers).schedule(action, delayNs, TimeUnit.NANOSECONDS)
        return object : LiveSenderWork.Ticket { override fun cancel() { future.cancel(false) } }
    }
    private fun enqueue(sample: Boolean, action: () -> Unit): Boolean = try {
        initialize()
        checkNotNull(if (sample) samples else writes).execute(action)
        true
    } catch (_: java.util.concurrent.RejectedExecutionException) { false }
      catch (_: IllegalStateException) { false }
    override fun sample(action: () -> Unit) = enqueue(true, action)
    override fun lane(action: () -> Unit) = enqueue(false, action)
    override fun cleanup(action: () -> Unit): Boolean = try {
        synchronized(this) {
            if (cleanup == null) initialize()
            checkNotNull(cleanup).execute(action)
        }
        true
    } catch (_: java.util.concurrent.RejectedExecutionException) { false }
      catch (_: IllegalStateException) { false }
    override fun reader(action: () -> Unit): Boolean {
        initialize()
        if (!reading.compareAndSet(false, true)) return false
        try {
            Thread({
                try { action() } finally { reading.set(false) }
            }, "live-sender-lane").apply { isDaemon = true; start() }
        } catch (_: Exception) { reading.set(false); return false }
        return true
    }
    @Synchronized override fun close() {
        closed = true
        samples?.shutdownNow()
        writes?.shutdownNow()
        cleanup?.shutdown()
        timers?.shutdownNow()
    }
}

private class NativeLiveSenderTransport(
    private val work: LiveSenderWork, private val clock: () -> Long, private val enabled: () -> Boolean
) : LiveSenderTransport {
    override fun connect(
        cast: LiveSenderSessions.Admitted, deadlineNs: Long, valid: () -> Boolean
    ): LiveSenderLane {
        check(enabled() && valid())
        val capability = cast.capability ?: throw DiagnosticError("ATTACH_UNCONFIRMED")
        val endpoint = capability.current(cast.castSocket, cast.owner, clock())
            ?: throw DiagnosticError("ATTACH_UNCONFIRMED")
        val address = cast.receiverIp.address.fold(0L) { total, byte -> (total shl 8) or (byte.toLong() and 255L) }
        require(endpoint.address == address && endpoint.port in 1..65535)
        val socket = when (val result = capability.connectDiagnostic(
            cast.castSocket, cast.owner, endpoint, deadlineNs, valid)) {
            is LiveBindingResult.Ready -> result.value
            is LiveBindingResult.Unavailable -> {
                android.util.Log.w("RemoteDiagnostics", "Live diagnostic unavailable: ${result.reason}")
                throw DiagnosticError("ATTACH_UNCONFIRMED")
            }
        }
        val lane = LiveNativeSenderLane(socket, work, clock, valid)
        try {
            lane.bounded(deadlineNs) {
                require(socket.listenerIdentity == null && socket.remoteAddress == address &&
                    socket.remotePort == endpoint.port && socket.localAddress != 0L &&
                    socket.localPort in 1..65535)
            }
            return lane
        } catch (error: Exception) { lane.close(); throw error }
    }
}

internal class LiveNativeSenderLane(
    private val socket: LiveNativeDuplex,
    private val work: LiveSenderWork,
    private val clock: () -> Long,
    private val valid: () -> Boolean
) : LiveSenderLane {
    private val open = AtomicBoolean(true)
    private val writeLock = Any()
    private var lastNow = clock()
    private fun checkDeadline(deadlineNs: Long) {
        if (!valid()) throw IOException("Diagnostic fenced")
        synchronized(this) {
            val now = clock()
            if (!open.get() || !socket.isOpen() ||
                liveQueueAgeNs(now, lastNow) == null || now >= deadlineNs)
                throw IOException("Diagnostic fenced")
            lastNow = now
        }
    }
    fun <T> bounded(deadlineNs: Long, action: () -> T): T {
        checkDeadline(deadlineNs)
        val delay = Math.subtractExact(deadlineNs, clock())
        if (delay <= 0) throw IOException("Diagnostic deadline")
        val pending = AtomicBoolean(true)
        val watchdog = work.schedule(delay) {
            if (pending.compareAndSet(true, false)) close()
        }
        return try { action().also { checkDeadline(deadlineNs) } }
        finally { pending.set(false); watchdog.cancel() }
    }
    override fun write(bytes: ByteArray, deadlineNs: Long) = synchronized(writeLock) {
        require(bytes.size in 1..16_424)
        val watchdog = minOf(deadlineNs, Math.addExact(clock(), 2_000_000_000L))
        bounded(watchdog) {
            var offset = 0
            while (offset < bytes.size) {
                checkDeadline(watchdog)
                val count = socket.write(bytes, offset, bytes.size - offset, watchdog, valid)
                require(count in 0..(bytes.size - offset))
                offset += count
            }
        }
    }
    private fun read(size: Int, deadlineNs: Long): ByteArray {
        require(size in 1..16_424)
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            checkDeadline(deadlineNs)
            val count = socket.read(bytes, offset, size - offset, deadlineNs, valid)
            require(count in -1..(size - offset))
            if (count < 0) throw IOException("Diagnostic EOF")
            offset += count
        }
        checkDeadline(deadlineNs)
        return bytes
    }
    override fun readHandshake(deadlineNs: Long): ByteArray = bounded(deadlineNs) {
        val header = read(40, deadlineNs)
        val length = ByteBuffer.wrap(header, 8, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        require(length in 1..16_384L)
        header + read(length.toInt(), deadlineNs)
    }
    override fun readFrame(deadlineNs: Long): ByteArray = bounded(deadlineNs) {
        val first = read(1, deadlineNs)
        val frameDeadline = minOf(deadlineNs, Math.addExact(clock(), 5_000_000_000L))
        bounded(frameDeadline) {
            val header = first + read(3, frameDeadline)
            val length = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
            require(length in 1..16_384L)
            header + read(length.toInt(), frameDeadline)
        }
    }
    override fun close() {
        if (open.compareAndSet(true, false)) socket.close()
    }
}
