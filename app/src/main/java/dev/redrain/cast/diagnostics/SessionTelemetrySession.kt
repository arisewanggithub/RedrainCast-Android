package dev.redrain.cast.diagnostics

import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal object TelemetryTerminalBudget {
    const val FATAL_CLEANUP_MS = 6_000L
    const val FINAL_PREPARATION_MS = 250L
    const val FINAL_WRITE_MS = 750L
    const val RESPONSE_MARGIN_MS = 500L
    const val FATAL_RESPONSE_NS =
        (FATAL_CLEANUP_MS + FINAL_PREPARATION_MS + FINAL_WRITE_MS + RESPONSE_MARGIN_MS) * 1_000_000L
    const val FINAL_TRANSACTION_NS = (FINAL_PREPARATION_MS + FINAL_WRITE_MS) * 1_000_000L
    const val CONTROL_FRAME_NS = 10_000_000_000L
}

private fun telemetryWorker(name: String): ScheduledThreadPoolExecutor =
    ScheduledThreadPoolExecutor(1) { action ->
        Thread(action, name).apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }

/** Receiver-side owner. The supplied offer must be a nonblocking control-writer admission. */
internal class ReceiverTelemetrySession(
    private val offerTelemetry: (ByteArray) -> Boolean,
    intervalMs: Long = 1_000,
    private val clock: () -> Long = System::nanoTime,
    private val failed: (Exception) -> Unit = {},
    private val beforeFinal: () -> Unit = {},
    private val worker: ScheduledExecutorService = telemetryWorker("receiver-telemetry")
) {
    data class FinalBatch(val payload: ByteArray, val sequence: Long, val cleanupSucceeded: Boolean)
    enum class FinalSkipReason { PREPARATION_TIMEOUT, PREPARATION_FAILED, UNAVAILABLE, WRITE_SKIPPED }
    enum class PreparationPhase { NOT_STARTED, QUEUED, QUIESCING, PUBLISHING, VALIDATING, COMPLETE }
    data class FinalResult(val batch: FinalBatch?, val reason: FinalSkipReason?,
                           val phase: PreparationPhase = PreparationPhase.NOT_STARTED,
                           val elapsedNs: Long = 0, val activeProducers: Int = 0)

    private val collector = SessionTelemetryCollector(clock)
    fun causal(row: TelemetryRow) = produce { collector.causal.record(row) }
    fun causalProgress(stage: CausalEvidence.Stage, generation: Int, atNs: Long, values: LongArray,
                       sequence: Long = 0) =
        produce { collector.causal.recordProgress(stage, generation, atNs, values, sequence) }
    fun firstRejection(row: TelemetryRow) = produce { collector.firstRejection(row) }
    fun freezeCausal(generation: Int, atNs: Long) = produce { collector.causal.freeze(generation, atNs) }
    fun beginQueueCapture(): Boolean {
        if (!active.get()) return false
        producers.incrementAndGet()
        if (active.get()) return true
        endQueueCapture()
        return false
    }
    fun reserveQueueRejection(generation: Int, pressure: org.screencopy.receiver.media.QueuePressure,
                              inputAtNs: Long?, inputSequence: Long, input: LongArray?,
                              workerAtNs: Long?, workerSequence: Long,
                              workerValues: LongArray?): CausalEvidence.Cache.Frozen? =
        collector.reserveRejection(generation, pressure, inputAtNs, inputSequence, input,
            workerAtNs, workerSequence, workerValues)
    fun queueCausalProgress(stage: CausalEvidence.Stage, generation: Int, atNs: Long, values: LongArray,
                            sequence: Long) =
        collector.causal.recordProgress(stage, generation, atNs.coerceAtLeast(0), values, sequence)
    fun queueObservation(observation: ReceiverQueueObservation) = collector.receiverQueueObservation(observation)
    fun queueObservationLost() = collector.queueObservationLost()
    fun commitQueueRejection(captured: CausalEvidence.Cache.Frozen) = collector.causal.commit(captured)
    fun endQueueCapture() {
        if (producers.decrementAndGet() == 0 && !active.get()) quiesced.countDown()
    }
    private val active = AtomicBoolean(true)
    private object RetirementOpen
    private object RetirementClosed
    private val controlRetirementLoss = AtomicReference<Any>(RetirementOpen)
    private val producers = AtomicInteger()
    private val quiesced = CountDownLatch(1)
    private val periodic: java.util.concurrent.ScheduledFuture<*>

    init {
        require(intervalMs == 1_000L || intervalMs == 2_000L)
        periodic = worker.scheduleWithFixedDelay({
            if (active.get()) {
                try {
                    val payload = collector.publish()
                    SessionTelemetryProtocol.parse(payload, "receiver")
                    if (!offerTelemetry(payload)) collector.publicationUnsent()
                } catch (error: RuntimeException) {
                    collector.publicationUnsent()
                    failed(error)
                }
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
    }

    fun state(slot: Int, row: TelemetryRow) = produce { collector.state(slot, row) }
    fun receiverQueueState(snapshot: ReceiverQueueSnapshot) = produce { collector.receiverQueueState(snapshot) }
    fun receiverQueueObservation(snapshot: ReceiverQueueObservation) = produce { collector.receiverQueueObservation(snapshot) }
    fun operation(slot: Int, row: TelemetryRow, unknownGeneration: Boolean) =
        produce { collector.operation(slot, row, unknownGeneration) }

    fun event(row: TelemetryRow, pressure: Boolean = false, failure: Boolean = false,
              causalGeneration: Int? = null) =
        produce { collector.event(row, pressure, failure, causalGeneration) }

    /** Also call when the writer replaces a previously accepted pending publication. */
    fun publicationUnsent() = collector.publicationUnsent()

    /** Called by the retirement owner after fencing observer admission, before finalization. */
    fun setControlRetirementLoss(observerDropped: Long, observerPending: Long, evidenceUncertain: Long): Boolean {
        val snapshot = ControlRetirementLoss(observerDropped, observerPending, evidenceUncertain)
        return active.get() && controlRetirementLoss.compareAndSet(RetirementOpen, snapshot)
    }

    private inline fun produce(action: () -> Unit) {
        if (!active.get()) return
        producers.incrementAndGet()
        try {
            if (active.get()) action()
        } finally {
            if (producers.decrementAndGet() == 0 && !active.get()) quiesced.countDown()
        }
    }

    /**
     * Called after receiver cleanup. The returned payload is for the terminal transaction,
     * not the periodic slot. A null result means the unstarted final should be skipped.
     * deadlineNs uses the same monotonic clock as this owner.
     */
    fun requestFinal(cleanupSucceeded: Boolean, deadlineNs: Long): FinalBatch? =
        requestFinalResult(cleanupSucceeded, deadlineNs).batch

    fun requestFinalResult(cleanupSucceeded: Boolean, deadlineNs: Long): FinalResult {
        val startedAt = System.nanoTime()
        if (!active.compareAndSet(true, false)) return FinalResult(null, FinalSkipReason.UNAVAILABLE)
        val retirementLoss = controlRetirementLoss.getAndSet(RetirementClosed) as? ControlRetirementLoss
        if (producers.get() == 0) quiesced.countDown()
        periodic.cancel(false)
        val now = clock()
        val budget = if (deadlineNs <= now) 0L else minOf(
            TelemetryTerminalBudget.FINAL_PREPARATION_MS * 1_000_000L, deadlineNs - now)
        if (budget == 0L) {
            worker.shutdown()
            return FinalResult(null, FinalSkipReason.PREPARATION_TIMEOUT,
                elapsedNs = System.nanoTime() - startedAt, activeProducers = producers.get())
        }
        var skipReason = FinalSkipReason.PREPARATION_TIMEOUT
        val phase = AtomicReference(PreparationPhase.QUEUED)
        val result = try {
            val task = worker.submit<FinalBatch?> {
                phase.set(PreparationPhase.QUIESCING)
                if (!quiesced.await(budget, TimeUnit.NANOSECONDS) || clock() >= deadlineNs)
                    return@submit null
                phase.set(PreparationPhase.PUBLISHING)
                beforeFinal()
                val payload = collector.publish(final = true, controlRetirementLoss = retirementLoss)
                phase.set(PreparationPhase.VALIDATING)
                val batch = SessionTelemetryProtocol.parse(payload, "receiver")
                phase.set(PreparationPhase.COMPLETE)
                FinalBatch(payload, batch.sequence, cleanupSucceeded)
            }
            try {
                val remaining = (budget - (System.nanoTime() - startedAt)).coerceAtLeast(0)
                task.get(remaining, TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                task.cancel(true)
                null
            } catch (error: InterruptedException) {
                task.cancel(true)
                Thread.currentThread().interrupt()
                skipReason = FinalSkipReason.PREPARATION_FAILED
                null
            } catch (error: java.util.concurrent.ExecutionException) {
                failed((error.cause as? Exception) ?: error)
                skipReason = FinalSkipReason.PREPARATION_FAILED
                null
            }
        } catch (error: RejectedExecutionException) {
            failed(error)
            skipReason = FinalSkipReason.PREPARATION_FAILED
            null
        }
        worker.shutdown()
        return FinalResult(result, if (result == null) skipReason else null,
            phase.get(), System.nanoTime() - startedAt, producers.get())
    }
}

/**
 * Sender-side owner. Only the worker touches history and serializes local batches.
 * The control reader validates and stages at most two peer batches without waiting for the worker.
 */
internal class SenderTelemetrySession(
    private val receiverSupported: Boolean,
    write: (ByteArray) -> Unit,
    private val failed: (Exception) -> Unit = {},
    private val clock: () -> Long = System::nanoTime,
    private val worker: ScheduledExecutorService = telemetryWorker("sender-telemetry"),
    storageExecutor: java.util.concurrent.Executor? = null,
    private val onFinished: () -> Unit = {}
) {
    constructor(
        receiverSupported: Boolean,
        store: IncidentStore,
        localKey: String,
        failed: (Exception) -> Unit = {}
    ) : this(receiverSupported, { store.writeTelemetry(localKey, it) }, failed)

    private data class Inbound(val payload: ByteArray, val arrivalNs: Long)
    private data class LivePeer(val sequence: Long, val arrivalNs: Long, val payload: ByteArray,
                                val stagingDropped: Long)
    internal data class LivePeerSnapshot(val sequence: Long, val arrivalNs: Long, val payload: ByteArray,
                                         val sequenceGap: Long?, val stagingDropped: Long?)
    private data class PeerAdmission(
        val lastSequence: Long = 0,
        val finalSeen: Boolean = false,
        val first: Inbound? = null,
        val second: Inbound? = null,
        val latest: LivePeer? = null,
        val overflow: Long = 0
    )
    private data class Terminal(val finalSequence: Long?, val cleanupSucceeded: Boolean, val atNs: Long,
                                val skipReason: ReceiverTelemetrySession.FinalSkipReason?,
                                val outcome: TelemetryRow?, val failure: Boolean)
    private data class PeerWork(val items: List<Inbound>, val terminal: Terminal?)

    private val collector = SessionTelemetryCollector(clock)
    private val history = TelemetryHistory(receiverSupported)
    private val revisions = if (storageExecutor == null) TelemetryReportRevisions(write, failed)
        else TelemetryReportRevisions(write, failed, storageExecutor)
    private val active = AtomicBoolean(true)
    private val producers = AtomicInteger()
    private val quiesced = CountDownLatch(1)
    private val gate = Any()
    private val peerAdmission = AtomicReference(PeerAdmission())
    private object PeerOpen
    private object PeerClosed
    private val peerFence = AtomicReference<Any>(PeerOpen)
    private val peerProducers = AtomicInteger()
    private val peerDiscarded = AtomicBoolean()
    private var terminalDelivered = false
    private val contentionDropped = AtomicLong()
    private val latestSender = AtomicReference<LivePeer?>()
    private val liveBridge = AtomicReference<SenderLiveDiagnosticBridge?>()
    private val inspectionBridge = AtomicReference<SenderLiveDiagnosticBridge?>()
    private val localLiveSource = AtomicReference<AdmittedLiveDiagnosticSource?>()
    private val tailClose = AtomicReference<(() -> Unit)?>()
    @Volatile private var livePrearm: LiveSenderPrearm? = null
    @Volatile private var liveSend: ((org.json.JSONObject) -> Unit)? = null
    @Volatile private var liveOptionalFeatures: () -> Set<String> = { emptySet() }
    @Volatile private var liveSenderTracks: LiveTrackApplicability? = null
    @Volatile private var liveSenderQueues: ((Int) -> LiveQueueSource?)? = null
    @Volatile private var receiverStartCoverage = "late"
    private var finishing = false
    private var senderCleanupSucceeded = true
    private var scheduled = false
    private var initialSubmitted = false
    private var windowSubmitted = false

    init {
        worker.scheduleWithFixedDelay({
            try {
                if (active.get()) {
                    drainPeer()
                    val payload = collector.publish()
                    val arrival = clock()
                    val batch = SessionTelemetryProtocol.parse(payload, "sender")
                    history.accept(TelemetryHistory.Endpoint.SENDER, payload, arrival)
                    if (active.get()) {
                        latestSender.set(LivePeer(batch.sequence, arrival, payload, 0))
                        if (!active.get()) latestSender.set(null)
                    }
                    submitRevisions()
                }
            } catch (error: RuntimeException) {
                peerDiscarded.set(true)
                closePeerAdmission()
                contentionDropped.set(-1)
                failed(error)
            }
        }, 1_000, 1_000, TimeUnit.MILLISECONDS)
    }

    fun state(slot: Int, row: TelemetryRow) = produce { collector.state(slot, row) }
    fun senderQueueState(state: SenderQueueState, generation: Int, count: Int, bytes: Int, span: Long,
                         oldest: Long, ageMs: Long, ready: Boolean, writing: Boolean, writerBytes: Int,
                         writeBegin: Long, writerMs: Long, lastWriteMs: Long, byteLimit: Int) = produce {
        state.update(generation, count, bytes, span, oldest, ageMs, ready, writing, writerBytes,
            writeBegin, writerMs, lastWriteMs, byteLimit)
        collector.senderQueueState(state)
    }
    fun operation(slot: Int, row: TelemetryRow, unknownGeneration: Boolean) =
        produce { collector.operation(slot, row, unknownGeneration) }

    fun event(row: TelemetryRow, pressure: Boolean = false, failure: Boolean = false,
              causalGeneration: Int? = null) =
        produce { collector.event(row, pressure, failure, causalGeneration) }

    private inline fun produce(action: () -> Unit) {
        if (!active.get()) return
        producers.incrementAndGet()
        try {
            if (active.get()) action()
        } finally {
            if (producers.decrementAndGet() == 0 && !active.get()) quiesced.countDown()
        }
    }

    /** Validates on the control reader, then admits a defensive copy without waiting for storage. */
    fun acceptPeer(payload: ByteArray): Boolean {
        if (!receiverSupported || !active.get()) return false
        producers.incrementAndGet()
        peerProducers.incrementAndGet()
        try {
            if (!active.get() || peerFence.get() !== PeerOpen) return false
            if (payload.size > SessionTelemetryProtocol.MAX_BATCH_BYTES)
                SessionTelemetryProtocol.parse(payload, "receiver")
            val copy = payload.copyOf()
            val batch = SessionTelemetryProtocol.parse(copy, "receiver")
            val arrival = clock()
            val item = Inbound(copy, arrival)
            repeat(4) {
                if (peerDiscarded.get()) return false
                val before = peerAdmission.get()
                if (before.finalSeen || batch.sequence <= before.lastSequence) return false
                val full = before.second != null
                val overflow = if (!full) before.overflow else if (before.overflow == Long.MAX_VALUE) -1L
                    else if (before.overflow < 0) -1L else before.overflow + 1
                val after = before.copy(lastSequence = batch.sequence, finalSeen = batch.final,
                    first = if (full) before.second else before.first ?: item,
                    second = if (full || before.first != null) item else null,
                    latest = LivePeer(batch.sequence, arrival, copy, 0), overflow = overflow)
                if (peerAdmission.compareAndSet(before, after)) return !peerDiscarded.get()
            }
            incrementVideoLossCounter(contentionDropped)
            return false
        } finally {
            peerProducers.decrementAndGet()
            if (producers.decrementAndGet() == 0 && !active.get()) quiesced.countDown()
        }
    }

    fun peerStagingDropped(): Long? {
        val overflow = peerAdmission.get().overflow
        val contention = contentionDropped.get()
        return if (overflow < 0 || contention < 0 || Long.MAX_VALUE - overflow < contention) null
            else overflow + contention
    }

    internal fun livePeerActive(): Boolean = receiverSupported && active.get()
    internal fun liveActive(): Boolean = active.get()
    internal fun liveReceiverSupported(): Boolean = receiverSupported
    internal fun receiverStartCoverage(): String = receiverStartCoverage
    internal fun configureLiveDiagnostics(
        send: ((org.json.JSONObject) -> Unit)?, tracks: LiveTrackApplicability,
        startCoverage: String = "late",
        optionalFeatures: () -> Set<String> = { emptySet() },
        queues: (Int) -> LiveQueueSource?
    ) {
        liveSend = send
        liveOptionalFeatures = optionalFeatures
        liveSenderTracks = tracks
        receiverStartCoverage = startCoverage
        liveSenderQueues = queues
    }

    internal fun bindLivePrearm(arm: LiveSenderPrearm) { livePrearm = arm }
    internal fun ownsLivePrearm(arm: LiveSenderPrearm): Boolean = livePrearm === arm && arm.owner.get()
    internal fun primeLivePrearm() {
        val arm = livePrearm ?: return
        if (receiverStartCoverage != "prearmed") return
        val handle = TelemetryRegistry.liveSession(arm) { arm.owner.get() } ?: return
        handle.openRecords(arm)
    }
    internal fun preparePrearmedSender(recorder: DiagnosticRecorder, session: Long) {
        val arm = livePrearm ?: return
        val tracks = liveSenderTracks ?: return
        if (arm.owner.get()) recorder.configurePrearmedSender(session, arm, tracks, liveSenderQueues)
    }

    internal fun openLocalLiveDiagnostics(
        recorder: DiagnosticRecorder, session: Long, permitted: () -> Boolean,
        armed: Pair<String, AtomicBoolean>? = null
    ): AdmittedLiveDiagnosticSource {
        if (!permitted() || !active.get() && armed == null) throw DiagnosticError("SESSION_ENDED")
        val tracks = liveSenderTracks ?: throw DiagnosticError("UNSUPPORTED")
        val source = if (armed != null) AdmittedLiveDiagnosticSource.adoptSender(recorder, session,
            armed.second, armed.first, permitted, tracks, liveSenderQueues)
        else AdmittedLiveDiagnosticSource.attach(recorder, session, permitted,
            DiagnosticRecorder.capabilities.getValue("sender"), tracks, null, liveSenderQueues, role = "sender")
        while (true) {
            val previous = localLiveSource.get()
            if (previous != null && previous.current()) {
                source.cleanup()
                throw DiagnosticError("BUSY")
            }
            if (localLiveSource.compareAndSet(previous, source)) break
        }
        return source
    }

    internal fun liveDiagnosticsCurrent(): Boolean = liveBridge.get()?.current() == true
    internal fun liveTailFailed(code: String) {
        liveBridge.get()?.transportFailed(code)
        inspectionBridge.get()?.transportFailed(code)
    }
    internal fun installLiveTail(close: () -> Unit): Boolean {
        if (!liveDiagnosticsCurrent() || !tailClose.compareAndSet(null, close)) return false
        if (!liveDiagnosticsCurrent()) {
            if (tailClose.compareAndSet(close, null)) close()
            return false
        }
        return true
    }
    internal fun clearLiveTail(close: () -> Unit) { tailClose.compareAndSet(close, null) }
    internal fun fenceLiveTail() {
        localLiveSource.get()?.fence()
        tailClose.getAndSet(null)?.invoke()
    }
    internal fun expireLiveTail() {
        liveBridge.getAndSet(null)?.close()
        inspectionBridge.getAndSet(null)?.close()
        localLiveSource.getAndSet(null)?.retireAsync()
    }

    internal fun openLiveInspection(session: Long, permitted: () -> Boolean): SenderLiveDiagnosticBridge {
        if (!active.get() || !permitted()) throw DiagnosticError("SESSION_ENDED")
        if (org.screencopy.receiver.protocol.OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT !in
            liveOptionalFeatures()) throw DiagnosticError("UNSUPPORTED")
        val send = liveSend ?: throw DiagnosticError("UNSUPPORTED")
        val bridge = SenderLiveDiagnosticBridge(session, { active.get() && permitted() }, send, clock,
            passive = true, acceptedFeatures = { liveOptionalFeatures() })
        if (!inspectionBridge.compareAndSet(null, bridge)) {
            bridge.close()
            throw DiagnosticError("BUSY")
        }
        if (!active.get() || !permitted()) {
            closeLiveInspection(bridge)
            throw DiagnosticError("SESSION_ENDED")
        }
        return bridge
    }

    internal fun closeLiveInspection(bridge: SenderLiveDiagnosticBridge) {
        if (inspectionBridge.compareAndSet(bridge, null)) bridge.close()
    }

    internal fun openLiveDiagnostics(session: Long, arm: LiveSenderPrearm? = null,
                                     permitted: () -> Boolean): SenderLiveDiagnosticBridge {
        if (receiverStartCoverage == "unavailable") throw DiagnosticError("PREARM_UNAVAILABLE")
        val send = liveSend ?: throw DiagnosticError("UNSUPPORTED")
        if (arm != null && ownsLivePrearm(arm)) {
            liveBridge.get()?.let { if (it.ownedBy(arm) && it.current() && permitted()) return it }
        }
        if (!active.get() || !permitted()) throw DiagnosticError("SESSION_ENDED")
        val bridge = SenderLiveDiagnosticBridge(session, permitted, send, clock, arm)
        if (!liveBridge.compareAndSet(null, bridge)) {
            bridge.close()
            if (!permitted() || arm != null && !ownsLivePrearm(arm))
                throw DiagnosticError("SESSION_ENDED")
            if (arm != null && ownsLivePrearm(arm)) {
                liveBridge.get()?.let { if (it.ownedBy(arm) && it.current() && permitted()) return it }
            }
            throw DiagnosticError("BUSY")
        }
        if (!permitted() || !active.get() && (arm == null || !ownsLivePrearm(arm))) {
            closeLiveDiagnostics(bridge)
            throw DiagnosticError("SESSION_ENDED")
        }
        return bridge
    }

    internal fun acceptLiveDiagnostics(frame: org.json.JSONObject, frameSize: Int =
        org.screencopy.receiver.protocol.StrictJson.encodedSize(frame)): Boolean =
        inspectionBridge.get()?.accept(frame, frameSize) == true || liveBridge.get()?.accept(frame, frameSize) == true

    internal fun closeLiveDiagnostics(bridge: SenderLiveDiagnosticBridge) {
        if (liveBridge.compareAndSet(bridge, null)) {
            bridge.close()
            tailClose.getAndSet(null)?.invoke()
        }
    }

    internal fun livePeer(afterSequence: Long): LivePeerSnapshot? {
        require(afterSequence >= 0)
        if (!active.get()) return null
        val latest = peerAdmission.get().latest ?: return null
        if (latest.sequence <= afterSequence) return null
        val result = LivePeerSnapshot(latest.sequence, latest.arrivalNs, latest.payload.copyOf(),
            if (afterSequence == 0L) null else latest.sequence - afterSequence - 1, peerStagingDropped())
        return result.takeIf { active.get() && peerAdmission.get().latest === latest }
    }
    internal fun liveSender(afterSequence: Long): LivePeerSnapshot? = liveSnapshot(latestSender, afterSequence)

    private fun liveSnapshot(slot: AtomicReference<LivePeer?>, afterSequence: Long): LivePeerSnapshot? {
        require(afterSequence >= 0)
        if (!active.get()) return null
        val latest = slot.get() ?: return null
        if (latest.sequence <= afterSequence) return null
        val result = LivePeerSnapshot(latest.sequence, latest.arrivalNs, latest.payload.copyOf(),
            if (afterSequence == 0L) null else latest.sequence - afterSequence - 1,
            latest.stagingDropped)
        return result.takeIf { active.get() && slot.get() === latest }
    }

    /**
     * Call on the receiver terminal after the final STATUS, including when its marker is absent.
     * An optional numeric outcome row is retained in the sender's evidence.
     */
    fun terminal(finalSequence: Long?, cleanupSucceeded: Boolean,
                 outcome: TelemetryRow? = null, failure: Boolean = false,
                 skipReason: ReceiverTelemetrySession.FinalSkipReason? = null): Boolean {
        require(finalSequence == null || finalSequence > 0)
        require(!failure || outcome != null)
        if (!receiverSupported || !active.get()) return false
        val terminal = Terminal(finalSequence, cleanupSucceeded, clock(), skipReason,
            outcome?.copy(detail = outcome.detail.toList()), failure)
        return peerFence.compareAndSet(PeerOpen, terminal)
    }

    /** Stops admission and asynchronously drains accepted evidence and queues the final revision. */
    fun finish(cleanupSucceeded: Boolean = true): Boolean {
        synchronized(gate) {
            if (finishing) return false
            finishing = true
            closePeerAdmission(clearLatest = true)
            senderCleanupSucceeded = cleanupSucceeded
            active.set(false)
            inspectionBridge.getAndSet(null)?.close()
            latestSender.set(null)
            TelemetryRegistry.cleanupUnretainedTail(this)
            if (producers.get() == 0) quiesced.countDown()
            return scheduleLocked()
        }
    }

    private fun scheduleLocked(): Boolean {
        if (scheduled) return true
        scheduled = true
        return try {
            worker.execute(::drain)
            true
        } catch (error: RejectedExecutionException) {
            scheduled = false
            peerDiscarded.set(true)
            closePeerAdmission()
            contentionDropped.set(-1)
            failed(error)
            false
        }
    }

    private fun closePeerAdmission(clearLatest: Boolean = false) {
        peerFence.compareAndSet(PeerOpen, PeerClosed)
        if (!clearLatest) return
        while (true) {
            val before = peerAdmission.get()
            if (before.latest == null || peerAdmission.compareAndSet(before, before.copy(latest = null))) return
        }
    }

    private fun takePeer(): PeerWork {
        while (true) {
            val terminal = (peerFence.get() as? Terminal)?.takeIf {
                !terminalDelivered && peerProducers.get() == 0
            }
            val before = peerAdmission.get()
            if (before.first == null) {
                if (terminal != null) terminalDelivered = true
                return PeerWork(emptyList(), terminal)
            }
            if (peerAdmission.compareAndSet(before, before.copy(first = null, second = null))) {
                if (terminal != null) terminalDelivered = true
                return PeerWork(listOfNotNull(before.first, before.second), terminal)
            }
        }
    }

    private fun drainPeer() {
        consumePeer(takePeer())
    }

    private fun consumePeer(work: PeerWork) {
        work.items.forEach { history.accept(TelemetryHistory.Endpoint.RECEIVER, it.payload, it.arrivalNs) }
        work.terminal?.let {
            if (it.outcome != null) collector.event(it.outcome, failure = it.failure)
            history.terminal(TelemetryHistory.Endpoint.RECEIVER,
                it.finalSequence, it.cleanupSucceeded, it.atNs, it.skipReason)
        }
    }

    private fun drain() {
        while (true) {
            val peer: PeerWork
            val finish: Boolean
            val cleanup: Boolean
            synchronized(gate) {
                finish = finishing
                cleanup = senderCleanupSucceeded
            }
            try {
                if (finish) {
                    val ready = try {
                        quiesced.await(250, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        false
                    }
                    if (!ready) {
                        peerDiscarded.set(true)
                        contentionDropped.set(-1)
                        failed(IllegalStateException("Telemetry producer still active at finish"))
                        worker.shutdown()
                        onFinished()
                        return
                    }
                }
                peer = takePeer()
                if (peer.items.isEmpty() && peer.terminal == null && !finish) {
                    synchronized(gate) {
                        if (!finishing) {
                            scheduled = false
                            return
                        }
                    }
                    continue
                }
                consumePeer(peer)
                if (finish) {
                    closePeerAdmission(clearLatest = true)
                    val now = clock()
                    val payload = collector.publish(final = true)
                    val final = SessionTelemetryProtocol.parse(payload, "sender")
                    history.accept(TelemetryHistory.Endpoint.SENDER, payload, now)
                    history.terminal(TelemetryHistory.Endpoint.SENDER, final.sequence, cleanup, now)
                    history.finish(now)?.let { revisions.submit(TelemetryReportRevisions.Revision.FINAL, it) }
                    worker.shutdown()
                    onFinished()
                    return
                }
                submitRevisions()
            } catch (error: RuntimeException) {
                peerDiscarded.set(true)
                closePeerAdmission()
                contentionDropped.set(-1)
                failed(error)
                if (finish) {
                    worker.shutdown()
                    onFinished()
                    return
                }
            }
        }
    }

    private fun submitRevisions() {
        if (!initialSubmitted) {
            history.initial()?.let {
                initialSubmitted = revisions.submit(TelemetryReportRevisions.Revision.INITIAL, it)
            }
        }
        if (!windowSubmitted) {
            history.closeWindow(clock())?.let {
                windowSubmitted = revisions.submit(TelemetryReportRevisions.Revision.WINDOW_CLOSED, it)
            }
        }
    }
}
