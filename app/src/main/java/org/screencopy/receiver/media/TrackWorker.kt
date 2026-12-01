package org.screencopy.receiver.media

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
    private val inputProgress = AudioInputProgress { values, at ->
        if (track == 2) TelemetryRegistry.causalProgress(diagnosticSession, CausalEvidence.Stage.INPUT,
            diagnosticGeneration, values, at)
    }
    private val workerProgress = AudioCausalProgress { stage, values, at ->
        if (track == 2) TelemetryRegistry.causalProgress(diagnosticSession, stage, diagnosticGeneration, values, at)
    }
    private fun causalEnabled(): Boolean = track == 2 && TelemetryRegistry.has("receiver", diagnosticSession)
    protected fun causalPhase(phase: Long) {
        if (causalEnabled()) workerProgress.phase(phase, causalNowNs())
    }
    protected fun causalInterval(begin: Long, end: Long, cpu: Long, kind: Long) {
        if (causalEnabled()) workerProgress.interval(begin, end, cpu, kind)
    }
    protected open fun causalNowNs(): Long = System.nanoTime()
    @Volatile protected var lastAudioAdmissionNs: Long? = null
        private set
    private fun diagnosticQueue(stage: DiagnosticStage, packet: AccessUnit) {
        val diagnostics = RemoteDiagnostics.recorder
        if (track != 2 || !diagnostics.enabled("receiver", diagnosticSession, DiagnosticKind.AUDIO_QUEUE)) return
        diagnostics.receiverQueue(diagnosticSession, diagnosticGeneration, stage,
            queue.firstOrNull()?.ptsUs ?: packet.ptsUs, queue.lastOrNull()?.ptsUs ?: packet.ptsUs,
            queue.size, budget.bytesLocked(), maxPackets, maxBytes, admittedAt.firstOrNull(),
            budget.spanLocked(), maxSpanUs, System.nanoTime())
    }
    private val monitor = Object()
    private val budget = PacketBudget(maxBytes, maxSpanUs)
    private val liveQueue = LiveQueueSource()
    internal fun liveQueueSource(): LiveQueueSource = liveQueue

    private fun sampleLiveQueue() {
        val request = liveQueue.beginSample() ?: return
        liveQueue.publish(request, diagnosticSession, diagnosticGeneration, System.nanoTime(), queue.size,
            budget.bytesLocked(), admittedAt.firstOrNull().takeIf { admittedAt.size == queue.size },
            maxPackets, maxBytes)
    }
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

    fun start() {
        causalPhase(CausalEvidence.phases.indexOf("THREAD_START").toLong())
        thread.start()
    }
    protected open fun packetEvent(kind: String, packet: AccessUnit, queued: Int) {}
    @Volatile protected var retainedInputBytes: Int = 0
        private set
    private var retainedDecodedBytes = 0
    private var retainedDecodedPackets = 0
    @Volatile private var retentionObservation = RetentionSnapshot(0, 0, 0, 0)
    private fun publishRetention() {
        retentionObservation = RetentionSnapshot(retainedDecodedBytes, retainedDecodedPackets,
            budget.bytesLocked(), queue.size)
    }
    protected fun reserveInputBytes(bytes: Int): Boolean = synchronized(monitor) {
        require(bytes >= 0)
        if (budget.bytesLocked().toLong() + retainedInputBytes + bytes > maxBytes) {
            if (track == 2) {
                RemoteDiagnostics.recorder.audioTiming(diagnosticSession)?.let {
                    it.pressure(causalNowNs(), diagnosticSession, diagnosticGeneration,
                        DiagnosticAudioTiming.RESERVATION_BYTES)
                }
            }
            false
        }
        else {
            retainedInputBytes += bytes
            true
        }
    }
    protected fun retainDecodedInput(bytes: Int) = synchronized(monitor) {
        require(bytes in 0..(retainedInputBytes - retainedDecodedBytes))
        retainedDecodedBytes += bytes
        retainedDecodedPackets++
        publishRetention()
    }
    protected fun releaseInputReservation(bytes: Int) = synchronized(monitor) {
        require(bytes in 0..(retainedInputBytes - retainedDecodedBytes))
        retainedInputBytes -= bytes
        monitor.notifyAll()
    }
    protected fun releaseDecodedInput(bytes: Int) = synchronized(monitor) {
        require(retainedDecodedPackets > 0 && bytes in 0..retainedDecodedBytes)
        retainedDecodedBytes -= bytes
        retainedDecodedPackets--
        retainedInputBytes -= bytes
        publishRetention()
        monitor.notifyAll()
    }
    protected fun clearInputRetention() = synchronized(monitor) {
        retainedInputBytes = 0
        retainedDecodedBytes = 0
        retainedDecodedPackets = 0
        publishRetention()
        monitor.notifyAll()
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
            encodedBytes = encoded, retainedDecodedBytes = retainedDecodedBytes)
    }
    private data class QueueObservation(val value: EncodedQueueStatistics, val oldestAtNs: Long?, val epoch: Long)
    @Volatile private var queueObservation = QueueObservation(
        EncodedQueueStatistics(0, 0, 0, null, maxBytes, maxPackets, maxSpanUs), null, 0)
    internal fun queueStatistics(): EncodedQueueStatistics {
        val observed = queueObservation
        return observed.value.copy(oldestAgeMs =
            observed.oldestAtNs?.let { (System.nanoTime() - it).coerceAtLeast(0) / 1_000_000 })
    }
    internal fun panelQueueStatistics(): EncodedQueueStatistics? {
        val epoch = statisticsEpoch()
        val observed = queueObservation
        if (epoch == 0L || observed.epoch != epoch) return null
        return observed.value.copy(oldestAgeMs =
            observed.oldestAtNs?.let { (System.nanoTime() - it).coerceAtLeast(0) / 1_000_000 })
    }

    private fun publishQueueStatistics() {
        sampleLiveQueue()
        if (TelemetryRegistry.has("receiver", diagnosticSession) && track in 1..2) {
            val now = System.nanoTime()
            TelemetryRegistry.receiverQueueState(diagnosticSession, track, diagnosticGeneration,
                queue.size, budget.bytesLocked(), budget.spanLocked(), admittedAt.firstOrNull(),
                maxPackets, maxBytes, now)
        }
        val epoch = statisticsEpoch()
        if (epoch == 0L) return
        queueObservation = QueueObservation(EncodedQueueStatistics(queue.size, budget.bytesLocked(),
            budget.spanLocked(),
            null, maxBytes, maxPackets, maxSpanUs), admittedAt.firstOrNull(), epoch)
    }

    private fun rejected(pressure: QueuePressure, packet: AccessUnit): QueuePressure {
        val at = causalNowNs()
        val enriched = pressure.copy(detectedAtNs = at, incomingPtsUs = packet.ptsUs,
            encodedBytes = budget.bytesLocked(), retainedDecodedBytes = retainedDecodedBytes)
        if (causalEnabled()) {
            TelemetryRegistry.receiverRejection(diagnosticSession, diagnosticGeneration, enriched)
            TelemetryRegistry.freezeReceiver(diagnosticSession, diagnosticGeneration, at)
        }
        return enriched
    }

    private fun timingAdmission(packet: AccessUnit, pressure: QueuePressure?) {
        val timing = packet.diagnosticAudioTiming ?: return
        val now = causalNowNs()
        if (pressure != null) timing.pressure(now, diagnosticSession, diagnosticGeneration, pressure.limit.ordinal)
        timing.record(now, diagnosticGeneration, packet.diagnosticPacketId,
            if (pressure == null) DiagnosticAudioTiming.ADMITTED else DiagnosticAudioTiming.ADMISSION_PRESSURE,
            queue.size.toLong(), retainedInputBytes.toLong())
        if (timing.detailEnabled) {
            val span = budget.spanLocked()
            val age = admittedAt.firstOrNull()?.let { (now - it).coerceAtLeast(0) } ?: -1
            timing.record(now, diagnosticGeneration, packet.diagnosticPacketId,
                DiagnosticAudioTiming.QUEUE_DETAIL, span, age)
        }
    }

    fun tryOffer(packet: AccessUnit, durationUs: Long = -1): QueuePressure? = synchronized(monitor) {
        if (!running.get()) throw TrackStoppedException()
        if (causalEnabled()) inputProgress.arrival(causalNowNs(), packet.ptsUs, durationUs)
        packet.diagnosticAudioTiming?.record(causalNowNs(), diagnosticGeneration, packet.diagnosticPacketId,
            DiagnosticAudioTiming.ADMISSION_CHECK, queue.size.toLong(), retainedInputBytes.toLong())
        val pressure = budget.pressureLocked(packet, track, maxPackets, retainedBytes = retainedInputBytes)
        timingAdmission(packet, pressure)
        if (pressure == null) {
            budget.addCheckedLocked(packet)
            queue.addLast(packet)
            publishRetention()
            if (track == 2) lastAudioAdmissionNs = System.nanoTime()
            if (causalEnabled()) inputProgress.admitted(causalNowNs(), packet.ptsUs)
            packetEvent("admit", packet, queue.size)
            admittedAt.addLast(System.nanoTime())
            publishQueueStatistics()
            monitor.notifyAll()
        }
        val result = pressure?.let { rejected(it, packet) }
        diagnosticQueue(if (result == null) DiagnosticStage.ADMITTED else DiagnosticStage.REJECTED, packet)
        result
    }

    fun offer(packet: AccessUnit, durationUs: Long = -1) {
        val started = System.nanoTime()
        val deadline = started + TimeUnit.MILLISECONDS.toNanos(250)
        synchronized(monitor) {
            if (causalEnabled()) inputProgress.arrival(causalNowNs(), packet.ptsUs, durationUs)
            while (true) {
                if (!running.get()) throw TrackStoppedException()
                packet.diagnosticAudioTiming?.record(causalNowNs(), diagnosticGeneration, packet.diagnosticPacketId,
                    DiagnosticAudioTiming.ADMISSION_CHECK, queue.size.toLong(), retainedInputBytes.toLong())
                val pressure = budget.pressureLocked(packet, track, maxPackets, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                    retainedInputBytes)
                timingAdmission(packet, pressure)
                if (pressure == null) {
                    budget.addCheckedLocked(packet)
                    queue.addLast(packet)
                    publishRetention()
                    if (track == 2) lastAudioAdmissionNs = System.nanoTime()
                    if (causalEnabled()) inputProgress.admitted(causalNowNs(), packet.ptsUs)
                    packetEvent("admit", packet, queue.size)
                    admittedAt.addLast(System.nanoTime())
                    publishQueueStatistics()
                    monitor.notifyAll()
                    diagnosticQueue(DiagnosticStage.ADMITTED, packet)
                    return
                }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0 || packet.bytes.size > pressure.maxBytes)
                    throw QueueCongestionException(rejected(pressure, packet))
                TimeUnit.NANOSECONDS.timedWait(monitor, remaining)
            }
        }
    }

    protected fun next(onEmpty: () -> Unit = {}): AccessUnit? = synchronized(monitor) {
        sampleLiveQueue()
        if (queue.isEmpty() && running.get()) {
            // Linearize the empty transition with admission; the callback must not block.
            onEmpty()
            monitor.wait(2)
        }
        if (queue.isEmpty()) null else queue.removeFirst().also {
            dequeuedPackets = Math.addExact(dequeuedPackets, 1L)
            it.diagnosticAudioTiming?.record(causalNowNs(), diagnosticGeneration, it.diagnosticPacketId,
                DiagnosticAudioTiming.DEQUEUED, it.ptsUs, it.bytes.size.toLong())
            if (admittedAt.isNotEmpty()) admittedAt.removeFirst()
            budget.removeLocked()
            publishRetention()
            if (causalEnabled()) {
                val now = causalNowNs()
                inputProgress.dequeued(now, it.ptsUs)
                workerProgress.dequeue(now, it.ptsUs)
            }
            publishQueueStatistics()
            diagnosticQueue(DiagnosticStage.COMPLETE, it)
            packetEvent("dequeue", it, queue.size)
            monitor.notifyAll()
        }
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
            } finally {
                synchronized(monitor) {
                    queue.clear(); admittedAt.clear(); budget.clearLocked()
                    publishRetention()
                    publishQueueStatistics()
                    monitor.notifyAll()
                }
            }
        }
    }
}
