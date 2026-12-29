package dev.screencopy.sender

import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.locks.ReentrantLock
import org.screencopy.receiver.protocol.AudioPacketTiming
import dev.redrain.cast.diagnostics.*

internal enum class RecoveryAudioCoverage { WAITING, READY, LOST }

/** Capture readers wait only for bounded local admission, never while holding a network writer lock. */
class MediaBudget internal constructor(private val withAudio: Boolean, private val clock: () -> Long,
                                       private val admissionNanos: Long, private val withVideo: Boolean = true) {
    constructor(withAudio: Boolean, clock: () -> Long = System::nanoTime) : this(withAudio, clock, 500_000_000L)
    constructor(withVideo: Boolean, withAudio: Boolean, clock: () -> Long = System::nanoTime) :
        this(withAudio, clock, 500_000_000L, withVideo)
    init { require(admissionNanos in 1..500_000_000L) }
    private data class Entry(val message: Wire.Message, val admitted: Long)
    private class LaneSignal(val incarnation: Int = 0) {
        private val semaphore = Semaphore(0)
        private val signalled = AtomicBoolean()
        fun wake() {
            if (signalled.compareAndSet(false, true)) semaphore.release()
        }
        fun await(waitNanos: Long?): Boolean {
            val acquired = if (waitNanos == null) {
                semaphore.acquire()
                true
            } else semaphore.tryAcquire(waitNanos, TimeUnit.NANOSECONDS)
            if (acquired) signalled.set(false)
            return acquired
        }
    }
    private val controls = ArrayDeque<Entry>()
    private val video = ArrayDeque<Entry>()
    private val audio = ArrayDeque<Entry>()
    private val laneLocks = Array(3) { ReentrantLock() }
    private val conditions = Array(3) { laneLocks[it].newCondition() }
    private val signals = Array(3) { Semaphore(0) }
    private val signalled = Array(3) { AtomicBoolean() }
    private val pendingWake = Array(3) { AtomicBoolean() }
    internal var afterLaneSignalForTest: ((Int) -> Unit)? = null
    internal var beforeVideoDrainWaitForTest: (() -> Unit)? = null
    private val videoDrainWaiters = mutableSetOf<LaneSignal>()
    private val anySignal = Semaphore(0)
    private val anySignalled = AtomicBoolean()
    private val mediaBytes = AtomicInteger()
    // Media entries are removed in FIFO order, including recovery trims. Keep extrema
    // separately because Opus timestamps may be shuffled or repeated.
    private class MediaAggregate {
        val entries = ArrayDeque<Entry>()
        val minima = ArrayDeque<Entry>()
        val maxima = ArrayDeque<Entry>()
        var bytes = 0

        fun add(entry: Entry) {
            entries.addLast(entry)
            while (minima.isNotEmpty() && minima.peekLast().message.pts > entry.message.pts) minima.removeLast()
            while (maxima.isNotEmpty() && maxima.peekLast().message.pts < entry.message.pts) maxima.removeLast()
            minima.addLast(entry)
            maxima.addLast(entry)
            bytes += entry.message.payload.size
        }

        fun remove(entry: Entry) {
            check(entries.removeFirst() === entry)
            if (minima.peekFirst() === entry) minima.removeFirst()
            if (maxima.peekFirst() === entry) maxima.removeFirst()
            bytes -= entry.message.payload.size
        }

        fun clear() { entries.clear(); minima.clear(); maxima.clear(); bytes = 0 }

        fun span(): Long {
            val min = (minima.peekFirst() ?: return 0).message.pts
            val max = maxima.peekFirst().message.pts
            return max - min
        }

        fun spanWith(incoming: Long): Long {
            val min = (minima.peekFirst() ?: return 0).message.pts
            val max = maxima.peekFirst().message.pts
            return maxOf(max, incoming) - minOf(min, incoming)
        }
    }
    private val media = Array(3) { MediaAggregate() }
    private fun addMedia(entry: Entry) {
        media[entry.message.track].add(entry)
        mediaBytes.addAndGet(entry.message.payload.size)
    }
    private fun removeMedia(entry: Entry) {
        media[entry.message.track].remove(entry)
        mediaBytes.addAndGet(-entry.message.payload.size)
    }
    private val controlBytes = IntArray(3)
    private val controlCount = IntArray(3)
    private val turn = AtomicInteger(1)
    private val generation = AtomicIntegerArray(3)
    private val v4Incarnation = AtomicIntegerArray(3)
    private val v4Signals = AtomicReferenceArray<LaneSignal?>(3)
    private val v4LastIncarnation = IntArray(3)
    @Volatile private var v4Mode = false
    private val announced = IntArray(3)
    private val ready = AtomicIntegerArray(3)
    private val forwarded = AtomicIntegerArray(3)
    private val readinessDeadline = AtomicLongArray(3)
    private val lastPts = LongArray(3) { -1 }
    private val opusSourcePts = BooleanArray(3)
    private val initialReadyMask = AtomicInteger()
    @Volatile private var started = false
    @Volatile private var trackLocalStartup = false
    private val ending = AtomicBoolean()
    @Volatile private var drainStartedMedia = false
    @Volatile private var terminalPublished = false
    @Volatile private var terminal: Wire.Message? = null
    private val retired = AtomicIntegerArray(3)
    private val retiringTracks = AtomicInteger(2)
    private var recoveryAudioHeld = false
    private var evictedRecoveryCutoffUs: Long? = null
    private var initialAudioPrefixRetired = false
    private val pendingWrites = AtomicReferenceArray<Entry?>(3)
    // Transport retirement may clear lane bookkeeping before its single writer returns.
    private val v4StartedWrites = AtomicReferenceArray<Wire.Message?>(3)
    private val writing = BooleanArray(3)
    private val writeIdentity = arrayOfNulls<Wire.Message>(3)
    private val writerBytes = IntArray(3)
    private val writeBegin = LongArray(3)
    private val writeAdmitted = LongArray(3)
    private val lastWriteMs = LongArray(3)
    @Volatile internal var diagnosticSession = 0L
    private val liveQueues = arrayOf(LiveQueueSource(), LiveQueueSource())
    private val queueStates = arrayOf(SenderQueueState(1), SenderQueueState(2))
    internal fun checkActive() {
        if (ending.get()) throw SessionCancelledException()
    }
    internal fun isActive(): Boolean = !ending.get()

    internal fun liveQueueSource(track: Int): LiveQueueSource? = when (track) {
        1 -> liveQueues[0].takeIf { withVideo }
        2 -> liveQueues[1].takeIf { withAudio }
        else -> null
    }

    private fun sampleLiveQueue(track: Int) {
        val source = liveQueueSource(track) ?: return
        val request = source.beginSample() ?: return
        val queue = if (track == 1) video else audio
        source.publish(request, diagnosticSession, generation.get(track), clock(), queue.size, null,
            queue.peek()?.admitted, 1024, mediaByteLimit(track))
    }

    internal fun enableTrackLocalStartup() {
        check(generation.get(1) == 0 && generation.get(2) == 0) {
            "Track-local startup must be selected before configuration"
        }
        trackLocalStartup = true
    }

    internal fun enableV4() {
        checkActive()
        check(!v4Mode)
        check(generation.get(1) == 0 && generation.get(2) == 0)
        v4Mode = true
        trackLocalStartup = true
    }

    internal fun registerV4Source(track: Int, gen: Int, opus: Boolean = false) = withLane(track.coerceIn(0, 2)) {
        check(v4Mode)
        checkActive()
        require(track in 1..2 && (track != 1 || withVideo) && (track != 2 || withAudio))
        require(gen > 0 && gen == generation.get(track) + 1)
        check(v4Incarnation.get(track) == 0)
        clearV4Queue(track, preserveAudio = false)
        generation.set(track, gen)
        lastPts[track] = -1
        opusSourcePts[track] = track == 2 && opus
        if (track == 2) {
            recoveryAudioHeld = true
            evictedRecoveryCutoffUs = null
            initialAudioPrefixRetired = false
        }
    }

    internal fun attachV4(track: Int, incarnation: Int, config: Wire.Message) = withLane(track.coerceIn(0, 2)) {
        check(v4Mode)
        checkActive()
        require(track in 1..2 && (track != 1 || withVideo) && (track != 2 || withAudio))
        require(incarnation > v4LastIncarnation[track] && config.type == Wire.STREAM_CONFIG &&
            config.track == track && config.session > 0 && config.generation == generation.get(track) &&
            config.generation > 0 && config.payload.size <= 256 * 1024)
        require(config.json().opt("incarnation") == incarnation)
        clearV4Lane(track)
        clearV4Queue(track, preserveAudio = track == 2)
        val queue = if (track == 1) video else audio
        if (queue.size >= 1024) {
            val oldest = queue.removeFirst()
            removeMedia(oldest)
            initialAudioPrefixRetired = true
        }
        queue.addFirst(Entry(config, clock()))
        controlCount[track]++
        controlBytes[track] += config.payload.size
        if (track == 2) {
            recoveryAudioHeld = true
            evictedRecoveryCutoffUs = null
        }
        v4LastIncarnation[track] = incarnation
        v4Signals.getAndSet(track, LaneSignal(incarnation))?.wake()
        v4Incarnation.set(track, incarnation)
        updateIncidentQueue(track)
        signal(track)
        checkActive()
    }

    internal fun retireV4(track: Int, incarnation: Int): Boolean = withLane(track.coerceIn(0, 2)) {
        check(v4Mode)
        require(track in 1..2)
        if (ending.get() || incarnation <= 0 || v4Incarnation.get(track) != incarnation) return@withLane false
        v4Incarnation.set(track, 0)
        v4Signals.getAndSet(track, null)?.wake()
        clearV4Lane(track)
        clearV4Queue(track, preserveAudio = track == 2)
        if (track == 2) recoveryAudioHeld = true
        updateIncidentQueue(track)
        signal(track)
        true
    }

    internal fun readyV4(track: Int, incarnation: Int, gen: Int): Boolean = withLane(track.coerceIn(0, 2)) {
        check(v4Mode)
        checkActive()
        require(track in 1..2)
        if (incarnation <= 0 || v4Incarnation.get(track) != incarnation || gen != generation.get(track))
            return@withLane false
        readyInternal(track, gen)
        true
    }

    internal fun takeV4(track: Int, incarnation: Int): Wire.Message? = withLane(track.coerceIn(0, 2)) {
        check(v4Mode)
        checkActive()
        require(track in 1..2)
        if (incarnation <= 0 || v4Incarnation.get(track) != incarnation ||
            pendingWrites.get(track) != null) return@withLane null
        take(track)
    }

    internal fun pollV4(track: Int, incarnation: Int, waitMs: Long): Wire.Message? {
        require(track in 1..2 && incarnation > 0 && waitMs >= 0)
        check(v4Mode)
        val signal = v4Signals.get(track) ?: return null
        if (signal.incarnation != incarnation) return null
        val start = System.nanoTime()
        val timeout = if (waitMs == 0L) null else TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (v4Signals.get(track) === signal && v4Incarnation.get(track) == incarnation) {
            takeV4(track, incarnation)?.let { return it }
            val remaining = timeout?.let { it - (System.nanoTime() - start) }
            if (remaining != null && remaining <= 0 || !signal.await(remaining)) return null
        }
        return null
    }

    internal fun beginWriteV4(track: Int, incarnation: Int, message: Wire.Message): Boolean =
        withLane(track.coerceIn(0, 2)) {
            check(v4Mode)
            checkActive()
            require(track in 1..2 && message.track == track)
            if (ending.get() || incarnation <= 0 || v4Incarnation.get(track) != incarnation ||
                pendingWrites.get(track)?.message !== message) return@withLane false
            beginWriteInternal(message)
            v4StartedWrites.set(track, message)
            true
        }

    internal fun endWriteV4(track: Int, incarnation: Int, message: Wire.Message): Boolean =
        withLane(track.coerceIn(0, 2)) {
            check(v4Mode)
            require(track in 1..2 && message.track == track)
            if (v4StartedWrites.compareAndSet(track, message, null)) wake(0)
            if (incarnation <= 0 || v4Incarnation.get(track) != incarnation ||
                pendingWrites.get(track)?.message !== message) return@withLane false
            endWriteInternal(message)
            true
        }

    private fun clearV4Lane(track: Int) {
        if (track == 2 && pendingWrites.get(track)?.message?.type == Wire.AUDIO_PACKET)
            initialAudioPrefixRetired = true
        announced[track] = 0
        ready.set(track, 0)
        forwarded.set(track, 0)
        readinessDeadline.set(track, 0)
        pendingWrites.set(track, null)
        writing[track] = false
        writeIdentity[track] = null
        writerBytes[track] = 0
    }

    private fun clearV4Queue(track: Int, preserveAudio: Boolean) {
        val queue = if (track == 1) video else audio
        val entries = queue.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val message = entry.message
            if (preserveAudio && message.type == Wire.AUDIO_PACKET) continue
            if (message.type == Wire.STREAM_CONFIG) {
                controlCount[track]--
                controlBytes[track] -= message.payload.size
            } else {
                removeMedia(entry)
            }
            entries.remove()
        }
    }

    private inline fun <T> withLane(lane: Int, action: () -> T): T {
        val lock = laneLocks[lane]
        lock.lock()
        try {
            return action()
        } finally {
            val notify = lock.holdCount == 1 && pendingWake[lane].getAndSet(false)
            lock.unlock()
            if (notify) wake(lane)
            if (!lock.isHeldByCurrentThread && ending.get()) {
                if (lane != 0) retireLane(lane)
                publishTerminal()
            }
        }
    }

    private fun signal(lane: Int) {
        conditions[lane].signalAll()
        pendingWake[lane].set(true)
        afterLaneSignalForTest?.invoke(lane)
    }

    private fun wake(lane: Int) {
        if (signalled[lane].compareAndSet(false, true)) signals[lane].release()
        if (anySignalled.compareAndSet(false, true)) anySignal.release()
        if (lane in 1..2) v4Signals.get(lane)?.wake()
        if (lane == 1) synchronized(videoDrainWaiters) { videoDrainWaiters.forEach { it.wake() } }
    }

    private fun awaitSignal(lane: Int?, waitNanos: Long?): Boolean {
        fun acquire(semaphore: Semaphore): Boolean {
            if (waitNanos == null) {
                semaphore.acquire()
                return true
            }
            return semaphore.tryAcquire(waitNanos, TimeUnit.NANOSECONDS)
        }
        val acquired = if (lane == null) acquire(anySignal) else acquire(signals[lane])
        if (acquired) {
            if (lane == null) anySignalled.set(false) else signalled[lane].set(false)
        }
        return acquired
    }

    private fun diagnosticQueue(stage: DiagnosticStage, cutoff: Long = -1,
                                reason: DiagnosticReason = DiagnosticReason.NONE, timing: AudioPacketTiming? = null) {
        val diagnostics = RemoteDiagnostics.recorder
        val session = diagnosticSession
        val queueSelected = diagnostics.enabled("sender", session, DiagnosticKind.AUDIO_QUEUE)
        val windowSelected = cutoff >= 0 && diagnostics.enabled("sender", session, DiagnosticKind.RECOVERY)
        if (!queueSelected && !windowSelected) return
        val aggregate = media[2]
        val first = aggregate.entries.peekFirst()?.message
        val last = aggregate.entries.peekLast()?.message
        if (queueSelected) diagnostics.observe("sender", session, DiagnosticKind.AUDIO_QUEUE, stage, 2, generation.get(2),
            pts = first?.pts ?: -1, endPts = last?.let { timing?.endPts(it.pts, it.payload) ?: it.pts } ?: -1,
            count = audio.size.toLong(), bytes = (aggregate.bytes + controlBytes[2]).toLong(), cutoff = cutoff, reason = reason,
            metadata = DiagnosticQueue(audio.size, 1024, aggregate.bytes, mediaByteLimit(2),
                audio.peek()?.let { (clock() - it.admitted).coerceAtLeast(0) }, aggregate.span(), 500_000))
        if (windowSelected) diagnostics.observe("sender", session, DiagnosticKind.RECOVERY, stage, 2, generation.get(2),
            pts = first?.pts ?: -1, endPts = last?.let { timing?.endPts(it.pts, it.payload) ?: it.pts } ?: -1,
            cutoff = cutoff, reason = reason,
            metadata = timing?.let { DiagnosticWindow(DiagnosticCodec.from(it.codec),
                it.prerollUs, it.windowStart(cutoff)) })
    }

    fun offer(message: Wire.Message) {
        check(!v4Mode || message.type != Wire.STREAM_CONFIG)
        offerInternal(message, admissionNanos)
    }

    internal fun tryOfferMedia(message: Wire.Message): SenderQueueFailure? {
        require(message.type in setOf(Wire.VIDEO_FRAME, Wire.AUDIO_PACKET))
        return try { offerInternal(message, 0); null }
        catch (pressure: SenderCongestionException) { pressure.snapshot }
    }

    internal fun discardMediaForRecovery(track: Int) = withLane(track.coerceIn(0, 2)) {
        require(track in 1..2 && (track != 2 || withAudio))
        checkActive()
        if (track == 2) diagnosticQueue(DiagnosticStage.RESET)
        if (track == 2) {
            recoveryAudioHeld = true
            evictedRecoveryCutoffUs = null
            initialAudioPrefixRetired = false
        }
        for (queue in listOf(if (track == 1) video else audio)) {
            val entries = queue.iterator()
            while (entries.hasNext()) {
                val entry = entries.next()
                if (entry.message.type in setOf(Wire.VIDEO_FRAME, Wire.AUDIO_PACKET)) {
                    if (track == 1) diagnosticVideo(entry.message, DiagnosticVideoStage.QUEUE_DROPPED, DiagnosticReason.STALE)
                    removeMedia(entry)
                    entries.remove()
                }
            }
        }
        updateIncidentQueue(track)
        signal(track)
    }

    internal fun holdRecoveryAudio(message: Wire.Message, timing: AudioPacketTiming,
                                   recoveryCutoffUs: Long? = null,
                                   preserveFirst: Boolean = false): SenderQueueFailure? = withLane(2) {
        checkActive()
        require(message.type == Wire.AUDIO_PACKET && message.track == 2)
        timing.endPts(message.pts, message.payload)
        if (preserveFirst) return@withLane tryOfferMedia(message)
        var pressure = tryOfferMedia(message)
        while (pressure != null) {
            val oldest = audio.firstOrNull { it.message.type == Wire.AUDIO_PACKET } ?: break
            if (timing.codec == "opus" && recoveryCutoffUs != null &&
                oldest.message.pts <= recoveryCutoffUs &&
                timing.endPts(oldest.message.pts, oldest.message.payload) > timing.windowStart(recoveryCutoffUs))
                evictedRecoveryCutoffUs = recoveryCutoffUs
            audio.remove(oldest)
            removeMedia(oldest)
            diagnosticQueue(DiagnosticStage.EVICTED, recoveryCutoffUs ?: -1, DiagnosticReason.CAPACITY, timing)
            if (oldest.message.generation == 1) initialAudioPrefixRetired = true
            updateIncidentQueue(2)
            pressure = tryOfferMedia(message)
        }
        pressure
    }

    internal fun firstQueuedAudioPts(): Long? = withLane(2) {
        checkActive()
        audio.firstOrNull { it.message.type == Wire.AUDIO_PACKET }?.message?.pts
    }

    internal fun selectRecoveryAudio(startPtsUs: Long, timing: AudioPacketTiming): Wire.Message? = withLane(2) {
        checkActive()
        check(v4Mode && recoveryAudioHeld)
        while (true) {
            val first = audio.firstOrNull { it.message.type == Wire.AUDIO_PACKET } ?: break
            if (timing.recoverySelectionEndPts(first.message.pts, first.message.payload) > startPtsUs) break
            audio.remove(first)
            removeMedia(first)
        }
        updateIncidentQueue(2)
        audio.firstOrNull { it.message.type == Wire.AUDIO_PACKET }?.message
    }

    internal fun releaseCommittedAudio(first: Wire.Message): Boolean = withLane(2) {
        checkActive()
        if (!v4Mode || !recoveryAudioHeld ||
            audio.firstOrNull { it.message.type == Wire.AUDIO_PACKET }?.message !== first) return@withLane false
        recoveryAudioHeld = false
        signal(2)
        true
    }

    internal fun initialAudioPrefixRetired(): Boolean = withLane(2) {
        checkActive()
        initialAudioPrefixRetired
    }

    internal fun releaseRecoveryAudio(cutoff: Long, timing: AudioPacketTiming,
                                     freshRawWindow: Boolean = false,
                                     requireRawPacketAtCutoff: Boolean = false): RecoveryAudioCoverage = withLane(2) {
        checkActive()
        if (evictedRecoveryCutoffUs == cutoff) {
            diagnosticQueue(DiagnosticStage.REJECTED, cutoff, DiagnosticReason.PREROLL_MISSING, timing)
            return@withLane RecoveryAudioCoverage.LOST
        }
        // PCM has no decode dependency; the receiver owns precise clock/sample trimming.
        if (timing.prerollUs == 0L && freshRawWindow) {
            val newest = audio.lastOrNull { it.message.type == Wire.AUDIO_PACKET }
            val entries = audio.iterator()
            while (entries.hasNext()) {
                val entry = entries.next()
                if (entry !== newest && entry.message.type == Wire.AUDIO_PACKET) {
                    removeMedia(entry)
                    entries.remove()
                }
            }
        }
        val start = timing.windowStart(cutoff)
        while (true) {
            val oldest = audio.firstOrNull { it.message.type == Wire.AUDIO_PACKET } ?: break
            // A v4 receiver may prove the first PCM sample, so an overlapping old packet is insufficient.
            if (timing.endPts(oldest.message.pts, oldest.message.payload) > start &&
                !(requireRawPacketAtCutoff && timing.prerollUs == 0L && oldest.message.pts < cutoff)) break
            audio.remove(oldest)
            if (oldest.message.generation == 1) initialAudioPrefixRetired = true
            removeMedia(oldest)
        }
        updateIncidentQueue(2)
        val packets = audio.filter { it.message.type == Wire.AUDIO_PACKET }
        if (packets.isEmpty()) {
            diagnosticQueue(DiagnosticStage.HOLD, cutoff, DiagnosticReason.SOURCE_PENDING, timing)
            return@withLane RecoveryAudioCoverage.WAITING
        }
        val missingCoverage = if (timing.codec == "opus") RecoveryAudioCoverage.WAITING else RecoveryAudioCoverage.LOST
        if (timing.prerollUs > 0 && packets.first().message.pts > start)
            {
                diagnosticQueue(DiagnosticStage.REJECTED, cutoff, DiagnosticReason.SOURCE_WINDOW_LOST, timing)
                return@withLane missingCoverage
            }
        if (timing.prerollUs > 0) {
            var covered = start
            val sampleUs = (1_000_000L + timing.rate - 1) / timing.rate
            for (entry in packets) {
                if (entry.message.pts > covered && entry.message.pts - covered > sampleUs) {
                    diagnosticQueue(DiagnosticStage.REJECTED, cutoff, DiagnosticReason.WINDOW_GAP, timing)
                    return@withLane missingCoverage
                }
                covered = maxOf(covered, timing.endPts(entry.message.pts, entry.message.payload))
                if (covered > cutoff) break
            }
        }
        if (packets.none { timing.endPts(it.message.pts, it.message.payload) > cutoff })
            return@withLane RecoveryAudioCoverage.WAITING
        recoveryAudioHeld = false
        diagnosticQueue(DiagnosticStage.READY, cutoff, timing = timing)
        signal(2)
        RecoveryAudioCoverage.READY
    }

    private fun offerInternal(message: Wire.Message, waitNanos: Long) = withLane(laneFor(message)) {
        val lane = laneFor(message)
        val begin = System.nanoTime()
        val track = message.track
        val opusConfig = message.type == Wire.STREAM_CONFIG && track == 2 &&
            message.json().opt("codec") == "opus"
        while (true) {
            if (ending.get()) throw SessionCancelledException()
            if (message.type in setOf(Wire.STREAM_CONFIG, Wire.VIDEO_FRAME, Wire.AUDIO_PACKET) &&
                (track !in 1..2 || track == 1 && !withVideo || track == 2 && !withAudio))
                throw protocol(message, CaptureProtocolReason.INVALID_TRACK)
            if (message.type == Wire.STREAM_CONFIG && message.generation != generation.get(track) + 1)
                throw protocol(message, CaptureProtocolReason.CONFIG_SEQUENCE)
            if (message.type in setOf(Wire.VIDEO_FRAME, Wire.AUDIO_PACKET)) {
                if (message.generation != generation.get(track)) throw protocol(message, CaptureProtocolReason.MEDIA_GENERATION)
                val opus = message.type == Wire.AUDIO_PACKET && track == 2 && opusSourcePts[track]
                if (message.pts < 0 || !opus && message.pts < lastPts[track])
                    throw protocol(message, CaptureProtocolReason.PTS_DECREASE)
            }
            val limit = violation(message) ?: break
            val remaining = waitNanos - (System.nanoTime() - begin)
            if (remaining <= 0 || message.type in setOf(Wire.VIDEO_FRAME, Wire.AUDIO_PACKET) &&
                message.payload.size > mediaByteLimit(track) ||
                message.type !in setOf(Wire.VIDEO_FRAME, Wire.AUDIO_PACKET) && message.payload.size > 256 * 1024)
                {
                    if (track == 2) diagnosticQueue(DiagnosticStage.PRESSURE, reason = DiagnosticReason.CAPACITY)
                    if (track == 1) diagnosticVideo(message, DiagnosticVideoStage.REJECTED, DiagnosticReason.CAPACITY)
                    val pressure = snapshot(message, limit, (System.nanoTime() - begin) / 1_000_000)
                    TelemetryRegistry.event("sender", diagnosticSession,
                        DiagnosticKind.RECOVERY.ordinal + 1, DiagnosticStage.PRESSURE.ordinal,
                        message.track, message.generation, pressure.attemptedSpanUs,
                        listOf(limit.ordinal.toLong(), message.pts, pressure.count.toLong(),
                            pressure.countCap.toLong(), pressure.bytes.toLong(), pressure.byteCap.toLong(),
                            pressure.incomingBytes.toLong(), pressure.trackCount.toLong(), pressure.trackBytes.toLong(),
                            pressure.queuedSpanUs, pressure.sourceStepUs, pressure.ageMs, pressure.waitMs,
                            if (pressure.ready) 1L else 0L, (pressure.writerQueue?.ordinal ?: -1).toLong(),
                            pressure.writerBytes.toLong(), pressure.writerMs, pressure.writerAdmittedAgeMs,
                            pressure.lastWriteMs), pressure = true)
                    throw SenderCongestionException(pressure)
                }
            conditions[lane].awaitNanos(remaining)
        }
        val entry = Entry(message, clock())
        if (ending.get()) throw SessionCancelledException()
        if (message.type == Wire.STREAM_CONFIG) {
            TelemetryRegistry.evidence("sender", diagnosticSession, track, message.generation,
                IncidentEvidence.Stage.CONFIG_ENQUEUED)
            generation.set(track, message.generation); lastPts[track] = -1
            forwarded.set(track, 0)
            opusSourcePts[track] = opusConfig
            val queue = if (track == 1) video else audio
            queue.add(entry); controlCount[track]++; controlBytes[track] += message.payload.size
            updateIncidentQueue(track, entry.admitted)
        } else if (message.type != Wire.VIDEO_FRAME && message.type != Wire.AUDIO_PACKET) {
            controls.add(entry); controlCount[0]++; controlBytes[0] += message.payload.size
        } else {
            lastPts[track] = message.pts
            val queue = if (track == 1) video else audio
            queue.add(entry); addMedia(entry)
            updateIncidentQueue(track, entry.admitted)
            if (track == 2) diagnosticQueue(DiagnosticStage.ADMITTED)
            if (track == 1) diagnosticVideo(message, DiagnosticVideoStage.QUEUED)
        }
        signal(laneFor(message))
        if (ending.get()) throw SessionCancelledException()
    }

    private fun updateIncidentQueue(track: Int, at: Long = Long.MIN_VALUE) {
        sampleLiveQueue(track)
        if (!TelemetryRegistry.has("sender", diagnosticSession)) return
        val now = if (at == Long.MIN_VALUE) clock() else at
        val queue = if (track == 1) video else audio
        val lane = if (track == 1) SenderQueue.VIDEO.ordinal else SenderQueue.AUDIO.ordinal
        val aggregate = media[track]
        val first = aggregate.entries.peekFirst()
        val bytes = aggregate.bytes
        val span = aggregate.span()
        val isReady = generation.get(track) > 0 && ready.get(track) == generation.get(track)
        val state = queueStates[track - 1]
        TelemetryRegistry.senderQueueState(diagnosticSession, state, generation.get(track), queue.size, bytes, span,
            if (first != null) first.admitted else -1,
            if (first != null) ((now - first.admitted) / 1_000_000).coerceAtLeast(0) else -1,
            isReady, writing[lane], writerBytes[lane], writeBegin[lane],
            if (writing[lane]) ((now - writeBegin[lane]) / 1_000_000).coerceAtLeast(0) else -1,
            lastWriteMs[lane], mediaByteLimit(track))
    }
    private fun protocol(message: Wire.Message, reason: CaptureProtocolReason): SenderProtocolException {
        val track = message.track
        val valid = track in 1..2
        val stage = when (message.type) {
            Wire.STREAM_CONFIG -> CaptureProtocolStage.MUX_CONFIG
            Wire.STREAM_READY -> CaptureProtocolStage.MUX_READY
            else -> CaptureProtocolStage.MUX_MEDIA
        }

        val current = if (valid) generation.get(track) else 0
        val delta = if (valid && message.type in setOf(Wire.VIDEO_FRAME, Wire.AUDIO_PACKET) && lastPts[track] >= 0)
            message.pts - lastPts[track] else 0
        val sourceTrack = when (track) { 1 -> CaptureTrack.VIDEO; 2 -> CaptureTrack.AUDIO; else -> CaptureTrack.UNKNOWN }
        return SenderProtocolException(CaptureProtocolFailure(reason, stage, sourceTrack, message.generation,
            if (message.type == Wire.STREAM_CONFIG) current + 1 else if (message.type == Wire.STREAM_READY && valid) announced[track] else current,
            current, if (valid) announced[track] else 0, if (valid) ready.get(track) else 0, delta))
    }
    private fun diagnosticVideo(message: Wire.Message, stage: DiagnosticVideoStage,
                                reason: DiagnosticReason = DiagnosticReason.NONE) {
        RemoteDiagnostics.recorder.video("sender", diagnosticSession, message.generation, stage,
            message.pts, message.payload.size.toLong(), keyFrame = message.flags and 1 != 0, reason = reason)
    }

    private fun violation(message: Wire.Message): SenderLimit? {
        val media = message.type in setOf(Wire.VIDEO_FRAME, Wire.AUDIO_PACKET)
        val queue = if (message.track == 1) video else audio
        if (!media) {
            val lane = if (message.type == Wire.STREAM_CONFIG) message.track else 0
            if (controlCount[lane] >= 64) return SenderLimit.CONTROL_COUNT
            if (controlBytes[lane].toLong() + message.payload.size > 256 * 1024) return SenderLimit.CONTROL_BYTES
        }
        if (media || message.type == Wire.STREAM_CONFIG) {
            if (queue.size >= 1024) return SenderLimit.TRACK_COUNT
        }
        if (media) {
            if (this.media[message.track].bytes.toLong() + message.payload.size > mediaByteLimit(message.track)) return SenderLimit.MEDIA_BYTES
            if (this.media[message.track].spanWith(message.pts) > 500_000) return SenderLimit.PTS_SPAN
        }
        return null
    }
    private fun snapshot(message: Wire.Message, limit: SenderLimit, waited: Long): SenderQueueFailure {
        val control = limit in setOf(SenderLimit.CONTROL_COUNT, SenderLimit.CONTROL_BYTES)
        val media = message.type in setOf(Wire.VIDEO_FRAME, Wire.AUDIO_PACKET)
        val queue = when (message.track) { 1 -> video; 2 -> audio; else -> controls }
        val lane = kind(message).ordinal
        val controlLane = if (message.type == Wire.STREAM_CONFIG) message.track else 0
        val aggregate = this.media[message.track.coerceIn(0, 2)]
        return SenderQueueFailure(kind(message), limit, if (control) controlCount[controlLane] else queue.size,
            if (control) 64 else 1024, if (control) controlBytes[controlLane] else aggregate.bytes,
            if (control) 256 * 1024 else mediaByteLimit(message.track), message.payload.size, queue.size,
            aggregate.bytes, aggregate.span(),
            if (media) aggregate.spanWith(message.pts) else 0,
            if (media && message.track in 1..2 && lastPts[message.track] >= 0) message.pts - lastPts[message.track] else 0,
            queue.peek()?.let { ((clock() - it.admitted) / 1_000_000).coerceAtLeast(0) } ?: 0,
            waited, started && (message.track == 0 || ready.get(message.track) == message.generation),
            if (writing[lane]) kind(message) else null, writerBytes[lane],
            if (writing[lane]) ((clock() - writeBegin[lane]) / 1_000_000).coerceAtLeast(0) else 0,
            if (writing[lane]) ((clock() - writeAdmitted[lane]) / 1_000_000).coerceAtLeast(0) else 0,
            lastWriteMs[lane])
    }
    private fun kind(message: Wire.Message) = when (laneFor(message)) {
        1 -> SenderQueue.VIDEO; 2 -> SenderQueue.AUDIO; else -> SenderQueue.CONTROL
    }
    private fun laneFor(message: Wire.Message): Int =
        if (message.type in setOf(Wire.STREAM_CONFIG, Wire.VIDEO_FRAME, Wire.AUDIO_PACKET) &&
            message.track in 1..2) message.track else 0
    private fun mediaByteLimit(track: Int) = if (track == 2) 512 * 1024 else 8 * 1024 * 1024
    internal fun writingAudio(): Wire.Message? = withLane(2) {
        if (ending.get()) return@withLane null
        if (writing[2]) pendingWrites.get(2)?.message?.takeIf { it.type == Wire.AUDIO_PACKET } else null
    }
    internal fun isCurrentWrite(message: Wire.Message): Boolean = withLane(kind(message).ordinal) {
        val lane = kind(message).ordinal
        !ending.get() && writing[lane] && writeIdentity[lane] === message &&
            pendingWrites.get(lane)?.message === message
    }
    fun beginWrite(message: Wire.Message) {
        check(!v4Mode || laneFor(message) == 0)
        beginWriteInternal(message)
    }
    private fun beginWriteInternal(message: Wire.Message) = withLane(kind(message).ordinal) {
        val lane = kind(message).ordinal
        val pending = pendingWrites.get(lane)
        if (pending != null && pending.message !== message) return@withLane
        writing[lane] = true
        writeIdentity[lane] = message
        writerBytes[lane] = message.payload.size
        writeBegin[lane] = clock()
        writeAdmitted[lane] = pendingWrites.get(lane)?.takeIf { it.message === message }?.admitted ?: writeBegin[lane]
        if (lane in 1..2) updateIncidentQueue(lane, writeBegin[lane])
    }
    fun endWrite(message: Wire.Message? = null) {
        check(!v4Mode || message != null && laneFor(message) == 0)
        endWriteInternal(message)
    }
    private fun endWriteInternal(message: Wire.Message? = null) {
        val lanes = if (message == null) 0..2 else kind(message).ordinal..kind(message).ordinal
        for (lane in lanes) withLane(lane) {
            val pending = pendingWrites.get(lane)
            if (message != null && (pending != null && pending.message !== message ||
                    writing[lane] && writeIdentity[lane] !== message)) return@withLane
            val wasWriting = writing[lane]
            val at = if (wasWriting) clock() else 0
            if (wasWriting) lastWriteMs[lane] = ((at - writeBegin[lane]) / 1_000_000).coerceAtLeast(0)
            writing[lane] = false
            writeIdentity[lane] = null
            writerBytes[lane] = 0
            pendingWrites.set(lane, null)
            if (wasWriting && lane in 1..2) updateIncidentQueue(lane, at)
            signal(lane)
        }
        wake(0)
    }

    fun awaitVideoDrain() {
        val deadline = System.nanoTime() + 10_000_000_000L
        val waiter = LaneSignal()
        synchronized(videoDrainWaiters) { videoDrainWaiters.add(waiter) }
        try {
            while (true) {
                val drained = withLane(1) {
                    if (ending.get()) throw SessionCancelledException()
                    val complete = video.isEmpty() && ready.get(1) == generation.get(1) &&
                        pendingWrites.get(1) == null
                    if (!complete) beforeVideoDrainWaitForTest?.invoke()
                    complete
                }
                if (drained) return
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0)
                    throw IOException("CONGESTION: previous video generation did not drain within 10000 ms before encoder restart")
                waiter.await(remaining)
            }
        } finally { synchronized(videoDrainWaiters) { videoDrainWaiters.remove(waiter) } }
    }

    fun ready(track: Int, gen: Int) {
        check(!v4Mode)
        readyInternal(track, gen)
    }
    private fun readyInternal(track: Int, gen: Int) = withLane(track.coerceIn(0, 2)) {
        if (ending.get()) throw SessionCancelledException()
        if (track !in 1..2 || track == 1 && !withVideo || track == 2 && !withAudio ||
            gen != announced[track] || ready.get(track) == gen)
            throw protocol(Wire.Message(Wire.STREAM_READY, 0, 0, track, gen, -1, byteArrayOf()), CaptureProtocolReason.READY_MISMATCH)
        ready.set(track, gen)
        readinessDeadline.set(track, 0)
        val mask = initialReadyMask.updateAndGet { it or (1 shl track) }
        if ((!withVideo || mask and 2 != 0) && (!withAudio || mask and 4 != 0)) started = true
        updateIncidentQueue(track)
        signal(track)
        if (started) wake(3 - track)
    }
    fun poll(waitMs: Long): Wire.Message? {
        check(!v4Mode)
        require(waitMs >= 0)
        return pollUntil(null, waitMs, ::takeAny)
    }
    /** One consumer per TCP lane, so a blocked media write never delays heartbeat/control. */
    fun pollLane(lane: Int, waitMs: Long): Wire.Message? {
        check(!v4Mode || lane == 0)
        require(lane in 0..2)
        require(waitMs >= 0)
        return pollUntil(lane, waitMs) { take(lane) }
    }
    private inline fun pollUntil(lane: Int?, waitMs: Long, take: () -> Wire.Message?): Wire.Message? {
        val start = System.nanoTime()
        val timeout = if (waitMs == 0L) null else TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (true) {
            take()?.let { return it }
            val remaining = timeout?.let { it - (System.nanoTime() - start) }
            if (remaining != null && remaining <= 0 || !awaitSignal(lane, remaining)) return null
        }
    }
    fun finish(message: Wire.Message, drainStartedMedia: Boolean = false) {
        require(message.type in setOf(Wire.STOP, Wire.SESSION_END, Wire.ERROR))
        if (!ending.compareAndSet(false, true)) return
        this.drainStartedMedia = drainStartedMedia
        terminal = message
        for (lane in 0..2) wake(lane)
        for (track in 1..2) retireLane(track)
        publishTerminal()
    }

    private fun retireLane(track: Int) {
        if (retired.get(track) != 0 || !laneLocks[track].tryLock()) return
        var dropped: List<Wire.Message> = emptyList()
        try {
            if (retired.get(track) != 0) return
            val queue = if (track == 1) video else audio
            if (track == 1 && RemoteDiagnostics.recorder.enabled("sender", diagnosticSession, DiagnosticKind.VIDEO_PROGRESS))
                dropped = queue.mapNotNull { it.message.takeIf { message -> message.type == Wire.VIDEO_FRAME } }
            mediaBytes.addAndGet(-media[track].bytes)
            media[track].clear()
            queue.clear()
            controlBytes[track] = 0; controlCount[track] = 0
            if (track == 1 || withAudio) updateIncidentQueue(track)
            retired.set(track, 1)
            retiringTracks.decrementAndGet()
            signal(track)
        } finally {
            val notify = pendingWake[track].getAndSet(false)
            laneLocks[track].unlock()
            if (notify) wake(track)
        }
        dropped.forEach { diagnosticVideo(it, DiagnosticVideoStage.QUEUE_DROPPED, DiagnosticReason.STOPPED) }
    }

    private fun publishTerminal() {
        val message = terminal ?: return
        if (terminalPublished || drainStartedMedia && retiringTracks.get() != 0 || !laneLocks[0].tryLock()) return
        try {
            if (terminalPublished) return
            controls.clear()
            controlBytes[0] = message.payload.size; controlCount[0] = 1
            controls.add(Entry(message, clock()))
            terminalPublished = true
            signal(0)
        } finally {
            val notify = pendingWake[0].getAndSet(false)
            laneLocks[0].unlock()
            if (notify) wake(0)
        }
    }
    private fun takeAny(): Wire.Message? {
        tryTake(0)?.let { return it }
        val first = turn.getAndUpdate { if (it == 1) 2 else 1 }
        return tryTake(first) ?: tryTake(3 - first)
    }
    private fun tryTake(lane: Int): Wire.Message? {
        val lock = laneLocks[lane]
        if (!lock.tryLock()) return null
        try {
            return take(lane)
        } finally {
            val notify = pendingWake[lane].getAndSet(false)
            lock.unlock()
            if (notify) wake(lane)
            if (ending.get()) {
                if (lane != 0) retireLane(lane)
                publishTerminal()
            }
        }
    }
    private fun take(lane: Int): Wire.Message? = withLane(lane) {
        if (lane == 0) {
            if (ending.get() && !terminalPublished) return@withLane null
            if (drainStartedMedia && (pendingWrites.get(1) != null || pendingWrites.get(2) != null)) return@withLane null
            if (drainStartedMedia && (v4StartedWrites.get(1) != null || v4StartedWrites.get(2) != null)) return@withLane null
            val entry = controls.poll() ?: return@withLane null
            controlBytes[0] -= entry.message.payload.size; controlCount[0]--
            pendingWrites.set(0, entry); signal(0)
            return@withLane entry.message
        }
        sampleLiveQueue(lane)
        if (ending.get()) return@withLane null
        val queue = if (lane == 1) video else audio
        val entry = queue.peek() ?: return@withLane null
        val message = entry.message
        if (message.type == Wire.STREAM_CONFIG) {
            if (announced[lane] != ready.get(lane)) return@withLane null
            queue.remove(); announced[lane] = message.generation
            readinessDeadline.set(lane, clock() + 10_000_000_000L)
            controlCount[lane]--; controlBytes[lane] -= message.payload.size
        } else {
            if (!(started || trackLocalStartup) || ready.get(lane) != message.generation ||
                lane == 2 && recoveryAudioHeld) return@withLane null
            queue.remove(); removeMedia(entry)
            if (lane == 1) diagnosticVideo(message, DiagnosticVideoStage.QUEUE_REMOVED)
        }
        updateIncidentQueue(lane)
        pendingWrites.set(lane, entry); signal(lane)
        if (ending.get()) {
            pendingWrites.set(lane, null)
            signal(lane)
            return@withLane null
        }
        message
    }
    fun queuedBytes(): Int = mediaBytes.get()
    internal fun queuedSpanUs(track: Int): Long = withLane(track) {
        media[track].span()
    }
    fun allReady(): Boolean = !ending.get() && (!withVideo || trackReady(1)) && (!withAudio || trackReady(2))
    internal fun markForwarded(message: Wire.Message) {
        check(!v4Mode || laneFor(message) == 0)
        markForwardedInternal(message)
    }
    internal fun markForwardedV4(track: Int, incarnation: Int, message: Wire.Message): Boolean =
        withLane(track.coerceIn(0, 2)) {
            check(v4Mode)
            require(track in 1..2 && message.track == track)
            if (ending.get() || incarnation <= 0 || v4Incarnation.get(track) != incarnation ||
                pendingWrites.get(track)?.message !== message) return@withLane false
            markForwardedInternal(message)
            true
        }
    private fun markForwardedInternal(message: Wire.Message) = withLane(message.track.coerceIn(0, 2)) {
        if (message.type in setOf(Wire.VIDEO_FRAME, Wire.AUDIO_PACKET) &&
            !ending.get() &&
            pendingWrites.get(message.track.coerceIn(0, 2))?.message === message &&
            message.track in 1..2 && message.generation == generation.get(message.track) &&
            (message.track != 1 || withVideo) && (message.track != 2 || withAudio))
            forwarded.set(message.track, 1)
    }
    fun allForwarding(): Boolean = !ending.get() && (!withVideo || forwarded.get(1) != 0) && (!withAudio || forwarded.get(2) != 0)
    internal fun trackReady(track: Int): Boolean {
        require(track in 1..2)
        val current = generation.get(track)
        return !ending.get() && current > 0 && ready.get(track) == current
    }
    fun expiredTrack(): Int? = (1..2).firstOrNull {
        val deadline = readinessDeadline.get(it)
        deadline != 0L && clock() >= deadline
    }
}
