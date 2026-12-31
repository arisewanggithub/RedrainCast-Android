package org.screencopy.receiver.media

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import dev.redrain.cast.diagnostics.*

internal class TrackStoppedException : IllegalStateException("Track decoder is stopped")

abstract class TrackWorker(
    name: String,
    private val maxBytes: Int,
    private val failure: (String, String) -> Unit,
    private val track: Int = 0,
    private val prepareThread: () -> Unit = {},
    private val maxPackets: Int = 48,
    private val maxSpanUs: Long = 250_000
) : AutoCloseable {
    init { require(maxPackets > 0 && maxSpanUs >= 0) }
    private val queue = ArrayDeque<AccessUnit>()
    private var dequeuedPackets = 0L
    private val admittedAt = ArrayDeque<Long>()
    @Volatile internal var statisticsEnabled = false
    @Volatile private var statisticsDemand: AtomicLong? = null
    internal fun useStatisticsDemand(demand: AtomicLong) { statisticsDemand = demand }
    protected fun statisticsEpoch(): Long {
        val demand = statisticsDemand
        return if (demand != null) demand.get().takeIf { it and 1L != 0L } ?: 0L
        else if (statisticsEnabled) 1L else 0L
    }
    @Volatile internal var diagnosticSession = 0L
    @Volatile internal var diagnosticGeneration = 0
    private val inputProgress = AudioInputProgress()
    private val workerProgress = AudioCausalProgress { stage, values, at, sequence ->
        if (track == 2) TelemetryRegistry.causalProgress(diagnosticSession, stage, diagnosticGeneration, values, at, sequence)
    }
    private fun causalEnabled(): Boolean = track == 2 && TelemetryRegistry.has("receiver", diagnosticSession)
    protected fun causalPhase(phase: Long) {
        if (causalEnabled()) workerProgress.phase(phase, causalNowNs())
    }
    protected fun causalInterval(begin: Long, end: Long, cpu: Long, kind: Long) {
        if (causalEnabled()) workerProgress.interval(begin, end, cpu, kind)
    }
    protected open fun causalNowNs(): Long = System.nanoTime()
    protected open fun admissionNowNs(): Long = System.nanoTime()
    @Volatile protected var lastAudioAdmissionNs: Long? = null
        private set
    private data class QueueDiagnostic(val stage: DiagnosticStage, val session: Long, val generation: Int,
                                       val firstPts: Long, val lastPts: Long, val count: Int,
                                       val bytes: Int, val oldestAtNs: Long?, val spanUs: Long,
                                       val atNs: Long, val sequence: Long,
                                       val token: DiagnosticRecorder.ReceiverQueueToken)
    private var queueDiagnosticSequence = 0L
    private fun captureDiagnosticQueue(stage: DiagnosticStage, packet: AccessUnit, session: Long,
                                       generation: Int, token: DiagnosticRecorder.ReceiverQueueToken?): QueueDiagnostic? {
        if (token == null) return null
        return QueueDiagnostic(stage, session, generation,
            queue.firstOrNull()?.ptsUs ?: packet.ptsUs, queue.lastOrNull()?.ptsUs ?: packet.ptsUs,
            queue.size, budget.bytesLocked(), admittedAt.firstOrNull(), budget.spanLocked(),
            System.nanoTime(), ++queueDiagnosticSequence, token)
    }
    private fun diagnosticQueue(snapshot: QueueDiagnostic?, capture: TelemetryRegistry.ReceiverQueueCapture?) {
        if (snapshot == null) return
        val diagnostics = RemoteDiagnostics.recorder
        diagnostics.receiverQueue(snapshot.session, snapshot.generation, snapshot.stage,
            snapshot.firstPts, snapshot.lastPts, snapshot.count, snapshot.bytes, maxPackets, maxBytes,
            snapshot.oldestAtNs, snapshot.spanUs, maxSpanUs, snapshot.atNs, snapshot.sequence,
            snapshot.token, capture)
    }
    private val monitor = Object()
    private val budget = PacketBudget(maxBytes, maxSpanUs)
    private val liveQueue = LiveQueueSource()
    internal fun liveQueueSource(): LiveQueueSource = liveQueue

    protected val running = AtomicBoolean(true)
    @Volatile internal var workerRetirementStarted = false
        private set
    private val releaseClaimed = AtomicBoolean()
    @Volatile internal var workerRetirementComplete = false
        private set
    protected fun retireAtWorkerBoundary() {
        check(isWorkerThread())
        workerRetirementStarted = true
        running.set(false)
    }
    private val thread = Thread({ runTrack() }, name)
    internal fun isWorkerThread(): Boolean = Thread.currentThread() === thread
    protected fun wakeWorker() { java.util.concurrent.locks.LockSupport.unpark(thread) }

    fun start() {
        causalPhase(CausalEvidence.phases.indexOf("THREAD_START").toLong())
        thread.start()
    }
    protected open fun packetEvent(kind: String, packet: AccessUnit, queued: Int, sequence: Long, atNs: Long) {}
    protected open fun packetDequeued(packet: AccessUnit) {}
    private data class PacketEvent(val kind: String, val packet: AccessUnit, val queued: Int,
                                   val sequence: Long)
    private var packetEventSequence = 0L
    private fun capturePacketEvent(kind: String, packet: AccessUnit) =
        PacketEvent(kind, packet, queue.size, ++packetEventSequence)
    private fun publishPacketEvent(event: PacketEvent?) {
        // The sequence marks queue order; this clock reading marks callback publication.
        if (event != null) packetEvent(event.kind, event.packet, event.queued, event.sequence, causalNowNs())
    }
    @Volatile protected var retainedInputBytes: Int = 0
        private set
    private var retainedDecodedBytes = 0
    private var retainedDecodedPackets = 0
    @Volatile private var retentionObservation = RetentionSnapshot(0, 0, 0, 0)
    private fun publishRetention() {
        retentionObservation = RetentionSnapshot(retainedDecodedBytes, retainedDecodedPackets,
            budget.bytesLocked(), queue.size)
    }
    protected fun reserveInputBytes(bytes: Int): Boolean {
        val session = diagnosticSession
        val generation = diagnosticGeneration
        val timing = if (track == 2) RemoteDiagnostics.recorder.audioTiming(session) else null
        val (accepted, state) = synchronized(monitor) {
            require(bytes >= 0)
            if (budget.bytesLocked().toLong() + retainedInputBytes + bytes > maxBytes) {
                if (diagnosticSession == session && diagnosticGeneration == generation)
                    timing?.pressure(causalNowNs(), session, generation, DiagnosticAudioTiming.RESERVATION_BYTES)
                false to null
            }
            else {
                retainedInputBytes += bytes
                true to if (bytes > 0) captureQueueStatistics(panelOnly = true) else null
            }
        }
        publishQueueStatistics(state)
        return accepted
    }
    protected fun retainDecodedInput(bytes: Int) = synchronized(monitor) {
        require(bytes in 0..(retainedInputBytes - retainedDecodedBytes))
        retainedDecodedBytes += bytes
        retainedDecodedPackets++
        publishRetention()
    }
    protected fun releaseInputReservation(bytes: Int) {
        val state = synchronized(monitor) {
            require(bytes in 0..(retainedInputBytes - retainedDecodedBytes))
            retainedInputBytes -= bytes
            monitor.notifyAll()
            if (bytes > 0) captureQueueStatistics(panelOnly = true) else null
        }
        publishQueueStatistics(state)
    }
    protected fun releaseDecodedInput(bytes: Int) {
        val state = synchronized(monitor) {
            require(retainedDecodedPackets > 0 && bytes in 0..retainedDecodedBytes)
            retainedDecodedBytes -= bytes
            retainedDecodedPackets--
            retainedInputBytes -= bytes
            publishRetention()
            monitor.notifyAll()
            if (bytes > 0) captureQueueStatistics(panelOnly = true) else null
        }
        publishQueueStatistics(state)
    }
    protected fun clearInputRetention() {
        val state = synchronized(monitor) {
            val changed = retainedInputBytes > 0
            retainedInputBytes = 0
            retainedDecodedBytes = 0
            retainedDecodedPackets = 0
            publishRetention()
            monitor.notifyAll()
            if (changed) captureQueueStatistics(panelOnly = true) else null
        }
        publishQueueStatistics(state)
    }

    internal fun queuedPackets(): Int = retentionObservation.encodedPackets
    protected fun inputQueueBoundary(): Long = synchronized(monitor) {
        Math.addExact(dequeuedPackets, queue.size.toLong())
    }
    protected fun dequeuedThrough(boundary: Long): Boolean = synchronized(monitor) {
        dequeuedPackets >= boundary
    }
    protected data class RetentionSnapshot(val decodedBytes: Int, val decodedPackets: Int,
                                           val encodedBytes: Int, val encodedPackets: Int)
    protected fun retentionSnapshot(): RetentionSnapshot = retentionObservation
    protected fun reservationPressure(bytes: Int): QueuePressure? = synchronized(monitor) {
        if (queue.isEmpty()) return@synchronized null
        val encoded = budget.bytesLocked()
        val span = budget.spanLocked()
        QueuePressure(track, QueueLimit.BYTES, queue.size, encoded + retainedInputBytes, queue.size,
            encoded.toLong() + retainedInputBytes + bytes, span, maxPackets, maxBytes, maxSpanUs,
            detectedAtNs = causalNowNs(), incomingPtsUs = queue.first().ptsUs,
            encodedBytes = encoded, retainedDecodedBytes = retainedDecodedBytes,
            reservationPressure = true)
    }
    private data class QueueObservation(val value: EncodedQueueStatistics, val oldestAtNs: Long?,
        val epoch: Long, val sequence: Long, val window: Long = 0, val session: Long = 0,
        val generation: Int = 0, val pressureSequence: Long = 0)
    private val queueObservation = AtomicReference(QueueObservation(
        EncodedQueueStatistics(0, 0, 0, null, maxBytes, maxPackets, maxSpanUs), null, 0, 0))
    private val panelWindow = AtomicLong()
    private fun queueValue(observed: QueueObservation): EncodedQueueStatistics = observed.value.copy(
        oldestAgeMs = observed.oldestAtNs?.let { (System.nanoTime() - it).coerceAtLeast(0) / 1_000_000 })
    internal fun queueStatistics(): EncodedQueueStatistics = queueValue(queueObservation.get())
    internal fun panelQueueStatistics(): EncodedQueueStatistics? {
        val epoch = statisticsEpoch()
        if (epoch == 0L) return null
        var window = 0L
        while (true) {
            val observed = queueObservation.get()
            if (observed.epoch != epoch || observed.session != diagnosticSession ||
                observed.generation != diagnosticGeneration) {
                if (observed.sequence != 0L) return null
                if (window == 0L) window = panelWindow.incrementAndGet()
                if (queueObservation.compareAndSet(observed, observed.copy(window = maxOf(observed.window, window)))) return null
                continue
            }
            // A capture already in flight keeps its old window, even if publication follows this reset.
            if (window == 0L) window = panelWindow.incrementAndGet()
            val current = observed.value
            val reset = observed.copy(value = current.copy(peakEntries = current.entries,
                peakBytes = current.bytes, peakTrackedBytes = current.trackedBytes,
                peakSpanUs = current.spanUs), window = maxOf(observed.window, window))
            if (queueObservation.compareAndSet(observed, reset)) return queueValue(observed)
        }
    }

    private data class QueueState(val sequence: Long, val session: Long, val generation: Int,
                                  val atNs: Long, val count: Int, val bytes: Int, val trackedBytes: Int, val spanUs: Long,
                                  val oldestAtNs: Long?, val liveRequest: Long?,
                                  val telemetry: TelemetryRegistry.ReceiverQueuePublisher?,
                                  val epoch: Long, val window: Long, val pressure: QueuePressure? = null,
                                  val rejected: Boolean = false)
    private var queueStateSequence = 0L
    private var lastQueueStateAtNs = Long.MIN_VALUE
    private fun captureQueueStatistics(pressure: QueuePressure? = null, rejected: Boolean = false,
                                       panelOnly: Boolean = false): QueueState? {
        val request = if (panelOnly) null else liveQueue.beginSample()
        val session = diagnosticSession
        val telemetry = if (!panelOnly && track in 1..2) TelemetryRegistry.receiverQueuePublisher(session) else null
        val epoch = statisticsEpoch()
        if (request == null && telemetry == null && epoch == 0L) return null
        val at = maxOf(System.nanoTime(), lastQueueStateAtNs + 1)
        lastQueueStateAtNs = at
        return QueueState(++queueStateSequence, session, diagnosticGeneration, at, queue.size,
            budget.bytesLocked(), budget.bytesLocked() + retainedInputBytes, budget.spanLocked(),
            admittedAt.firstOrNull().takeIf { admittedAt.size == queue.size }, request, telemetry, epoch,
            panelWindow.get(), pressure, rejected)
    }

    private fun publishQueueStatistics(state: QueueState?) {
        if (state == null) return
        state.liveRequest?.let {
            liveQueue.publish(it, state.session, state.generation, state.atNs, state.count,
                state.bytes, state.oldestAtNs, maxPackets, maxBytes, state.sequence)
        }
        state.telemetry?.publish(track, state.generation, state.count, state.bytes, state.spanUs,
            state.oldestAtNs, maxPackets, maxBytes, state.atNs)
        if (state.epoch == 0L) return
        while (true) {
            val old = queueObservation.get()
            val prior = old.value.takeIf {
                old.epoch == state.epoch && old.session == state.session && old.generation == state.generation
            }
            if (old.sequence >= state.sequence) {
                if (prior == null) return
                // Delayed publication can still contribute peaks/pressure, but never replace newer queue state.
                val peaks = old.window == state.window
                val pressure = state.pressure != null && state.sequence > old.pressureSequence
                if (!pressure && (!peaks || (state.count <= old.value.peakEntries &&
                    state.bytes <= old.value.peakBytes && state.trackedBytes <= old.value.peakTrackedBytes &&
                    state.spanUs <= old.value.peakSpanUs))) return
                val updated = old.copy(value = old.value.copy(
                    peakEntries = if (peaks) maxOf(old.value.peakEntries, state.count) else old.value.peakEntries,
                    peakBytes = if (peaks) maxOf(old.value.peakBytes, state.bytes) else old.value.peakBytes,
                    peakTrackedBytes = if (peaks) maxOf(old.value.peakTrackedBytes, state.trackedBytes) else old.value.peakTrackedBytes,
                    peakSpanUs = if (peaks) maxOf(old.value.peakSpanUs, state.spanUs) else old.value.peakSpanUs,
                    lastPressure = if (pressure) state.pressure else old.value.lastPressure,
                    lastRejected = if (pressure) state.rejected else old.value.lastRejected),
                    pressureSequence = if (pressure) state.sequence else old.pressureSequence)
                if (queueObservation.compareAndSet(old, updated)) return
                continue
            }
            val sameWindow = prior != null && old.window == state.window
            val pressure = if (state.pressure != null && state.sequence > old.pressureSequence) state.pressure
                else prior?.lastPressure
            val rejected = if (state.pressure != null && state.sequence > old.pressureSequence) state.rejected
                else prior?.lastRejected == true
            val candidate = QueueObservation(EncodedQueueStatistics(state.count, state.bytes, state.spanUs,
                null, maxBytes, maxPackets, maxSpanUs,
                if (sameWindow) maxOf(state.count, old.value.peakEntries) else state.count,
                if (sameWindow) maxOf(state.bytes, old.value.peakBytes) else state.bytes,
                if (sameWindow) maxOf(state.spanUs, old.value.peakSpanUs) else state.spanUs,
                pressure, rejected, state.trackedBytes,
                if (sameWindow) maxOf(state.trackedBytes, old.value.peakTrackedBytes) else state.trackedBytes),
                state.oldestAtNs, state.epoch, state.sequence, maxOf(old.window, state.window),
                state.session, state.generation, if (prior == null) 0 else old.pressureSequence)
            val withPressure = if (state.pressure != null) candidate.copy(pressureSequence = state.sequence)
                else candidate
            if (queueObservation.compareAndSet(old, withPressure)) return
        }
    }

    private data class InputCheckpoint(val session: Long, val generation: Int, val atNs: Long,
                                       val sequence: Long, val values: LongArray)
    private var lastInputCheckpoint: InputCheckpoint? = null
    private data class WorkerCheckpoint(val session: Long, val generation: Int, val atNs: Long,
                                        val sequence: Long, val values: LongArray)
    private var causalQueueSequence = 0L
    private var lastDequeueCheckpoint: WorkerCheckpoint? = null
    private data class TimingReservation(val timing: DiagnosticAudioTiming, val event: DiagnosticAudioTiming.QueueEvent)
    private data class AdmissionAttempt(val pressure: QueuePressure?, val rejected: Boolean,
                                        val input: List<InputCheckpoint>, val event: PacketEvent?,
                                        val queueState: QueueState?, val diagnostic: QueueDiagnostic?,
                                        val freeze: CausalEvidence.Cache.Frozen?, val stale: Boolean,
                                        val mayWait: Boolean, val expiredIntentionalHold: Boolean)
    internal var afterRejectionReservationForTest: (() -> Unit)? = null
    internal var afterAdmissionPressureForTest: ((AccessUnit) -> Unit)? = null

    private fun reserveTiming(events: MutableList<TimingReservation>, timing: DiagnosticAudioTiming?,
                              at: Long, generation: Int, packet: AccessUnit, type: Int, a: Long, b: Long) {
        timing ?: return
        timing.reserveQueueEvent(at, generation, packet.diagnosticPacketId, type, a, b)?.let {
            events.add(TimingReservation(timing, it))
        }
    }

    private fun publishTiming(events: MutableList<TimingReservation>) {
        while (events.isNotEmpty()) {
            val reservation = events.removeAt(0)
            reservation.timing.publishQueueEvent(reservation.event)
        }
    }

    private fun attempt(packet: AccessUnit, durationUs: Long, started: Long, deadline: Long?,
                        arrival: Boolean, session: Long, generation: Int,
                        capture: TelemetryRegistry.ReceiverQueueCapture?,
                        token: DiagnosticRecorder.ReceiverQueueToken?,
                        events: MutableList<TimingReservation>, waitOnPressure: ((Long, Boolean) -> Boolean)? = null,
                        previousBoundedPressure: QueuePressure? = null,
                        guardAdmission: ((() -> Unit) -> Boolean)? = null): AdmissionAttempt = synchronized(monitor) {
        if (!running.get()) throw TrackStoppedException()
        val valid = diagnosticSession == session && diagnosticGeneration == generation &&
            (capture == null || capture.current())
        val activeCapture = capture.takeIf { valid }
        val input = ArrayList<InputCheckpoint>(2)
        if (arrival && activeCapture != null) {
            val now = causalNowNs()
            val checkpoint = InputCheckpoint(session, generation, now, ++causalQueueSequence,
                inputProgress.arrival(now, packet.ptsUs, durationUs))
            input.add(checkpoint)
            lastInputCheckpoint = checkpoint
        }
        val timing = packet.diagnosticAudioTiming
        if (timing != null) reserveTiming(events, timing, causalNowNs(), generation, packet,
            DiagnosticAudioTiming.ADMISSION_CHECK, queue.size.toLong(), retainedInputBytes.toLong())
        val now = admissionNowNs()
        val waitedMs = if (deadline == null) 0 else TimeUnit.NANOSECONDS.toMillis(now - started)
        val expired = deadline != null && now - deadline >= 0
        val heldAtDeadline = !arrival && expired && waitOnPressure?.invoke(checkNotNull(deadline), true) == true
        val measuredPressure = budget.pressureLocked(packet, track, maxPackets, waitedMs, retainedInputBytes)?.copy(
            encodedBytes = budget.bytesLocked(), retainedDecodedBytes = retainedDecodedBytes)
            ?: previousBoundedPressure?.takeIf { heldAtDeadline }?.copy(waitedMs = waitedMs)
        val mayWait = deadline != null &&
            (measuredPressure == null || !arrival || waitOnPressure == null ||
                !expired && waitOnPressure(deadline, false))
        val pressure = if (mayWait || deadline == null) measuredPressure else measuredPressure?.copy(waitedMs = 0)
        val queuedBefore = queue.size
        val spanBefore = if (timing?.detailEnabled == true) budget.spanLocked() else 0
        fun enqueue() {
            budget.addCheckedLocked(packet)
            queue.addLast(packet)
        }
        if (guardAdmission != null && !guardAdmission { if (pressure == null) enqueue() })
            throw TrackStoppedException()
        if (timing != null) {
            val now = causalNowNs()
            if (pressure != null) timing.pressure(now, session, generation, pressure.limit.ordinal)
            reserveTiming(events, timing, now, generation, packet,
                if (pressure == null) DiagnosticAudioTiming.ADMITTED else DiagnosticAudioTiming.ADMISSION_PRESSURE,
                queuedBefore.toLong(), retainedInputBytes.toLong())
            if (timing.detailEnabled) reserveTiming(events, timing, now, generation, packet,
                DiagnosticAudioTiming.QUEUE_DETAIL, spanBefore,
                admittedAt.firstOrNull()?.let { (now - it).coerceAtLeast(0) } ?: -1)
        }
        val oversized = pressure != null && packet.bytes.size > pressure.maxBytes
        val rejected = pressure != null && (!mayWait || expired || oversized)
        val expiredIntentionalHold = rejected && heldAtDeadline && !oversized
        var result = pressure
        var freeze: CausalEvidence.Cache.Frozen? = null
        var event: PacketEvent? = null
        var queueState: QueueState? = null
        var diagnostic: QueueDiagnostic? = null
        if (pressure == null) {
            if (guardAdmission == null) enqueue()
            publishRetention()
            if (track == 2) lastAudioAdmissionNs = System.nanoTime()
            if (activeCapture != null) {
                val now = causalNowNs()
                val checkpoint = InputCheckpoint(session, generation, now, ++causalQueueSequence,
                    inputProgress.admitted(now, packet.ptsUs))
                input.add(checkpoint)
                lastInputCheckpoint = checkpoint
            }
            event = capturePacketEvent("admit", packet)
            admittedAt.addLast(System.nanoTime())
            queueState = captureQueueStatistics()
            if (valid) diagnostic = captureDiagnosticQueue(DiagnosticStage.ADMITTED, packet, session, generation, token)
            monitor.notifyAll()
        } else if (rejected) {
            val at = causalNowNs()
            result = pressure.copy(detectedAtNs = at, incomingPtsUs = packet.ptsUs)
            if (statisticsEpoch() != 0L) queueState = captureQueueStatistics(result, true)
            if (activeCapture != null) {
                val worker = lastDequeueCheckpoint?.takeIf { it.session == session && it.generation == generation }
                val lastInput = lastInputCheckpoint?.takeIf { it.session == session && it.generation == generation }
                freeze = activeCapture.reserve(generation, result, lastInput?.atNs,
                    lastInput?.sequence ?: 0, lastInput?.values, worker?.atNs, worker?.sequence ?: 0, worker?.values)
            }
            if (valid && !mayWait)
                diagnostic = captureDiagnosticQueue(DiagnosticStage.REJECTED, packet, session, generation, token)
        } else if (statisticsEpoch() != 0L) {
            queueState = captureQueueStatistics(pressure.copy(detectedAtNs = causalNowNs(),
                incomingPtsUs = packet.ptsUs), false)
        }
        AdmissionAttempt(result, rejected, input, event, queueState, diagnostic, freeze, !valid, mayWait,
            expiredIntentionalHold)
    }

    private fun publishAttempt(capture: TelemetryRegistry.ReceiverQueueCapture?,
                               token: DiagnosticRecorder.ReceiverQueueToken?, generation: Int, packet: AccessUnit,
                               attempt: AdmissionAttempt) {
        if (attempt.freeze != null && capture != null) {
            afterRejectionReservationForTest?.invoke()
            capture.commit(attempt.freeze)
        }
        if (attempt.stale) {
            capture?.lost()
            token?.let { RemoteDiagnostics.recorder.receiverQueueFenced(it, System.nanoTime()) }
        }
        attempt.input.forEach { capture?.progress(CausalEvidence.Stage.INPUT, generation, it.atNs, it.values, it.sequence) }
        publishQueueStatistics(attempt.queueState)
        diagnosticQueue(attempt.diagnostic, capture)
        if (attempt.pressure != null && !attempt.rejected) afterAdmissionPressureForTest?.invoke(packet)
    }

    private fun admission(packet: AccessUnit, durationUs: Long, started: Long, deadline: Long?,
                          arrival: Boolean, waitOnPressure: ((Long, Boolean) -> Boolean)? = null,
                          previousBoundedPressure: QueuePressure? = null,
                          guardAdmission: ((() -> Unit) -> Boolean)? = null): AdmissionAttempt {
        val session = diagnosticSession
        val generation = diagnosticGeneration
        val capture = if (track == 2) TelemetryRegistry.beginReceiverQueueCapture(session) else null
        val token = if (track == 2) RemoteDiagnostics.recorder.receiverQueueToken(session) else null
        val events = ArrayList<TimingReservation>(3)
        val result = try {
            val value = attempt(packet, durationUs, started, deadline, arrival, session, generation, capture, token,
                events, waitOnPressure, previousBoundedPressure, guardAdmission)
            publishTiming(events)
            publishAttempt(capture, token, generation, packet, value)
            value
        } finally {
            try { publishTiming(events) } finally { capture?.close() }
        }
        publishPacketEvent(result.event)
        return result
    }

    fun tryOffer(packet: AccessUnit, durationUs: Long = -1): QueuePressure? =
        admission(packet.also { it.markReceiverArrival(causalNowNs()) }, durationUs, 0, null, true).pressure

    internal fun tryOfferGuarded(packet: AccessUnit, durationUs: Long,
                                 guardAdmission: (() -> Unit) -> Boolean): QueuePressure? =
        admission(packet.also { it.markReceiverArrival(causalNowNs()) }, durationUs, 0, null, true,
            guardAdmission = guardAdmission).pressure

    fun offer(packet: AccessUnit, durationUs: Long = -1) {
        boundedOffer(packet, durationUs, waitOnPressure = null)
    }

    internal fun tryOfferWaitingOnPressure(packet: AccessUnit, durationUs: Long,
                                           waitOnPressure: (deadlineNs: Long, expired: Boolean) -> Boolean): QueuePressure? =
        boundedOffer(packet, durationUs, waitOnPressure)

    private fun boundedOffer(packet: AccessUnit, durationUs: Long,
                             waitOnPressure: ((Long, Boolean) -> Boolean)?): QueuePressure? {
        packet.markReceiverArrival(causalNowNs())
        val started = admissionNowNs()
        val deadline = started + TimeUnit.MILLISECONDS.toNanos(250)
        var arrival = true
        var previousBoundedPressure: QueuePressure? = null
        while (true) {
            val result = admission(packet, durationUs, started, deadline, arrival,
                waitOnPressure, previousBoundedPressure)
            arrival = false
            if (result.pressure == null) return null
            if (!result.mayWait) return result.pressure
            if (result.rejected) throw QueueCongestionException(result.pressure, result.expiredIntentionalHold)
            if (waitOnPressure != null) previousBoundedPressure = result.pressure
            synchronized(monitor) {
                if (!running.get()) throw TrackStoppedException()
                val remaining = deadline - admissionNowNs()
                if (remaining > 0 && budget.pressureLocked(packet, track, maxPackets,
                        retainedBytes = retainedInputBytes) != null)
                    TimeUnit.NANOSECONDS.timedWait(monitor, remaining)
            }
        }
    }

    protected fun next(onEmpty: () -> Unit = {}): AccessUnit? {
        val session = diagnosticSession
        val generation = diagnosticGeneration
        val capture = if (track == 2) TelemetryRegistry.beginReceiverQueueCapture(session) else null
        val token = if (track == 2) RemoteDiagnostics.recorder.receiverQueueToken(session) else null
        val events = ArrayList<TimingReservation>(1)
        var event: PacketEvent? = null
        val packet = try {
            var queueState: QueueState? = null
            var diagnostic: QueueDiagnostic? = null
            var input: InputCheckpoint? = null
            var worker: WorkerCheckpoint? = null
            var stale = false
            val packet = synchronized(monitor) {
                if (queue.isEmpty() && running.get()) {
                    // This correctness callback linearizes the empty transition with admission.
                    onEmpty()
                    monitor.wait(2)
                }
                if (queue.isEmpty()) {
                    queueState = captureQueueStatistics()
                    null
                } else queue.removeFirst().also {
                    val valid = diagnosticSession == session && diagnosticGeneration == generation &&
                        (capture == null || capture.current())
                    stale = !valid
                    dequeuedPackets = Math.addExact(dequeuedPackets, 1L)
                    if (it.diagnosticAudioTiming != null) reserveTiming(events, it.diagnosticAudioTiming,
                        causalNowNs(), generation, it, DiagnosticAudioTiming.DEQUEUED, it.ptsUs, it.bytes.size.toLong())
                    if (admittedAt.isNotEmpty()) admittedAt.removeFirst()
                    budget.removeLocked()
                    publishRetention()
                    if (valid && capture != null) {
                        val now = causalNowNs()
                        input = InputCheckpoint(session, generation, now, ++causalQueueSequence,
                            inputProgress.dequeued(now, it.ptsUs))
                        lastInputCheckpoint = input
                        val checkpoint = workerProgress.captureDequeue(now, it.ptsUs)
                        worker = WorkerCheckpoint(session, generation, now, checkpoint.sequence, checkpoint.values)
                        lastDequeueCheckpoint = worker
                    }
                    queueState = captureQueueStatistics()
                    if (valid) diagnostic = captureDiagnosticQueue(DiagnosticStage.COMPLETE, it, session, generation, token)
                    event = capturePacketEvent("dequeue", it)
                    monitor.notifyAll()
                }
            }
            publishTiming(events)
            if (packet != null) {
                if (stale) {
                    capture?.lost()
                    token?.let { RemoteDiagnostics.recorder.receiverQueueFenced(it, System.nanoTime()) }
                }
                input?.let { capture?.progress(CausalEvidence.Stage.INPUT, generation, it.atNs, it.values, it.sequence) }
                worker?.let { capture?.progress(CausalEvidence.Stage.WORKER, it.generation, it.atNs, it.values, it.sequence) }
            }
            publishQueueStatistics(queueState)
            diagnosticQueue(diagnostic, capture)
            packet
        } finally {
            try { publishTiming(events) } finally { capture?.close() }
        }
        publishPacketEvent(event)
        if (packet != null) packetDequeued(packet)
        return packet
    }

    private fun runTrack() {
        try {
            causalPhase(CausalEvidence.phases.indexOf("THREAD_PREPARE").toLong())
            prepareThread()
            while (running.get()) {
                if (causalEnabled()) workerProgress.begin(causalNowNs())
                TelemetryRegistry.evidence("receiver", diagnosticSession, track, diagnosticGeneration,
                    IncidentEvidence.Stage.WORKER_BEGIN)
                step()
                if (causalEnabled()) workerProgress.end(causalNowNs())
                TelemetryRegistry.evidence("receiver", diagnosticSession, track, diagnosticGeneration,
                    IncidentEvidence.Stage.WORKER_END)
            }
        } catch (e: InterruptedException) {
            if (running.get()) failure("DECODER_FAILED", "Playback interrupted unexpectedly")
        } catch (e: Exception) {
            if (running.get()) failure(if (e is PlaybackException) e.code else "DECODER_FAILED", describeFailure(e))
        } finally {
            if (workerRetirementStarted) {
                try {
                    if (releaseClaimed.compareAndSet(false, true)) release()
                    synchronized(monitor) {
                        queue.clear(); admittedAt.clear(); budget.clearLocked()
                        publishRetention()
                        monitor.notifyAll()
                    }
                    workerRetirementComplete = true
                } catch (error: Exception) {
                    failure("DECODER_FAILED", describeFailure(error))
                }
            }
        }
    }

    protected abstract fun step()
    protected open fun describeFailure(error: Exception): String =
        if (error is AudioClockException) "Audio stage=OUTPUT_CLOCK exception=AudioClockException: ${error.message}"
        else "Playback failed: ${error.message ?: error.javaClass.simpleName}"
    protected abstract fun release()
    protected open fun unblock() {}

    fun halt() {
        if (!running.getAndSet(false)) return
        synchronized(monitor) { monitor.notifyAll() }
        try {
            unblock()
        } finally {
            thread.interrupt()
        }
    }

    final override fun close() {
        if (workerRetirementComplete) return
        try {
            halt()
        } finally {
            try {
                if (Thread.currentThread() !== thread && thread.isAlive) {
                    thread.join(2000)
                    check(!thread.isAlive) { "Decoder did not stop within two seconds" }
                }
                if (!workerRetirementStarted || releaseClaimed.compareAndSet(false, true)) release()
                else check(workerRetirementComplete) { "Worker-owned decoder retirement did not complete" }
            } finally {
                val queueState = synchronized(monitor) {
                    queue.clear(); admittedAt.clear(); budget.clearLocked()
                    publishRetention()
                    val state = captureQueueStatistics()
                    monitor.notifyAll()
                    state
                }
                publishQueueStatistics(queueState)
            }
        }
    }
}
