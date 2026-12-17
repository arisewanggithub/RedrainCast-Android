package dev.screencopy.sender

import org.json.JSONObject
import org.screencopy.receiver.protocol.AudioPacketTiming
import org.screencopy.receiver.protocol.RandomAccessPoint
import org.screencopy.receiver.protocol.StreamRecoveryProtocol
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import dev.redrain.cast.diagnostics.*

internal class RecoveryDeadlineException(
    val track: Int,
    val generation: Int,
    val phase: String,
    val trigger: String,
    val elapsedNs: Long,
    val cutoffUs: Long,
    val sourcePtsUs: Long,
    val sentKeyPtsUs: Long?,
    val keyProved: Boolean,
    val pendingAudioCompletionUs: Long?,
    val writtenAudioIntervals: Int
) : IOException("TIMEOUT: track $track recovery produced no usable fresh media within ten seconds")

/** Process-wide bounded MPSC queue; producers make one admission attempt and never wait. */
internal class RecoveryDiagnosticDispatcher(private val capacity: Int) {
    private data class Item(val line: String, val callback: (String) -> Unit)
    private val slots = AtomicReferenceArray<Item?>(capacity)
    private val sequence = AtomicLongArray(capacity)
    private val head = AtomicLong()
    private val dropped = AtomicLong()
    private val failed = AtomicLong()
    @Volatile private var stopping = false
    private val worker: Thread

    init {
        require(capacity >= 2)
        repeat(capacity) { sequence.set(it, it.toLong()) }
        worker = Thread(::consume, "sender-recovery-diagnostics").apply {
            isDaemon = true
            start()
        }
    }

    fun publish(line: String, callback: (String) -> Unit): Boolean {
        val item = Item(line, callback)
        val position = head.get()
        val slot = (position % capacity).toInt()
        if (sequence.get(slot) != position || !head.compareAndSet(position, position + 1)) {
            dropped.incrementAndGet()
            return false
        }
        slots.set(slot, item)
        sequence.set(slot, position + 1)
        LockSupport.unpark(worker)
        return true
    }

    fun dropped(): Long = dropped.get()
    fun failed(): Long = failed.get()

    internal fun shutdownForTest() {
        stopping = true
        LockSupport.unpark(worker)
        worker.join(3000)
        check(!worker.isAlive)
    }

    private fun consume() {
        var position = 0L
        while (true) {
            val slot = (position % capacity).toInt()
            if (sequence.get(slot) != position + 1) {
                if (stopping && position == head.get()) return
                LockSupport.park()
                continue
            }
            val item = checkNotNull(slots.getAndSet(slot, null))
            sequence.set(slot, position + capacity)
            position++
            try {
                item.callback("${item.line} dispatcher_dropped_total=${dropped.get()} dispatcher_failed_total=${failed.get()}")
            } catch (_: Throwable) {
                failed.incrementAndGet()
            }
        }
    }
}

internal object RecoveryDiagnosticReports {
    val dispatcher = RecoveryDiagnosticDispatcher(64)
}

