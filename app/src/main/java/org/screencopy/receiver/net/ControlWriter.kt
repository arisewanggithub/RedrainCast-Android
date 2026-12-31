package org.screencopy.receiver.net

import dev.redrain.cast.diagnostics.IncidentEvidence
import dev.redrain.cast.diagnostics.TelemetryRegistry
import dev.redrain.cast.diagnostics.TelemetryTerminalBudget
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Wire
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.boolean
import org.screencopy.receiver.media.QueueCongestionException
import org.screencopy.receiver.media.QueueLimit
import org.screencopy.receiver.media.QueuePressure
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.net.Socket
import java.util.concurrent.locks.LockSupport

internal class ControlWriter(
    private val socket: Socket,
    private val written: (Message) -> Unit,
    private val failed: (String) -> Unit,
    private val writeFrame: (Socket, Message) -> Unit = { target, message -> Wire.write(target.outputStream, message) },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    observed: (Message, Boundary, Int, Int, Long) -> Unit = { _, _, _, _, _ -> },
    private val closeTransport: () -> Unit = { socket.close() },
    private val beforeTrackPoll: () -> Unit = {},
    private val beforeOrdinaryWrite: (Message) -> Unit = {},
    private val claimSessionAccept: () -> Boolean = { true },
    private val beforeTrackOffer: () -> Unit = {},
    private val beforeIdleWaitForTests: () -> Unit = {},
    private val afterCloseFenceForTests: () -> Unit = {},
    private val controlObservation: ReceiverControlObservation.Connection? = null,
    private val queuedForTests: ((Message) -> Unit)? = null,
    private val setupTrace: SetupTrace? = null,
    private val prepareFrame: (Message) -> Message = { it },
    private val afterFrameWrite: (Socket, Message) -> Unit = { _, _ -> }
) : AutoCloseable {
    enum class Boundary { ENQUEUED, WRITING, WRITTEN, CANCELLED, FAILED }
    enum class TelemetryAdmission { ACCEPTED, REPLACED, REJECTED }
    companion object {
        private val deadlines = Executors.newSingleThreadScheduledExecutor {
            Thread(it, "control-terminal-deadline").apply { isDaemon = true }
        }
        fun observeReadyBoundary(message: Message, boundary: Boundary) {
            if (message.type != Type.STREAM_READY) return
            val stage = when (boundary) {
                Boundary.ENQUEUED -> IncidentEvidence.Stage.READY_ENQUEUED
                Boundary.WRITING -> IncidentEvidence.Stage.READY_WRITING
                Boundary.WRITTEN -> IncidentEvidence.Stage.READY_WRITTEN
                Boundary.CANCELLED -> IncidentEvidence.Stage.READY_CANCELLED
                Boundary.FAILED -> IncidentEvidence.Stage.READY_WRITE_FAILED
            }
            TelemetryRegistry.evidence("receiver", message.session, message.track,
                message.generation.toInt(), stage)
        }
    }
    private val observationSubscriber = observed
    private val observerMetrics = ControlObserverMetrics()
    internal fun retirementLoss(): Pair<Long, Long> =
        observerMetrics.snapshot().let { it.dropped to it.uncertain }
    internal fun retirementMetrics(): ControlObserverMetrics = observerMetrics
    internal fun sealRetirementMetrics(): ControlObserverMetrics.Snapshot = observerMetrics.seal()
    private fun observed(message: Message, boundary: Boundary, packets: Int, bytes: Int, oldest: Long) {
        ControlRetirementObserver.offer(observerMetrics) {
            try { observationSubscriber(message, boundary, packets, bytes, oldest) } catch (_: Exception) { }
        }
    }
    private fun retirementObserved(message: Message, boundary: Boundary, packets: Int, bytes: Int, oldest: Long) {
        observed(message, boundary, packets, bytes, oldest)
    }
    private fun uncertainEvidence() { observerMetrics.uncertain() }
    // Track callers notify only after releasing their publication lock.
    fun queueAdmittedForTests(message: Message) { queuedForTests?.invoke(message) }
    private class OrdinaryPublication(val message: Message, val packets: Int, val bytes: Int,
                                      val oldest: Long, val current: () -> Boolean, val traceFrame: Long) {
        val journal = TrackControlPublication(message, current, {})
        var retired = false
        var started = false
    }
    private data class Cancellations(val entries: List<OrdinaryPublication>, val packets: Int, val bytes: Int)
    private val queue = ArrayBlockingQueue<OrdinaryPublication>(64)
    private var queuedBytes = 0
    private var queuedPackets = 0
    private val admittedAt = java.util.IdentityHashMap<OrdinaryPublication, Long>()
    @Volatile private var terminal: Type? = null
    private var telemetry: Message? = null
    private var telemetryTraceFrame = 0L
    private data class TerminalTransaction(
        val type: Type, val final: Message?, val deadlineMs: Long,
        val terminal: (Boolean) -> Message, val finalResult: (Boolean) -> Unit, val bounded: Boolean,
        val finished: AtomicBoolean, val watchdog: java.util.concurrent.ScheduledFuture<*>?
    ) {
        fun cancelWatchdog() {
            finished.set(true)
            watchdog?.cancel(false)
        }
    }
    private var transaction: TerminalTransaction? = null
    private var terminalReservation: Any? = null
    private val telemetryInFlight = AtomicReference<Message?>()
    private val accepting = AtomicBoolean(true)
    private val trackQueues = Array(2) { TrackControlQueue() }
    @Volatile private var trackPublishing = true
    private val trackAdmissions = Array(2) { AtomicInteger() }
    @Volatile private var trackInFlight: TrackControlPublication? = null
    private var ordinaryInFlight: OrdinaryPublication? = null
    private var nextTrack = 0
    @Volatile private var writingSince = 0L
    private val observationProducer = controlObservation?.producer()
    private val helloWritten = controlObservation?.let { java.util.concurrent.CompletableFuture<Void>() }
    private val thread = Thread({
        try { loop() }
        catch (error: Throwable) { controlObservation?.fail(); throw error }
        finally {
            helloWritten?.takeUnless { it.isDone }?.completeExceptionally(
                java.io.IOException("HELLO writer retired before successful completion"))
            observationProducer?.close()
        }
    }, "ScreenCopy-control-writer").also { it.start() }

    fun awaitHelloWritten(timeoutMillis: Long) {
        require(timeoutMillis in 1L..10_000L)
        try {
            checkNotNull(helloWritten).get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: java.util.concurrent.TimeoutException) {
            controlObservation?.fail()
            throw java.net.SocketTimeoutException("HELLO write did not settle").apply { initCause(error) }
        } catch (error: java.util.concurrent.ExecutionException) {
            controlObservation?.fail()
            throw java.io.IOException("HELLO write failed", error.cause)
        } catch (error: InterruptedException) {
            controlObservation?.fail()
            Thread.currentThread().interrupt()
            throw java.io.IOException("HELLO write wait interrupted", error)
        }
    }

    private fun deadline(action: () -> Unit, delay: Long, unit: TimeUnit) =
        controlObservation?.schedule(deadlines, delay, unit, action) ?: deadlines.schedule(action, delay, unit)

    private fun expireTransport() {
        controlObservation?.fail()
        closeTransport()
    }

    /** The caller serializes only its own track. No callbacks or shared control locks run here. */
    fun offerTrack(track: Int, message: Message, current: () -> Boolean, admitted: () -> Unit = {}): Boolean =
        offerTrackWithWritten(track, message, current, admitted, {})

    fun offerTrackWithWritten(track: Int, message: Message, current: () -> Boolean,
                              admitted: () -> Unit, onWritten: () -> Unit,
                              onWriteCompleted: ((Long) -> Unit)? = null,
                              guardWriteClaim: ((() -> Boolean) -> Boolean)? = null): Boolean {
        require(track in 1..2 && message.type in setOf(Type.STREAM_READY, Type.STATUS))
        require(message.payload.size <= TrackControlQueue.MAX_PAYLOAD)
        val active = trackAdmissions[track - 1]
        active.incrementAndGet()
        try {
            if (!accepting.get() || !trackPublishing || terminal != null) return false
            beforeTrackOffer()
            val queue = trackQueues[track - 1]
            val traceFrame = setupTrace?.enqueue(message) ?: 0
            val publication = TrackControlPublication(message, current, admitted, onWritten, onWriteCompleted, traceFrame,
                guardWriteClaim)
            if (!queue.offer(publication)) {
                setupTrace?.queued(traceFrame, message, false)
                val packets = queue.packets()
                val bytes = queue.bytes()
                throw QueueCongestionException(QueuePressure(0, QueueLimit.PACKETS,
                    packets, bytes, packets + 1, bytes.toLong() + 40 + message.payload.size, 0,
                    TrackControlQueue.CAPACITY, TrackControlQueue.MAX_BYTES, 0))
            }
            setupTrace?.queued(traceFrame, message, true)
            LockSupport.unpark(thread)
            return true
        } finally {
            active.decrementAndGet()
        }
    }

    /** Called after the session/track-owner fence, outside playback locks. */
    fun fenceTrackPublications() {
        trackPublishing = false
        observerMetrics.uncertain(trackAdmissions.sumOf { it.get().toLong() })
        trackQueues.forEach { it.cancelPending(::retirementObserved, ::uncertainEvidence) }
        trackInFlight?.cancel(::retirementObserved, ::uncertainEvidence)
        LockSupport.unpark(thread)
    }

    fun offer(message: Message, current: () -> Boolean = { true }) {
        val fatal = message.type == Type.ERROR && message.json().boolean("fatal")
        val orderly = message.type == Type.STOP || message.type == Type.SESSION_END
        val admitted = clock()
        val reservation = if (orderly || fatal) Any() else null
        var previous: TerminalTransaction? = null
        var discarded: Message? = null
        var cancellations: Cancellations? = null
        synchronized(this) {
            check(accepting.get()) { "Connection writer has stopped" }
            if (terminal == Type.ERROR || terminal != null && !fatal) return
            if (reservation != null) {
                if (fatal) {
                    previous = transaction
                    transaction = null
                }
                discarded = telemetry
                discarded?.let { setupTrace?.cancelled(telemetryTraceFrame, it) }
                telemetry = null
                cancellations = cancelOrdinaryQueue(message.type)
                terminal = message.type
                terminalReservation = reservation
            } else enqueue(message, current, admitted)
        }
        previous?.let { it.cancelWatchdog(); it.finalResult(false) }
        cancellations?.let(::reportCancelled)
        discarded?.let { retirementObserved(it, Boundary.CANCELLED, -1, -1, -1) }
        if (reservation != null) synchronized(this) {
            if (!accepting.get() || terminalReservation !== reservation) return
            terminalReservation = null
            enqueue(message, current, admitted)
        }
        LockSupport.unpark(thread)
        queueAdmittedForTests(message)
    }

    private fun enqueue(message: Message, current: () -> Boolean, admitted: Long) {
        val size = 40 + message.payload.size
        val traceFrame = setupTrace?.enqueue(message) ?: 0
        val item = OrdinaryPublication(message, queuedPackets + 1, queuedBytes + size,
            minOf(admitted, admittedAt.values.minOrNull() ?: admitted), current, traceFrame)
        if (queuedBytes + size > 256 * 1024 || !queue.offer(item)) {
            setupTrace?.queued(traceFrame, message, false)
            throw QueueCongestionException(QueuePressure(0,
                if (queuedBytes + size > 256 * 1024) QueueLimit.BYTES else QueueLimit.PACKETS,
                queuedPackets, queuedBytes, queuedPackets + 1, queuedBytes.toLong() + size, 0, 64, 256 * 1024, 0))
        }
        queuedBytes += size
        queuedPackets++
        admittedAt[item] = admitted
        setupTrace?.queued(traceFrame, message, true)
    }

    @Synchronized
    fun offerTelemetry(message: Message): TelemetryAdmission {
        require(message.type == Type.STATUS && message.payload.size <= 8192)
        if (!accepting.get() || terminal != null) return TelemetryAdmission.REJECTED
        val result = if (telemetry == null) TelemetryAdmission.ACCEPTED else TelemetryAdmission.REPLACED
        val copy = message.copy(payload = message.payload.copyOf())
        telemetry?.let { setupTrace?.cancelled(telemetryTraceFrame, it) }
        telemetryTraceFrame = setupTrace?.enqueue(copy) ?: 0
        telemetry = copy
        setupTrace?.queued(telemetryTraceFrame, copy, true)
        LockSupport.unpark(thread)
        return result
    }

    fun discardTelemetry(): Boolean {
        val discarded = synchronized(this) { telemetry.also {
            it?.let { message -> setupTrace?.cancelled(telemetryTraceFrame, message) }
            telemetry = null
        } } ?: return false
        retirementObserved(discarded, Boundary.CANCELLED, -1, -1, -1)
        return true
    }

    private fun cancelOrdinaryQueue(type: Type): Cancellations {
        val abandoned = mutableListOf<OrdinaryPublication>()
        queue.drainTo(abandoned)
        val retained = if (type == Type.ERROR) emptyList() else abandoned.filter { it.message.type == Type.ERROR }
        val cancelled = abandoned.filter { it !in retained }.toMutableList()
        ordinaryInFlight?.let {
            if (it.message.type == Type.STREAM_READY || it.message.type == Type.STATUS) {
                if (it.started) uncertainEvidence()
                else {
                    it.retired = true
                    cancelled.add(it)
                }
            }
        }
        cancelled.forEach { admittedAt.remove(it) }
        retained.forEach { check(queue.offer(it)) }
        val result = Cancellations(cancelled, queuedPackets, queuedBytes)
        queuedBytes -= abandoned.sumOf { 40 + it.message.payload.size } - retained.sumOf { 40 + it.message.payload.size }
        queuedPackets -= abandoned.size - retained.size
        return result
    }

    private fun reportCancelled(cancelled: Cancellations) {
        cancelled.entries.forEach {
            setupTrace?.cancelled(it.traceFrame, it.message)
            it.journal.cancel(::retirementObserved, ::uncertainEvidence)
        }
    }

    /**
     * Reserves the terminal slot and reports queued cancellations before preparing the final.
     * Preparation runs outside the writer monitor; true means a pending periodic batch was discarded.
     */
    fun offerTerminalTransaction(type: Type, final: Message?, deadlineMs: Long,
                                 terminalMessage: (Boolean) -> Message,
                                 finalResult: (Boolean) -> Unit = {}, bounded: Boolean = false,
                                 prepareFinal: ((Boolean) -> Message?)? = null): Boolean {
        require(type == Type.STOP || type == Type.SESSION_END || type == Type.ERROR)
        require(final == null || final.type == Type.STATUS && final.payload.size <= 8192)
        require(final == null || prepareFinal == null)
        val reservation = Any()
        var previous: TerminalTransaction? = null
        var cancelled: Cancellations? = null
        val discarded = synchronized(this) {
            check(accepting.get()) { "Connection writer has stopped" }
            if (terminal == Type.ERROR || terminal != null && type != Type.ERROR) return false
            previous = transaction
            transaction = null
            cancelled = cancelOrdinaryQueue(type)
            val discarded = telemetry.also { telemetry = null }
            discarded?.let { setupTrace?.cancelled(telemetryTraceFrame, it) }
            terminal = type
            terminalReservation = reservation
            discarded
        }
        previous?.let { it.cancelWatchdog(); it.finalResult(false) }
        cancelled?.let(::reportCancelled)
        discarded?.let { retirementObserved(it, Boundary.CANCELLED, -1, -1, -1) }
        val discardedTelemetry = discarded != null
        val prepared = if (prepareFinal != null) prepareFinal(discardedTelemetry) else final
        require(prepared == null || prepared.type == Type.STATUS && prepared.payload.size <= 8192)
        val waitMs = minOf(TelemetryTerminalBudget.FINAL_WRITE_MS, (deadlineMs - clock()).coerceAtLeast(0))
        return synchronized(this) {
            if (!accepting.get() || terminalReservation !== reservation) return false
            terminalReservation = null
            val finished = AtomicBoolean()
            val watchdog = if (bounded) deadline({
                if (finished.compareAndSet(false, true)) expireTransport()
            }, waitMs, TimeUnit.MILLISECONDS) else null
            transaction = TerminalTransaction(type, prepared?.copy(payload = prepared.payload.copyOf()), deadlineMs,
                terminalMessage, finalResult, bounded, finished, watchdog)
            LockSupport.unpark(thread)
            telemetryInFlight.get()?.let { current ->
                deadline({
                    if (telemetryInFlight.compareAndSet(current, null)) expireTransport()
                }, waitMs, TimeUnit.MILLISECONDS)
            }
            true
        }
    }

    private fun writeTransaction(item: TerminalTransaction) {
        try {
            writeTransactionWithinDeadline(item)
        } finally {
            item.cancelWatchdog()
        }
    }

    private fun writeTransactionWithinDeadline(item: TerminalTransaction) {
        if (item.bounded && item.finished.get())
            throw java.net.SocketTimeoutException("Terminal transaction deadline expired")
        var sent = false
        val final = item.final
        val writeDeadline = if (item.bounded)
            minOf(item.deadlineMs, clock() + TelemetryTerminalBudget.FINAL_WRITE_MS) else item.deadlineMs
        if (final != null && clock() < writeDeadline && synchronized(this) { terminal == item.type }) {
            val state = AtomicInteger()
            val waitMs = minOf(TelemetryTerminalBudget.FINAL_WRITE_MS, (writeDeadline - clock()).coerceAtLeast(0))
            val timeout = deadline({
                if (state.compareAndSet(0, 2)) expireTransport()
            }, waitMs, TimeUnit.MILLISECONDS)
            try {
                writingSince = clock()
                observed(final, Boundary.WRITING, -1, -1, -1)
                writeSetupFrame(final)
                if (!state.compareAndSet(0, 1)) throw java.net.SocketTimeoutException("Final telemetry write timed out")
                writingSince = 0
                observed(final, Boundary.WRITTEN, -1, -1, -1)
                written(final)
                sent = true
            } catch (error: java.io.IOException) {
                observed(final, Boundary.FAILED, -1, -1, -1)
                item.finalResult(false)
                throw error
            } catch (error: IllegalArgumentException) {
                observed(final, Boundary.FAILED, -1, -1, -1)
                item.finalResult(false)
                throw error
            } finally { timeout.cancel(false) }
        }
        item.finalResult(sent)
        if (synchronized(this) { terminal != item.type }) return
        val message = item.terminal(sent)
        require(message.type == item.type)
        if (synchronized(this) { terminal != item.type }) return
        val remaining = writeDeadline - clock()
        if (item.bounded && remaining <= 0) {
            closeTransport()
            throw java.net.SocketTimeoutException("Terminal write deadline expired")
        }
        val state = AtomicInteger()
        val timeout = if (item.bounded) deadline({
            if (state.compareAndSet(0, 2)) expireTransport()
        }, remaining, TimeUnit.MILLISECONDS) else null
        writingSince = clock()
        observed(message, Boundary.WRITING, -1, -1, -1)
        try {
            writeSetupFrame(message)
            if (item.bounded && !state.compareAndSet(0, 1))
                throw java.net.SocketTimeoutException("Terminal write timed out")
            if (item.bounded && !item.finished.compareAndSet(false, true))
                throw java.net.SocketTimeoutException("Terminal transaction timed out")
        } catch (error: java.io.IOException) {
            observed(message, Boundary.FAILED, -1, -1, -1)
            throw error
        } catch (error: IllegalArgumentException) {
            observed(message, Boundary.FAILED, -1, -1, -1)
            throw error
        } finally { timeout?.cancel(false) }
        writingSince = 0
        observed(message, Boundary.WRITTEN, -1, -1, -1)
        written(message)
    }

    private fun loop() {
        var inFlight: Message? = null
        try {
            while (true) {
                var isTelemetry = false
                var selectedTraceFrame = 0L
                var selectedTransaction: TerminalTransaction? = null
                var ordinaryState = Triple(0, 0, -1L)
                val publication = synchronized(this) {
                    val queued = queue.poll()
                    if (queued != null) {
                        ordinaryInFlight = queued
                        queuedBytes -= 40 + queued.message.payload.size
                        queuedPackets--
                        admittedAt.remove(queued)
                        ordinaryState = Triple(queuedPackets, queuedBytes, admittedAt.values.minOrNull() ?: -1)
                        queued
                    } else if (transaction != null) {
                        selectedTransaction = transaction
                        transaction = null
                        null
                    } else null
                }
                if (selectedTransaction != null) {
                    writeTransaction(checkNotNull(selectedTransaction))
                    continue
                }
                if (publication == null && trackPublishing && terminal == null) {
                    var publication: TrackControlPublication? = null
                    repeat(2) {
                        if (publication == null) {
                            val track = nextTrack
                            nextTrack = 1 - nextTrack
                            val candidate = trackQueues[track].peek()
                            if (candidate != null) {
                                trackInFlight = candidate
                                beforeTrackPoll()
                                publication = trackQueues[track].poll()
                            }
                        }
                    }
                    if (publication != null) {
                        writeTrackPublication(checkNotNull(publication))
                        continue
                    }
                }
                val selected = publication?.message ?: synchronized(this) {
                    if (terminal != null) null else telemetry.also {
                        isTelemetry = it != null
                        selectedTraceFrame = telemetryTraceFrame
                        telemetry = null
                    }
                }
                if (selected == null) {
                    beforeIdleWaitForTests()
                    if (!accepting.get()) {
                        // Close must drain a terminal admitted after this iteration's empty poll.
                        if (synchronized(this) { queue.isEmpty() && transaction == null }) break
                        continue
                    }
                    LockSupport.park(this)
                    if (Thread.interrupted()) throw InterruptedException()
                    continue
                }
                inFlight = selected
                if (isTelemetry) {
                    val admitted = synchronized(this) {
                        if (terminal != null) false else {
                            telemetryInFlight.set(selected)
                            true
                        }
                    }
                    if (!admitted) {
                        setupTrace?.cancelled(selectedTraceFrame, selected)
                        observed(selected, Boundary.CANCELLED, -1, -1, -1)
                        inFlight = null
                        continue
                    }
                }
                if (!isTelemetry) {
                    val item = checkNotNull(publication)
                    beforeOrdinaryWrite(selected)
                    item.journal.report(::observed, item.packets, item.bytes, item.oldest)
                    observed(selected, Boundary.WRITING, ordinaryState.first, ordinaryState.second, ordinaryState.third)
                } else observed(selected, Boundary.WRITING, -1, -1, -1)
                writingSince = clock()
                val isCurrent = publication?.current() ?: true
                val claimed = if (publication == null) true else synchronized(this) {
                    // Once SESSION_ACCEPT is authorized, terminal enqueue cannot overtake this claim.
                    if (publication.retired || !isCurrent ||
                        selected.type == Type.SESSION_ACCEPT && !claimSessionAccept()) false else {
                        publication.started = true
                        true
                    }
                }
                if (!claimed) {
                    publication?.let { setupTrace?.cancelled(it.traceFrame, it.message) }
                    writingSince = 0
                    publication?.journal?.cancel(::retirementObserved, ::uncertainEvidence)
                    synchronized(this) { if (ordinaryInFlight === publication) ordinaryInFlight = null }
                    inFlight = null
                    continue
                }
                observeReadyBoundary(selected, Boundary.WRITING)
                writeSetupFrame(selected, publication?.traceFrame ?: selectedTraceFrame)
                if (isTelemetry && !telemetryInFlight.compareAndSet(selected, null))
                    throw java.net.SocketTimeoutException("Telemetry write exceeded terminal deadline")
                writingSince = 0
                observeReadyBoundary(selected, Boundary.WRITTEN)
                observed(selected, Boundary.WRITTEN, -1, -1, -1)
                written(selected)
                if (selected.type == Type.HELLO) helloWritten?.complete(null)
                synchronized(this) { if (ordinaryInFlight === publication) ordinaryInFlight = null }
                inFlight = null
            }
        } catch (e: java.io.IOException) {
            controlObservation?.fail()
            inFlight?.let {
                observeReadyBoundary(it, Boundary.FAILED)
                observed(it, Boundary.FAILED, -1, -1, -1)
            }
            telemetryInFlight.set(null)
            accepting.set(false)
            synchronized(this) { transaction.also { transaction = null } }?.let {
                it.cancelWatchdog()
                it.finalResult(false)
            }
            failed("Control write failed (${e.javaClass.simpleName})")
        } catch (_: InterruptedException) {
            if (accepting.get()) {
                controlObservation?.fail()
                failed("Control writer interrupted unexpectedly")
            }
        } catch (_: IllegalArgumentException) {
            controlObservation?.fail()
            inFlight?.let {
                observeReadyBoundary(it, Boundary.FAILED)
                observed(it, Boundary.FAILED, -1, -1, -1)
            }
            telemetryInFlight.set(null)
            accepting.set(false)
            synchronized(this) { transaction.also { transaction = null } }?.let {
                it.cancelWatchdog()
                it.finalResult(false)
            }
            failed("Internal control frame validation failed")
        }
    }

    private fun writeTrackPublication(publication: TrackControlPublication) {
        trackInFlight = publication
        try {
            publication.report(::observed)
            fun current() = accepting.get() && trackPublishing && terminal == null &&
                !publication.cancelled && publication.current()
            if (!current()) {
                publication.cancel(::retirementObserved, ::uncertainEvidence)
                return
            }
            try { publication.admitted() } catch (_: Exception) { }
            if (!current()) {
                publication.cancel(::retirementObserved, ::uncertainEvidence)
                return
            }
            observed(publication.message, Boundary.WRITING, -1, -1, -1)
            writingSince = clock()
            // This is the write claim. A frame already started stays before any terminal frame;
            // every queued claim is revalidated after potentially blocking diagnostic callbacks.
            if (!current()) {
                writingSince = 0
                publication.cancel(::retirementObserved, ::uncertainEvidence)
                return
            }
            if (!publication.claimWrite()) {
                writingSince = 0
                publication.cancel(::retirementObserved, ::uncertainEvidence)
                return
            }
            observeReadyBoundary(publication.message, Boundary.WRITING)
            try {
                writeSetupFrame(publication.message, publication.traceFrame, publication.writeCompleted)
            } catch (error: Exception) {
                observeReadyBoundary(publication.message, Boundary.FAILED)
                publication.finishedWrite()
                observed(publication.message, Boundary.FAILED, -1, -1, -1)
                throw error
            }
            writingSince = 0
            observeReadyBoundary(publication.message, Boundary.WRITTEN)
            publication.finishedWrite()
            observed(publication.message, Boundary.WRITTEN, -1, -1, -1)
            written(publication.message)
            publication.written()
        } finally {
            trackInFlight = null
        }
    }

    private fun writeSetupFrame(message: Message, frame: Long = 0, writeCompleted: ((Long) -> Unit)? = null) {
        val prepared = prepareFrame(message)
        val correlation = setupTrace?.writing(frame, prepared) ?: 0
        try {
            writeFrame(socket, prepared)
        } catch (error: Throwable) {
            setupTrace?.writeFailed(correlation, prepared, error)
            throw error
        }
        // Deadline arbitration must see the transport result before post-write diagnostics.
        writeCompleted?.invoke(clock())
        setupTrace?.writeCompleted(correlation, prepared)
        afterFrameWrite(socket, prepared)
    }

    fun stalled(now: Long): Boolean = writingSince != 0L && now - writingSince >= 10_000

    override fun close() {
        accepting.set(false)
        fenceTrackPublications()
        afterCloseFenceForTests()
        val discarded = synchronized(this) { telemetry.also {
            it?.let { message -> setupTrace?.cancelled(telemetryTraceFrame, message) }
            telemetry = null
        } }
        discarded?.let { retirementObserved(it, Boundary.CANCELLED, -1, -1, -1) }
        if (thread !== Thread.currentThread()) {
            thread.join(1500)
            if (thread.isAlive) {
                closeTransport()
                thread.interrupt()
                thread.join(500)
            }
            check(!thread.isAlive) { "Control writer did not terminate after socket close" }
        }
        val abandoned = mutableListOf<OrdinaryPublication>()
        synchronized(this) {
            queue.drainTo(abandoned)
            admittedAt.clear()
            queuedBytes = 0
            queuedPackets = 0
        }
        reportCancelled(Cancellations(abandoned, 0, 0))
        trackQueues.forEach { queue ->
            repeat(TrackControlQueue.CAPACITY) { queue.poll()?.cancel(::retirementObserved, ::uncertainEvidence) }
        }
    }
}