/** Each track owns its recovery generation; the other TCP lane keeps its original timeline. */
internal class StreamRecoverySender(
    private val session: Long,
    private val budget: MediaBudget,
    private val now: () -> Long = System::nanoTime,
    private val diagnostic: ((String) -> Unit)? = null,
    private val withAudio: Boolean = true,
    private val withVideo: Boolean = true,
    private val trackLocalStartup: Boolean = false,
    private val stateChanged: (String) -> Unit = {}
) {
    private enum class State { WAIT_READY, WAIT_SOURCE, WAIT_PROOF, ACTIVE }
    private val trackLocks = Array(3) { ReentrantLock() }
    private val active = AtomicIntegerArray(3)
    private val notifications = ThreadLocal<MutableList<String>>()
    private val diagnosticDispatcher = diagnostic?.let { RecoveryDiagnosticReports.dispatcher }
    private val state = Array(3) { State.WAIT_READY }
    private val sourceGeneration = IntArray(3)
    private val wireGeneration = IntArray(3)
    private val sourcePts = LongArray(3) { -1 }
    private val configs = arrayOfNulls<JSONObject>(3)
    private val unresolvedAt = arrayOfNulls<Long>(3)
    private val lastTrigger = Array(3) { "unknown" }
    private val minimumPts = LongArray(3)
    private val sentKeyPts = arrayOfNulls<Long>(3)
    private val completedPts = arrayOfNulls<Long>(3)
    private var keyProved = false
    private var lastKeyRequest: Long? = null
    private var audioTiming: AudioPacketTiming? = null
    @Volatile private var initialReady = false
    private var initialAudioCutoffPending = false
    // Sent-interval eligibility is separate from admission-ordered decoder preroll coverage.
    private val writtenAudio = ArrayList<Pair<Long, Long>>()
    private var pendingAudioCompletion: Long? = null

    init {
        if (trackLocalStartup) budget.enableTrackLocalStartup()
    }

    /** Explicit v4 core. It is not selected by the legacy session until both peers use v4. */
    internal class StreamRecoverySenderV4(
        private val session: Long,
        private val budget: MediaBudget,
        private val now: () -> Long = System::nanoTime,
        private val withVideo: Boolean = true,
        private val withAudio: Boolean = true,
        private val retireLane: (Int, Int, String) -> Unit,
        private val diagnostic: ((String) -> Unit)? = null
    ) {
        private enum class Phase { DETACHED, WAIT_CONFIG, WAIT_READY, WAIT_SOURCE, WAIT_PROOF, ACTIVE }
        private class Track {
            val lock = ReentrantLock()
            var sourceGeneration = 0
            var sourcePts = -1L
            var config: JSONObject? = null
            var incarnation = 0
            var highestIncarnation = 0
            @Volatile var phase = Phase.DETACHED
            var deadline: Long? = null
            var unresolvedAt: Long? = null
            var unavailable = false
            var deferred = false
            var cutoff = 0L
            var initialReady = false
            var sentKey: Long? = null
            var lastKeyRequest: Long? = null
            var provedKey = false
            var completedPts: Long? = null
            var pendingAudioCompletion: Long? = null
            var timing: AudioPacketTiming? = null
            var readyNonce: String? = null
            var audioCommit: Wire.Message? = null
            var firstAudioPacket: Wire.Message? = null
            var audioWritten = false
            val writtenRawAudio = ArrayList<Pair<Long, Long>>()
        }

        private val tracks = Array(3) { Track() }
        private val retirements = ThreadLocal<MutableList<Triple<Int, Int, String>>>()

        init {
            require(session > 0 && (withVideo || withAudio))
            budget.enableV4()
        }

        private inline fun <T> withRetirements(action: () -> T): T {
            if (retirements.get() != null) return action()
            val pending = ArrayList<Triple<Int, Int, String>>()
            retirements.set(pending)
            try {
                return action()
            } finally {
                retirements.remove()
                pending.forEach { (track, incarnation, reason) -> retireLane(track, incarnation, reason) }
            }
        }

        private fun track(track: Int): Track {
            require(track in 1..2 && (track != 1 || withVideo) && (track != 2 || withAudio))
            return tracks[track]
        }

        fun sourceGeneration(track: Int): Int = track(track).lock.withLock {
            budget.checkActive()
            tracks[track].sourceGeneration
        }

        fun config(track: Int, generation: Int, config: JSONObject) = withRetirements {
            val lane = track(track)
            lane.lock.withLock {
                budget.checkActive()
                if (lane.unavailable) return@withLock
                require(generation > 0 && generation == lane.sourceGeneration + 1)
                if (expireLocked(track, lane) && lane.unavailable) return@withLock
                if (track == 2 && lane.unresolvedAt == null) lane.unresolvedAt = now()
                if (track == 2 && lane.sourceGeneration != 0) {
                    val previous = checkNotNull(lane.config)
                    if (listOf("codec", "sampleRate", "channels").any { previous.opt(it) != config.opt(it) })
                        throw IOException("AUDIO_FAILED: audio format changes require a new capture session")
                }
                val timing = if (track == 2) AudioPacketTiming.fromConfig(config) else null
                if (lane.sourceGeneration != 0 && lane.incarnation != 0)
                    retireLocked(track, lane, lane.incarnation, "source-configuration", true)
                budget.registerV4Source(track, generation, timing?.codec == "opus")
                lane.sourceGeneration = generation
                lane.sourcePts = -1
                lane.config = JSONObject(config.toString())
                lane.timing = timing
                if (track == 2) {
                    lane.initialReady = false
                    lane.cutoff = 0
                    lane.pendingAudioCompletion = null
                    lane.completedPts = null
                    lane.readyNonce = null
                    lane.audioCommit = null
                    lane.firstAudioPacket = null
                    lane.audioWritten = false
                    lane.writtenRawAudio.clear()
                }
                if (lane.incarnation != 0) enqueueConfig(track, lane)
            }
        }

        fun attached(track: Int, incarnation: Int) = withRetirements {
            val lane = track(track)
            lane.lock.withLock {
                budget.checkActive()
                if (lane.unavailable) return@withLock
                if (track == 2 && lane.unresolvedAt == null) lane.unresolvedAt = now()
                if (expireLocked(track, lane) && lane.unavailable) return@withLock
                require(incarnation > lane.highestIncarnation)
                if (lane.incarnation != 0) retireLocked(track, lane, lane.incarnation, "replaced", false)
                lane.incarnation = incarnation
                lane.highestIncarnation = incarnation
                lane.phase = Phase.WAIT_CONFIG
                lane.deadline = now()
                if (lane.config != null) enqueueConfig(track, lane)
            }
        }

        private fun enqueueConfig(track: Int, lane: Track) {
            val config = JSONObject(checkNotNull(lane.config).toString())
            config.put("incarnation", lane.incarnation)
            if (track == 2) {
                lane.deferred = checkNotNull(lane.timing).codec in setOf("aac", "opus")
                config.remove("recoveryPtsUs")
                config.remove("audioRecovery")
                if (lane.deferred)
                    config.put("audioRecovery", org.screencopy.receiver.protocol.AudioRecoveryCommit.MODE)
                else if (lane.initialReady) {
                    lane.cutoff = Math.addExact(now() / 1000, checkNotNull(lane.timing).prerollUs)
                    config.put("recoveryPtsUs", lane.cutoff.toString())
                }
            }
            budget.attachV4(track, lane.incarnation, Wire.config(session, track, lane.sourceGeneration, config))
            lane.phase = Phase.WAIT_READY
            lane.deadline = now()
        }

        fun retired(track: Int, incarnation: Int): Boolean = withRetirements {
            val lane = track(track)
            lane.lock.withLock { retireLocked(track, lane, incarnation, "transport", false) }
        }

        private fun retireLocked(track: Int, lane: Track, incarnation: Int, reason: String, notify: Boolean): Boolean {
            if (!budget.isActive() || incarnation <= 0 || lane.incarnation != incarnation) return false
            senderRecoveryCause(reason)?.let { cause ->
                diagnostic?.let {
                    RecoveryDiagnosticReports.dispatcher.publish(
                        "event=STREAM_RECOVERY_BEGIN track=$track reason=${cause.wireName} " +
                            "generation=${lane.sourceGeneration} incarnation=$incarnation session=$session", it)
                }
            }
            if (track == 2 && lane.unresolvedAt == null) lane.unresolvedAt = now()
            budget.retireV4(track, incarnation)
            lane.incarnation = 0
            lane.phase = Phase.DETACHED
            lane.readyNonce = null
            lane.audioCommit = null
            lane.firstAudioPacket = null
            lane.audioWritten = false
            lane.writtenRawAudio.clear()
            lane.deadline = null
            lane.sentKey = null
            lane.lastKeyRequest = null
            lane.provedKey = false
            lane.completedPts = null
            lane.pendingAudioCompletion = null
            if (notify) checkNotNull(retirements.get()).add(Triple(track, incarnation, reason))
            return true
        }

        private fun senderRecoveryCause(reason: String): StreamRecoveryProtocol.RecoveryCause? =
            when (reason) {
                "sender-pressure" -> StreamRecoveryProtocol.RecoveryCause.SENDER_PRESSURE
                "audio-preroll-capacity", "audio-preroll-retired" ->
                    StreamRecoveryProtocol.RecoveryCause.AUDIO_PREROLL_CAPACITY
                "audio-source-window-lost" -> StreamRecoveryProtocol.RecoveryCause.AUDIO_SOURCE_WINDOW_LOST
                "audio-proof-capacity" -> StreamRecoveryProtocol.RecoveryCause.AUDIO_PROOF_CAPACITY
                "deadline", "TIMEOUT" -> StreamRecoveryProtocol.RecoveryCause.DEADLINE
                "source-configuration" -> StreamRecoveryProtocol.RecoveryCause.SOURCE_CONFIGURATION
                "transport", "replaced" -> StreamRecoveryProtocol.RecoveryCause.TRANSPORT
                else -> null
            }

        /** Returns true only for the matching current lane and source configuration. */
        fun ready(track: Int, incarnation: Int, generation: Int, readyNonce: String? = null): Boolean = withRetirements {
            val lane = track(track)
            lane.lock.withLock {
                budget.checkActive()
                if (!current(lane, incarnation, generation) || lane.phase != Phase.WAIT_READY) return@withLock false
                if (expireLocked(track, lane)) return@withLock false
                if (track == 2 && lane.deferred) {
                    if (readyNonce == null || !readyNonce.matches(Regex("[0-9a-f]{32}")))
                        throw IOException("PROTOCOL: compressed audio READY requires its ordered nonce")
                }
                if (!budget.readyV4(track, incarnation, generation)) return@withLock false
                if (track == 2 && lane.deferred) lane.readyNonce = readyNonce
                lane.phase = Phase.WAIT_SOURCE
                lane.deadline = now()
                if (track == 1) {
                    lane.cutoff = now() / 1000
                } else {
                    if (!lane.deferred && !lane.initialReady) {
                        val timing = checkNotNull(lane.timing)
                        val first = budget.firstQueuedAudioPts()
                        lane.cutoff = maxOf(now() / 1000, first?.let { Math.addExact(it, timing.prerollUs) } ?: 0)
                    }
                    releaseAudio(lane)
                }
                true
            }
        }

        fun audioCommitCurrent(message: Wire.Message): Boolean = track(2).lock.withLock {
            val lane = tracks[2]
            budget.isActive() && lane.phase == Phase.WAIT_SOURCE && lane.audioCommit === message &&
                current(lane, lane.incarnation, message.generation)
        }

        fun audioCommitWritten(message: Wire.Message): Boolean = withRetirements {
            val lane = track(2)
            lane.lock.withLock {
                budget.checkActive()
                if (lane.phase != Phase.WAIT_SOURCE || lane.audioCommit !== message ||
                    !current(lane, lane.incarnation, message.generation)) return@withLock false
                if (!budget.isCurrentWrite(message))
                    throw IOException("PROTOCOL: audio COMMIT release requires its completed current control write")
                if (expireLocked(2, lane)) return@withLock false
                if (!budget.releaseCommittedAudio(checkNotNull(lane.firstAudioPacket)))
                    throw IOException("PROTOCOL: selected audio AU was lost before COMMIT completed")
                lane.phase = Phase.WAIT_PROOF
                lane.firstAudioPacket = null
                lane.initialReady = true
                true
            }
        }

        fun packet(message: Wire.Message) = withRetirements {
            Wire.validate(message.type, message.flags, message.session, message.track, message.generation,
                message.pts, message.payload.size)
            val track = message.track
            val lane = track(track)
            lane.lock.withLock {
                budget.checkActive()
                if (lane.unavailable) return@withLock
                if (message.session != session || message.generation != lane.sourceGeneration ||
                    message.type != (if (track == 1) Wire.VIDEO_FRAME else Wire.AUDIO_PACKET) ||
                    message.pts < 0 || (track == 1 || lane.timing?.codec != "opus") && message.pts < lane.sourcePts)
                    throw IOException("PROTOCOL: invalid capture media during v4 recovery")
                if (expireLocked(track, lane) && lane.unavailable) return@withLock
                if (track == 2 && (lane.timing?.codec == "aac" || lane.timing?.codec == "opus"))
                    requireEncoderStart(lane, message)
                lane.sourcePts = message.pts
                if (track == 2 && lane.phase != Phase.ACTIVE && lane.phase != Phase.WAIT_PROOF) {
                    val pressure = budget.holdRecoveryAudio(message, checkNotNull(lane.timing),
                        lane.cutoff.takeIf { lane.phase == Phase.WAIT_SOURCE },
                        preserveFirst = lane.firstAudioPacket != null)
                    if (pressure != null && lane.incarnation != 0)
                        retireLocked(track, lane, lane.incarnation, "audio-preroll-capacity", true)
                    if (lane.phase == Phase.WAIT_SOURCE) releaseAudio(lane)
                    return@withLock
                }
                if (lane.phase == Phase.DETACHED || lane.phase == Phase.WAIT_CONFIG || lane.phase == Phase.WAIT_READY)
                    return@withLock
                if (track == 1 && lane.phase == Phase.WAIT_SOURCE) {
                    if (message.flags and 1 == 0 || message.pts < lane.cutoff || now() / 1000 - message.pts > 250_000)
                        return@withLock
                    val config = checkNotNull(lane.config)
                    val csd = config.optJSONArray("csd")
                    RandomAccessPoint.verify(config.getString("codec"), message.payload,
                        if (csd == null) emptyList() else (0 until csd.length()).map {
                            Base64.getDecoder().decode(csd.getString(it))
                        })
                }
                if (budget.tryOfferMedia(message) != null) {
                    retireLocked(track, lane, lane.incarnation, "sender-pressure", true)
                    return@withLock
                }
                if (track == 1 && lane.phase == Phase.WAIT_SOURCE) {
                    lane.sentKey = message.pts
                    lane.phase = Phase.WAIT_PROOF
                    lane.deadline = now()
                }
            }
        }

        private fun requireEncoderStart(lane: Track, message: Wire.Message): Boolean =
            message.encoderStart ?: run {
                val detail = "Compressed audio encoder-start identity is unknown"
                unavailableLocked(2, lane, "AUDIO_FAILED", detail)
                throw IOException("AUDIO_FAILED: $detail")
            }

        private fun releaseAudio(lane: Track) {
            if (lane.phase != Phase.WAIT_SOURCE) return
            val timing = checkNotNull(lane.timing)
            if (lane.deferred) {
                if (lane.audioCommit != null) return
                val first = budget.selectRecoveryAudio((now() / 1000 - timing.prerollUs).coerceAtLeast(0), timing)
                    ?: return
                val encoderStart = requireEncoderStart(lane, first)
                lane.cutoff = first.pts
                lane.firstAudioPacket = first
                val json = JSONObject().put("incarnation", lane.incarnation)
                    .put("readyNonce", checkNotNull(lane.readyNonce))
                    .put("recoveryPtsUs", first.pts.toString())
                    .put("bootstrap", if (encoderStart) "initial" else "midstream")
                val commit = Wire.Message(Wire.AUDIO_RECOVERY_COMMIT, 0, session, 2,
                    lane.sourceGeneration, -1, json.toString().toByteArray(Charsets.UTF_8))
                lane.audioCommit = commit
                budget.offer(commit)
                return
            }
            if (!lane.initialReady) budget.firstQueuedAudioPts()?.let { first ->
                val primed = Math.addExact(first, timing.prerollUs)
                if (timing.prerollUs > 0 && primed > lane.cutoff && budget.initialAudioPrefixRetired()) {
                    retireLocked(2, lane, lane.incarnation, "audio-preroll-retired", true)
                    return
                }
                lane.cutoff = maxOf(lane.cutoff, primed)
            }
            when (budget.releaseRecoveryAudio(lane.cutoff, timing, freshRawWindow = lane.initialReady,
                requireRawPacketAtCutoff = true)) {
                RecoveryAudioCoverage.READY -> {
                    lane.phase = Phase.WAIT_PROOF
                    lane.deadline = now()
                    lane.initialReady = true
                }
                RecoveryAudioCoverage.LOST -> retireLocked(2, lane, lane.incarnation, "audio-source-window-lost", true)
                RecoveryAudioCoverage.WAITING -> Unit
            }
        }

        fun request(track: Int, incarnation: Int, generation: Int,
                    cause: StreamRecoveryProtocol.RequestCause = StreamRecoveryProtocol.RequestCause(null)
        ): Boolean = withRetirements {
            val lane = track(track)
            lane.lock.withLock {
                budget.checkActive()
                if (!current(lane, incarnation, generation)) return@withLock false
                if (expireLocked(track, lane)) return@withLock false
                val detail = cause.details.logFields()
                val event = "event=STREAM_RECOVERY_BEGIN track=$track reason=${cause.reason()} " +
                    "generation=$generation incarnation=$incarnation" +
                    if (detail.isEmpty()) "" else " $detail"
                if (diagnostic != null)
                    checkNotNull(RecoveryDiagnosticReports.dispatcher)
                        .publish("$event session=$session", diagnostic)
                retireLocked(track, lane, incarnation, "receiver:${cause.reason()}", true)
            }
        }

        fun keyProved(incarnation: Int, generation: Int, pts: Long): Boolean = withRetirements {
            val lane = track(1)
            lane.lock.withLock {
                budget.checkActive()
                if (!current(lane, incarnation, generation)) return@withLock false
                if (expireLocked(1, lane)) return@withLock false
                if (lane.phase !in setOf(Phase.WAIT_PROOF, Phase.ACTIVE) || pts != lane.sentKey)
                    throw IOException("PROTOCOL: unexpected v4 decoded-key proof")
                lane.provedKey = true
                true
            }
        }

        fun completed(track: Int, incarnation: Int, generation: Int, pts: Long,
                      readyNonce: String? = null): Boolean = withRetirements {
            val lane = track(track)
            lane.lock.withLock {
                budget.checkActive()
                if (!current(lane, incarnation, generation)) return@withLock false
                if (expireLocked(track, lane)) return@withLock false
                if (track == 2 && lane.deferred &&
                    (readyNonce != lane.readyNonce || pts != lane.cutoff))
                    throw IOException("PROTOCOL: audio completion does not match the current COMMIT")
                if ((track != 2 || !lane.deferred) && readyNonce != null)
                    throw IOException("PROTOCOL: unsolicited audio completion nonce")
                completeLocked(track, lane, pts)
            }
        }

        private fun completeLocked(track: Int, lane: Track, pts: Long): Boolean {
            if (lane.phase == Phase.ACTIVE) {
                if (lane.completedPts == pts) return true
                throw IOException("PROTOCOL: conflicting v4 completion proof")
            }
            if (lane.phase != Phase.WAIT_PROOF || pts < 0 ||
                track == 1 && (!lane.provedKey || pts != lane.sentKey) ||
                track == 2 && !lane.deferred && pts < lane.cutoff)
                throw IOException("PROTOCOL: unexpected v4 recovery completion")
            if (track == 2 && (if (lane.deferred) !lane.audioWritten
                    else lane.writtenRawAudio.none { pts >= it.first && pts < it.second })) {
                val writing = budget.writingAudio()
                if (writing == null || writing.generation != lane.sourceGeneration ||
                    !budget.isCurrentWrite(writing) || !lane.deferred &&
                    (pts < writing.pts || pts >= checkNotNull(lane.timing).endPts(writing.pts, writing.payload)))
                    throw IOException("PROTOCOL: audio completion preceded a current audio write")
                if (lane.pendingAudioCompletion?.let { it != pts } == true)
                    throw IOException("PROTOCOL: conflicting v4 audio completion proof")
                lane.pendingAudioCompletion = pts
                return true
            }
            lane.completedPts = pts
            lane.pendingAudioCompletion = null
            lane.writtenRawAudio.clear()
            lane.phase = Phase.ACTIVE
            lane.deadline = null
            lane.unresolvedAt = null
            return true
        }

        fun written(track: Int, incarnation: Int, message: Wire.Message): Boolean = withRetirements {
            val lane = track(track)
            lane.lock.withLock {
                budget.checkActive()
                if (!current(lane, incarnation, message.generation) || message.track != track ||
                    message.session != session || !budget.isCurrentWrite(message)) return@withLock false
                if (expireLocked(track, lane)) return@withLock false
                if (track != 2 || message.type != Wire.AUDIO_PACKET || lane.phase != Phase.WAIT_PROOF)
                    return@withLock true
                lane.audioWritten = true
                if (!lane.deferred) {
                    if (lane.writtenRawAudio.size >= 4096) {
                        retireLocked(track, lane, incarnation, "audio-proof-capacity", true)
                        return@withLock false
                    }
                    val start = maxOf(message.pts, lane.cutoff)
                    val end = checkNotNull(lane.timing).endPts(message.pts, message.payload)
                    if (start < end) lane.writtenRawAudio.add(start to end)
                }
                lane.pendingAudioCompletion?.let { completeLocked(track, lane, it) }
                true
            }
        }

        fun checkDeadline(track: Int): Boolean = withRetirements {
            val lane = track(track)
            if (!lane.lock.tryLock()) return@withRetirements false
            try {
                budget.checkActive()
                expireLocked(track, lane)
            } finally { lane.lock.unlock() }
        }

        private fun expireLocked(track: Int, lane: Track): Boolean {
            if (lane.unavailable) return true
            val started = (if (track == 2) lane.unresolvedAt else lane.deadline) ?: return false
            if ((now() - started).coerceAtLeast(0) < 10_000_000_000L) return false
            if (track == 2) {
                unavailableLocked(track, lane, "TIMEOUT", "Audio recovery exceeded its original ten-second deadline")
                return true
            }
            return retireLocked(track, lane, lane.incarnation, "deadline", true)
        }

        private fun unavailableLocked(track: Int, lane: Track, code: String, detail: String) {
            if (lane.unavailable) return
            lane.unavailable = true
            val incarnation = lane.incarnation
            if (incarnation > 0) retireLocked(track, lane, incarnation, code, false)
            checkNotNull(retirements.get()).add(Triple(track, incarnation, "$code: $detail"))
        }

        fun needsKeyFrame(incarnation: Int): Boolean = withRetirements {
            val lane = track(1)
            if (!lane.lock.tryLock()) return@withRetirements false
            try {
                budget.checkActive()
                if (lane.incarnation != incarnation || incarnation <= 0 || lane.phase != Phase.WAIT_SOURCE)
                    return@withRetirements false
                if (expireLocked(1, lane)) return@withRetirements false
                val at = now()
                if (lane.lastKeyRequest?.let { at - it < 500_000_000L } == true) return@withRetirements false
                lane.lastKeyRequest = at
                true
            } finally { lane.lock.unlock() }
        }

        fun isActive(track: Int): Boolean {
            val lane = track(track)
            return budget.isActive() && lane.phase == Phase.ACTIVE
        }

        fun unavailable(track: Int, incarnation: Int, generation: Int): Boolean = withRetirements {
            val lane = track(track)
            lane.lock.withLock {
                if (!current(lane, incarnation, generation) || lane.unavailable) return@withLock false
                lane.unavailable = true
                retireLocked(track, lane, incarnation, "peer-unavailable", false)
                true
            }
        }

        fun stopAudio() = withRetirements {
            val lane = track(2)
            lane.lock.withLock {
                lane.unavailable = true
                retireLocked(2, lane, lane.incarnation, "audio-unavailable", false)
                if (budget.isActive()) budget.discardMediaForRecovery(2)
            }
        }

        fun audioFailureTriggered() = withRetirements {
            val lane = track(2)
            lane.lock.withLock {
                if (!lane.unavailable) {
                    if (lane.unresolvedAt == null) lane.unresolvedAt = now()
                    expireLocked(2, lane)
                }
            }
        }

        private fun current(lane: Track, incarnation: Int, generation: Int) =
            incarnation > 0 && lane.incarnation == incarnation && generation > 0 &&
                lane.sourceGeneration == generation
    }

    private inline fun <T> withNotifications(action: () -> T): T {
        if (notifications.get() != null) return action()
        val pending = ArrayList<String>()
        notifications.set(pending)
        var failure: Throwable? = null
        try {
            return action()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            notifications.remove()
            for (event in pending) {
                try {
                    if (event.startsWith("event=STREAM_RECOVERY_BEGIN ") ||
                        event.startsWith("event=STREAM_RECOVERY_COMPLETE ")) stateChanged(event)
                    if (diagnostic != null) checkNotNull(diagnosticDispatcher).publish("$event session=$session", diagnostic)
                }
                catch (error: Throwable) {
                    if (failure == null) throw error else failure.addSuppressed(error)
                }
            }
        }
    }

    private fun notifyDiagnostic(event: String) {
        checkNotNull(notifications.get()).add(event)
    }

    fun config(track: Int, generation: Int, config: JSONObject) = withNotifications {
        budget.checkActive()
        requireTrack(track)
        trackLocks[track].withLock {
            budget.checkActive()
            requireWithinDeadline(track)
            if (generation != sourceGeneration[track] + 1)
                throw IOException("PROTOCOL: nonsequential capture configuration during recovery")
            if (track == 2 && sourceGeneration[track] > 0)
                throw IOException("AUDIO_FAILED: audio format changes require a new capture session")
            sourceGeneration[track] = generation
            sourcePts[track] = -1
            configs[track] = JSONObject(config.toString())
            if (track == 2) audioTiming = AudioPacketTiming.fromConfig(config)
            begin(track, "capture", initial = wireGeneration[track] == 0)
        }
    }

    fun ready(): Boolean = withNotifications {
        budget.checkActive()
        if (!initialReady && budget.allReady()) initialReady = true
        if (!initialReady && !trackLocalStartup) return false
        var videoAdvanced = false
        for (track in enabledTracks()) {
            if (!trackLocks[track].tryLock()) continue
            try {
                budget.checkActive()
                if (state[track] == State.WAIT_READY && budget.trackReady(track)) {
                    requireWithinDeadline(track)
                    advanceReady(track)
                    if (track == 1) videoAdvanced = true
                }
            } finally { trackLocks[track].unlock() }
        }
        return videoAdvanced && retryKeyFrame()
    }

    private fun advanceReady(track: Int) {
        if (state[track] != State.WAIT_READY || !budget.trackReady(track)) return
        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.RECOVERY, DiagnosticStage.READY,
            track, wireGeneration[track], cutoff = minimumPts[track])
        if (track == 2 && wireGeneration[track] == 1) {
            val first = budget.firstQueuedAudioPts()
            initialAudioCutoffPending = first == null
            minimumPts[2] = maxOf(now() / 1000, first ?: 0)
            state[track] = State.WAIT_SOURCE
        } else {
            state[track] = State.WAIT_SOURCE
            if (track == 1) minimumPts[track] = now() / 1000
        }
        if (track == 2) releaseAudioIfReady()
    }

    fun request(track: Int, generation: Int) = withNotifications {
        budget.checkActive()
        requireTrack(track)
        trackLocks[track].withLock {
            budget.checkActive()
            TelemetryRegistry.evidence("sender", session, track, generation, IncidentEvidence.Stage.REQUEST)
            requireWithinDeadline(track)
            validateGeneration(track, generation)
            if (generation != wireGeneration[track] || state[track] == State.WAIT_READY) return
            begin(track, "receiver")
        }
    }

    fun keyProved(generation: Int, pts: Long) = trackLocks[1].withLock {
        budget.checkActive()
        requireTrack(1)
        requireWithinDeadline(1)
        if (!acknowledgement(1, generation, pts)) return
        if (state[1] != State.WAIT_PROOF && state[1] != State.ACTIVE)
            throw IOException("PROTOCOL: unexpected decoded-key proof")
        keyProved = true
    }

    fun completed(track: Int, generation: Int, pts: Long) = withNotifications {
        budget.checkActive()
        requireTrack(track)
        trackLocks[track].withLock { completeLocked(track, generation, pts) }
    }

    private fun completeLocked(track: Int, generation: Int, pts: Long) {
        budget.checkActive()
        requireWithinDeadline(track)
        if (!acknowledgement(track, generation, pts)) return
        if (state[track] == State.ACTIVE) {
            if (completedPts[track] != pts) throw IOException("PROTOCOL: conflicting recovery completion proof")
            return
        }
        if (state[track] != State.WAIT_PROOF || track == 1 && !keyProved)
            throw IOException("PROTOCOL: unexpected track recovery completion")
        if (track == 2) {
            if (pendingAudioCompletion?.let { it != pts } == true)
                throw IOException("PROTOCOL: conflicting recovery completion proof")
            if (writtenAudio.none { pts >= it.first && pts < it.second }) {
                val writing = budget.writingAudio()
                if (writing == null || writing.generation != generation || pts < writing.pts ||
                    pts >= checkNotNull(audioTiming).endPts(writing.pts, writing.payload))
                    throw IOException("PROTOCOL: audio completion does not match submitted source audio")
                pendingAudioCompletion = pts
                return
            }
            pendingAudioCompletion = null
            writtenAudio.clear()
        }
        completedPts[track] = pts
        unresolvedAt[track] = null
        state[track] = State.ACTIVE
        active.set(track, 1)
        notifyDiagnostic("event=STREAM_RECOVERY_COMPLETE track=$track generation=$generation pts_us=$pts")
        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.RECOVERY, DiagnosticStage.COMPLETE,
            track, generation, pts = pts, cutoff = minimumPts[track])
    }

    fun written(packet: Wire.Message) = withNotifications {
        if (packet.type != Wire.AUDIO_PACKET) return
        budget.checkActive()
        trackLocks[2].withLock { writtenAudioLocked(packet) }
    }

    private fun writtenAudioLocked(packet: Wire.Message) {
        budget.checkActive()
        if (!withAudio || packet.track != 2 || packet.session != session || packet.generation > wireGeneration[2])
            throw IOException("PROTOCOL: invalid audio write completion")
        if (!budget.isCurrentWrite(packet)) return
        if (packet.generation == 1 && wireGeneration[2] == 1 && state[2] == State.ACTIVE) {
            requireWithinDeadline(2)
            unresolvedAt[2] = null
        }
        if (packet.generation != wireGeneration[2] || state[2] != State.WAIT_PROOF) return
        requireWithinDeadline(2)
        var start = maxOf(packet.pts, minimumPts[2])
        var end = checkNotNull(audioTiming).endPts(packet.pts, packet.payload)
        if (start >= end) return
        var index = 0
        while (index < writtenAudio.size && writtenAudio[index].second < start) index++
        while (index < writtenAudio.size && writtenAudio[index].first <= end) {
            val merged = writtenAudio.removeAt(index)
            start = minOf(start, merged.first)
            end = maxOf(end, merged.second)
        }
        if (writtenAudio.size >= 4096) {
            notifyDiagnostic("event=STREAM_RECOVERY_PROOF_CAPACITY track=2 generation=${wireGeneration[2]} intervals=${writtenAudio.size} max_intervals=4096")
            begin(2, "audio-proof-window-capacity")
            return
        }
        writtenAudio.add(index, start to end)
        pendingAudioCompletion?.let { completeLocked(2, packet.generation, it) }
    }

    private fun acknowledgement(track: Int, generation: Int, pts: Long): Boolean {
        validateGeneration(track, generation)
        if (generation < wireGeneration[track]) return false
        if (pts < 0 || track == 1 && pts != sentKeyPts[1] || track == 2 && pts < minimumPts[2])
            throw IOException("PROTOCOL: proof does not match the track recovery source window")
        return true
    }

    fun packet(packet: Wire.Message) = withNotifications {
        budget.checkActive()
        Wire.validate(packet.type, packet.flags, packet.session, packet.track, packet.generation, packet.pts, packet.payload.size)
        val track = packet.track
        requireTrack(track)
        trackLocks[track].withLock { packetLocked(packet, track) }
    }

    private fun packetLocked(packet: Wire.Message, track: Int) {
        budget.checkActive()
        requireWithinDeadline(track)
        if (initialReady || trackLocalStartup) advanceReady(track)
        if (packet.generation != sourceGeneration[track] || packet.session != session ||
            packet.type != (if (track == 1) Wire.VIDEO_FRAME else Wire.AUDIO_PACKET) ||
            (track == 1 || audioTiming?.codec != "opus") && packet.pts < sourcePts[track])
            throw IOException("PROTOCOL: invalid capture media during track recovery")
        sourcePts[track] = packet.pts
        val mapped = packet.copy(generation = wireGeneration[track])
        if (track == 2 && state[2] in setOf(State.WAIT_READY, State.WAIT_SOURCE)) {
            val audioReady = initialReady || trackLocalStartup && state[2] == State.WAIT_SOURCE
            if (audioReady && wireGeneration[2] == 1 && initialAudioCutoffPending) {
                minimumPts[2] = maxOf(now() / 1000, packet.pts)
                initialAudioCutoffPending = false
            }
            val pressure = budget.holdRecoveryAudio(mapped, checkNotNull(audioTiming),
                if (audioReady && !initialAudioCutoffPending) minimumPts[2] else null)
            if (pressure != null) {
                if (!audioReady) throw SenderCongestionException(pressure)
                begin(2, "audio-preroll-capacity")
            }
            releaseAudioIfReady()
            return
        }
        if (state[track] == State.WAIT_READY) {
            if (track == 1) videoDropped(mapped, DiagnosticReason.SOURCE_PENDING)
            return
        }
        if (track == 1 && state[1] == State.WAIT_SOURCE) {
            if (packet.flags and 1 == 0 || packet.pts < minimumPts[1] || now() / 1000 - packet.pts > 250_000) {
                videoDropped(mapped, DiagnosticReason.STALE)
                return
            }
            val config = checkNotNull(configs[1])
            val csd = config.optJSONArray("csd")
            RandomAccessPoint.verify(config.getString("codec"), packet.payload,
                if (csd == null) emptyList() else (0 until csd.length()).map { Base64.getDecoder().decode(csd.getString(it)) })
        }
        val pressure = budget.tryOfferMedia(mapped)
        if (pressure != null) {
            if (track == 1) videoDropped(mapped, DiagnosticReason.CAPACITY)
            notifyDiagnostic("event=STREAM_RECOVERY_PRESSURE ${pressure.fields()}")
            begin(track, "sender")
            return
        }

        if (track == 1 && state[1] == State.WAIT_SOURCE) {
            state[1] = State.WAIT_PROOF
            sentKeyPts[1] = packet.pts
            notifyDiagnostic("event=STREAM_RECOVERY_KEY track=1 generation=${wireGeneration[1]} pts_us=${packet.pts}")
        }
    }

    private fun videoDropped(packet: Wire.Message, reason: DiagnosticReason) {
        RemoteDiagnostics.recorder.video("sender", session, packet.generation, DiagnosticVideoStage.SOURCE_DROPPED,
            packet.pts, packet.payload.size.toLong(), keyFrame = packet.flags and 1 != 0, reason = reason)
    }

    private fun releaseAudioIfReady() {
        if (!withAudio || state[2] != State.WAIT_SOURCE) return
        if (wireGeneration[2] == 1) budget.firstQueuedAudioPts()?.let { first ->
            val timing = checkNotNull(audioTiming)
            val primed = Math.addExact(first, timing.prerollUs)
            if (timing.prerollUs > 0 && primed > minimumPts[2] && budget.initialAudioPrefixRetired()) {
                begin(2, "initial-audio-preroll-retired")
                return
            }
            minimumPts[2] = maxOf(minimumPts[2], primed)
        }
        when (budget.releaseRecoveryAudio(minimumPts[2], checkNotNull(audioTiming), freshRawWindow = wireGeneration[2] > 1)) {
            RecoveryAudioCoverage.READY -> {
                state[2] = if (wireGeneration[2] == 1) State.ACTIVE else State.WAIT_PROOF
                if (state[2] == State.ACTIVE) active.set(2, 1)
            }
            RecoveryAudioCoverage.LOST -> begin(2, "audio-source-window-lost")
            RecoveryAudioCoverage.WAITING -> Unit
        }
    }

    fun checkDeadline() = withNotifications {
        budget.checkActive()
        for (track in enabledTracks()) {
            if (!trackLocks[track].tryLock()) continue
            try {
                budget.checkActive()
                requireWithinDeadline(track)
                if (initialReady || trackLocalStartup) advanceReady(track)
                if (track == 2) releaseAudioIfReady()
            } finally { trackLocks[track].unlock() }
        }
    }

    private fun requireWithinDeadline(track: Int) {
        val started = unresolvedAt[track] ?: return
        val elapsed = (now() - started).coerceAtLeast(0)
        if (elapsed >= 10_000_000_000L) {
            TelemetryRegistry.evidence("sender", session, track, wireGeneration[track],
                IncidentEvidence.Stage.DEADLINE_EXPIRED, unresolvedAt[track] ?: -1, now(),
                state[track].ordinal.toLong(), minimumPts[track], sourcePts[track])
            TelemetryRegistry.event("sender", session,
                DiagnosticKind.RECOVERY.ordinal + 1, DiagnosticStage.FAILED.ordinal,
                track, wireGeneration[track], minimumPts[track],
                listOf(sourcePts[track], state[track].ordinal.toLong(), elapsed, 10_000_000_000L,
                        sentKeyPts[track] ?: -1, if (track == 1 && keyProved) 1L else 0L,
                        if (track == 2) pendingAudioCompletion ?: -1 else -1,
                        if (track == 2) writtenAudio.size.toLong() else 0,
                        when (lastTrigger[track]) {
                            "capture" -> 1L
                            "receiver" -> 2L
                            "sender" -> 3L
                            "audio-preroll-capacity" -> 4L
                            "initial-audio-preroll-retired" -> 5L
                            "audio-source-window-lost" -> 6L
                            "audio-proof-window-capacity" -> 7L
                            else -> 0L
                        }), failure = true)
            RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.RECOVERY, DiagnosticStage.FAILED,
                track, wireGeneration[track], pts = sourcePts[track], cutoff = minimumPts[track],
                reason = DiagnosticReason.FAILURE, point = DiagnosticPoint.RECOVERY)
            throw RecoveryDeadlineException(track, wireGeneration[track], state[track].name, lastTrigger[track],
                elapsed, minimumPts[track], sourcePts[track], sentKeyPts[track], track == 1 && keyProved,
                if (track == 2) pendingAudioCompletion else null, if (track == 2) writtenAudio.size else 0)
        }
    }

    fun retryKeyFrame(): Boolean {
        budget.checkActive()
        if (!withVideo) return false
        if (!trackLocks[1].tryLock()) return false
        try {
            budget.checkActive()
            requireWithinDeadline(1)
            if (state[1] != State.WAIT_SOURCE ||
                lastKeyRequest?.let { now() - it < 500_000_000L } == true) return false
            lastKeyRequest = now()
            return true
        } finally { trackLocks[1].unlock() }
    }

    fun isStreaming(): Boolean = budget.isActive() && initialReady && enabledTracks().all { track ->
        active.get(track) != 0 && budget.trackReady(track)
    }

    fun whenStreaming(action: () -> Unit) {
        if (isStreaming()) action()
    }

    private fun begin(track: Int, reason: String, initial: Boolean = false) {
        active.set(track, 0)
        lastTrigger[track] = reason
        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.RECOVERY, DiagnosticStage.RESET,
            track, wireGeneration[track], cutoff = minimumPts[track],
            reason = when (reason) {
                "capture" -> DiagnosticReason.CAPTURE
                "receiver", "q1_packet_count", "q1_byte_limit", "q1_pts_span",
                "retained_reservation_bytes", "diagnostic_isolation" -> DiagnosticReason.RECEIVER
                "audio-source-window-lost" -> DiagnosticReason.SOURCE_WINDOW_LOST
                "initial-audio-preroll-retired" -> DiagnosticReason.PREROLL_MISSING
                "audio-proof-window-capacity" -> DiagnosticReason.PROOF_CAPACITY
                else -> DiagnosticReason.PRESSURE
            })
        if (unresolvedAt[track] == null) unresolvedAt[track] = now()
        if (!initial || track == 2) budget.discardMediaForRecovery(track)
        state[track] = State.WAIT_READY
        completedPts[track] = null
        if (track == 1) {
            sentKeyPts[1] = null
            keyProved = false
        } else {
            minimumPts[2] = Math.addExact(now() / 1000, checkNotNull(audioTiming).prerollUs)
            initialAudioCutoffPending = false
            writtenAudio.clear()
            pendingAudioCompletion = null
        }
        wireGeneration[track] = next(wireGeneration[track])
        TelemetryRegistry.evidence("sender", session, track, wireGeneration[track],
            IncidentEvidence.Stage.DEADLINE, unresolvedAt[track] ?: -1,
            (unresolvedAt[track] ?: now()) + 10_000_000_000L, state[track].ordinal.toLong())
        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.RECOVERY, DiagnosticStage.BEGIN,
            track, wireGeneration[track], cutoff = minimumPts[track])
        val config = JSONObject(checkNotNull(configs[track]).toString())
        TelemetryRegistry.trackConfiguration("sender", session, track, wireGeneration[track],
            config.optString("codec"), config.optInt("width"), config.optInt("height"),
            config.optInt("sampleRate"), config.optInt("channels"))
        if (track == 2 && !initial) config.put("recoveryPtsUs", minimumPts[2].toString())
        budget.offer(Wire.config(session, track, wireGeneration[track], config))
        notifyDiagnostic("event=STREAM_RECOVERY_BEGIN track=$track reason=$reason generation=${wireGeneration[track]}")
    }

    private fun validateGeneration(track: Int, generation: Int) {
        if (generation <= 0 || generation > wireGeneration[track])
            throw IOException("PROTOCOL: invalid track recovery generation")
    }

    private fun requireTrack(track: Int) {
        if (track !in 1..2 || track == 1 && !withVideo || track == 2 && !withAudio)
            throw IOException("PROTOCOL: recovery track is not enabled")
    }

    private fun enabledTracks() = listOf(1.takeIf { withVideo }, 2.takeIf { withAudio }).filterNotNull()

    private fun next(generation: Int): Int {
        if (generation == Int.MAX_VALUE) throw IOException("PROTOCOL: track recovery generation exhausted")
        return generation + 1
    }
}

internal typealias StreamRecoverySenderV4 = StreamRecoverySender.StreamRecoverySenderV4
