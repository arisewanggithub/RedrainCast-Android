package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.screencopy.receiver.media.AudioCumulativeSnapshot
import org.screencopy.receiver.media.AudioPlayer
import org.screencopy.receiver.media.AudioSummaryRead
import org.screencopy.receiver.media.AudioSummaryReadKind
import org.screencopy.receiver.media.AudioSummaryReader
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

/** Fixed vocabulary: no media, arbitrary log text, addresses or exception messages. */
enum class DiagnosticKind(val group: String) {
    SESSION("session"), RECOVERY("recovery"), AUDIO_CAPTURE("audio.capture"),
    AUDIO_TRANSPORT("audio.transport"), AUDIO_QUEUE("audio.queue"), AUDIO_OUTPUT("audio.output"),
    VIDEO_PROGRESS("video.progress"), TRANSPORT_HEALTH("transport.health")
}

enum class DiagnosticStage {
    STARTED, ENDED, CONFIG, BEGIN, COMPLETE, FAILED, ADMITTED, REJECTED, PRESSURE,
    READY, RESET, WINDOW, SAMPLE, PROOF, HOLD, EVICTED, SETTLED
}

enum class DiagnosticReason {
    NONE, CAPTURE, RECEIVER, PRESSURE, SOURCE_WINDOW_LOST, PREROLL_MISSING,
    SOURCE_PENDING, PROOF_CAPACITY, STOPPED, FAILURE, STALE, CAPACITY, WINDOW_GAP, REPLACED
}
enum class DiagnosticPoint {
    UNSPECIFIED, READ, WRITE, DECODE, RESAMPLE, COMPENSATE, REFILL, TIMING, QUEUE, RECOVERY,
    AUDIO_START_WAIT, RECOVERY_RETIRE, RECOVERY_CONSTRUCT
}

internal data class TransportOperationIds(val audio: Long, val health: Long)

internal fun liveQueueAgeNs(now: Long, observedAt: Long): Long? {
    if (now < observedAt) return null
    return try { Math.subtractExact(now, observedAt) }
    catch (_: ArithmeticException) { null }
}

internal interface LiveAudioSource {
    val identity: Any
    fun request(): Long?
    fun latest(): AudioCumulativeSnapshot?
    fun matchesSession(session: Long): Boolean = true
    fun matchesSample(sample: AudioCumulativeSnapshot): Boolean = true
}

internal class PlayerLiveAudioSource(private val player: AudioPlayer) : LiveAudioSource {
    override val identity: Any get() = player
    override fun request() = player.requestAudioSummarySample()
    override fun latest() = player.latestAudioSummarySample()
    override fun matchesSession(session: Long) = player.diagnosticSession == session
    override fun matchesSample(sample: AudioCumulativeSnapshot) =
        sample.generation == player.diagnosticGeneration
}

internal fun playerLiveAudioSource(player: AudioPlayer): LiveAudioSource = PlayerLiveAudioSource(player)

internal data class Observation(
    var seq: Long,
    val ns: Long,
    val kind: DiagnosticKind,
    val stage: DiagnosticStage,
    val role: String,
    val session: Long,
    val track: Int,
    val generation: Int,
    val operation: Long,
    val pts: Long,
    val endPts: Long,
    val count: Long,
    val bytes: Long,
    val cutoff: Long,
    val reason: DiagnosticReason,
    val point: DiagnosticPoint,
    val metadata: DiagnosticMetadata?,
    val durationNs: Long = -1,
    val controlKind: String? = null,
    val controlData: JSONObject? = null
)

class DiagnosticError(val code: String) : IllegalArgumentException(code)

/**
 * Producers use only bounded atomics and a fixed MPSC queue. JSON, aggregation
 * snapshots and retention are confined to the independent diagnostic control lane.
 */
class DiagnosticRecorder(private val clock: () -> Long = System::nanoTime) {
    companion object {
        const val MAX_RECORDS = 4096
        const val MAX_BYTES = 2 * 1024 * 1024
        const val MAX_RECORD_BYTES = 2048
        const val MAX_VIDEO_TIMING_RECORD_BYTES = 12000
        const val PENDING = 1024
        const val CRITICAL_RESERVED = 128
        const val CRITICAL_RECORDS = 512
        const val CRITICAL_BYTES = 512 * 1024
        const val SLOW_OPERATION_NS = 20_000_000L
        const val VIDEO_TRACE_LIMIT = 64
        const val VIDEO_LONG_INTERVAL_NS = 50_000_000L
        const val VIDEO_LATE_DELAY_US = -20_000L

        private const val ROUTINE_RECORDS = MAX_RECORDS - CRITICAL_RECORDS
        private const val ROUTINE_BYTES = MAX_BYTES - CRITICAL_BYTES
        private val KIND_COUNT = DiagnosticKind.values().size
        private val POINT_COUNT = DiagnosticPoint.values().size
        private val FINAL_SUMMARY_RESERVED = KIND_COUNT * POINT_COUNT + DiagnosticVideoStage.values().size + 1
        private val NONTERMINAL_PRIORITY_LIMIT = PENDING - FINAL_SUMMARY_RESERVED - 1
        private const val METRIC_FIELDS = 11
        private const val DROPPED_REASONS = 5
        private val DROP_NAMES = listOf(
            "routine_capacity", "critical_capacity", "closed_capture", "expired", "oversized_record"
        )

        internal fun capabilitiesForBuild(debug: Boolean) = mapOf(
            "sender" to setOf("session", "recovery", "audio.capture", "audio.transport", "audio.queue", "video.progress", "transport.health"),
            "receiver" to (setOf("session", "recovery", "audio.transport", "audio.queue", "audio.output", "audio.timing", "audio.timing.work", "audio.timing.detail", "audio.timing.owner", "video.progress", "transport.health", "tail.details") +
                if (debug) setOf("video.timing") else emptySet())
        )
        val capabilities = capabilitiesForBuild(dev.redrain.cast.BuildConfig.DEBUG)

        fun limits() = JSONObject().put("maxRecords", MAX_RECORDS).put("maxBytes", MAX_BYTES)
            .put("maxRecordBytes", MAX_VIDEO_TIMING_RECORD_BYTES)
            .put("maxDefaultRecordBytes", MAX_RECORD_BYTES).put("maxDurationMs", 180000)
            .put("maxLineBytes", 16384).put("maxFetchRecords", 32).put("stagingRecords", PENDING)
            .put("reservedCriticalQueueRecords", CRITICAL_RESERVED)
            .put("reservedFinalSummaryRecords", FINAL_SUMMARY_RESERVED)
            .put("reservedTerminalRecords", 1)
            .put("reservedCriticalRetentionRecords", CRITICAL_RECORDS)
            .put("maxRecordsPerSecond", 256).put("maxTelemetryBytesPerSecond", 131072)
            .put("maxCommandsPerSecond", 20).put("frozenRetentionMs", 120000)
            .put("operationSummaryPeriodMs", "samplePeriodMs")
            .put("slowOperationThresholdNs", "$SLOW_OPERATION_NS")
    }

    internal data class Retained(val seq: Long, val event: JSONObject, val bytes: Int)

    internal class SequenceLoss {
        var count = 0L
        var first = 0L
        var last = 0L
        var exact = true
        fun record(seq: Long) {
            if (count == 0L) first = seq
            else if (last == Long.MAX_VALUE || seq != last + 1) exact = false
            last = seq
            if (count >= 0) count = if (count == Long.MAX_VALUE) -1 else count + 1
        }
        fun json() = JSONObject().put("count", if (count < 0) JSONObject.NULL else "$count")
            .put("firstSeq", if (count == 0L) JSONObject.NULL else "$first")
            .put("lastSeq", if (count == 0L) JSONObject.NULL else "$last")
            .put("exactRange", count > 0 && exact)
    }

    internal class Capture(
        val id: String,
        val role: String,
        @Volatile var session: Long?,
        val flags: Set<String>,
        var started: Long,
        @Volatile var expires: Long,
        val period: Long,
        val operationFloor: Long,
        val reservedBytes: Int = 0,
        val liveSummary: Boolean = false,
        liveClock: () -> Long = System::nanoTime,
        var liveAudioProvider: (() -> LiveAudioSource?)? = null,
        val liveOwner: AtomicBoolean? = null
    ) {
        internal class SenderEnd(val owner: SenderTelemetrySession?)
        val deferredSenderEnd = AtomicReference<SenderEnd?>()
        val deferredRetirement = AtomicBoolean()
        // Non-negative state is the next sequence; the sign bit closes admission.
        val queueState = AtomicLong(0)
        val queueHead = AtomicLong(0)
        val queue = AtomicReferenceArray<Observation?>(PENDING)
        val dropCounts = AtomicLongArray(DROPPED_REASONS)
        val dropFirstNs = AtomicLongArray(DROPPED_REASONS).apply {
            for (i in 0 until length()) set(i, Long.MAX_VALUE)
        }
        val dropLastNs = AtomicLongArray(DROPPED_REASONS).apply {
            for (i in 0 until length()) set(i, Long.MIN_VALUE)
        }
        val dropTimeUnknown = AtomicLongArray(DROPPED_REASONS)
        val routine = ArrayDeque<Retained>()
        val critical = ArrayDeque<Retained>()
        var routineBytes = 0
        var criticalBytes = 0
        var evicted = 0L
        val routineEvictions = SequenceLoss()
        val criticalEvictions = SequenceLoss()
        val oversizedRecords = SequenceLoss()
        @Volatile var collecting = true
        var ended: Long? = null
        var retentionAt: Long? = null
        var pairRetentionHeld = false
        @Volatile var reason: String? = null
        var sampleAt = started + period
        var aggregateAt = started

        val inFlightIds = AtomicLongArray(256)
        val inFlightStartedNs = AtomicLongArray(256)
        val inFlightKinds = AtomicLongArray(256)
        val inFlightPoints = AtomicLongArray(256)
        val inFlightTracks = AtomicLongArray(256)
        val inFlightGenerations = AtomicLongArray(256)
        val inFlightPts = AtomicLongArray(256)
        val inFlightEndPts = AtomicLongArray(256)
        val inFlightCounts = AtomicLongArray(256)
        val inFlightBytes = AtomicLongArray(256)
        val untrackedOperations = AtomicLong()
        val video = AtomicReferenceArray<DiagnosticVideoProgress?>(DiagnosticVideoStage.values().size)
        val staleVideoUpdates = AtomicLong()
        val videoGeneration = AtomicLong()
        val videoTraceCandidates = AtomicLong()
        val liveVideo = if (liveSummary) LiveVideoCounters(liveClock) else null
        val liveSenderAudio = if (liveSummary && role == "sender" && "audio.capture" in flags)
            LiveSenderAudioCounters() else null
        var liveVideoApplicability = "unknown"
        var liveAudioApplicability = "unknown"
        val liveVideoProducers = AtomicLong()
        var liveAudioSource: LiveAudioSource? = null
        var liveAudioReader: AudioSummaryReader? = null
        var liveAudioLast: AudioCumulativeSnapshot? = null
        var liveAudioBaselineNs: Long? = null
        var liveAudioSourceStartNs = started
        var liveAudioNativeBaselineNs: Long? = null
        var liveAudioBaselinePending = false
        var liveAudioBoundOnce = false
        var liveAudioChanged = false
        var liveAudioProviderFailed = false
        var liveAudioClockInvalid = false
        var liveAudioStop: LiveAudioStop? = null
        var liveAdmissionDeadline: Long? = null
        @Volatile var liveClockLast = started
        @Volatile var liveClockInvalid = false
        @Volatile var liveClockInvalidAt = started
        @Volatile var liveLeaseExpired = false
        var liveQueueProvider: ((Int) -> LiveQueueSource?)? = null
        val liveQueues = arrayOf(LiveQueueBinding(), LiveQueueBinding())
        val videoTiming = AtomicReference<DiagnosticVideoTiming?>()
        val videoTimingContention = AtomicLong()
        val audioTiming = if (role == "receiver" && "audio.timing" in flags)
            DiagnosticAudioTiming(expires, workEnabled = "audio.timing.work" in flags,
                detailEnabled = "audio.timing.detail" in flags,
                ownerEnabled = "audio.timing.owner" in flags) else null
        var audioBatchDropped = 0L
        var audioProducersAtClose = 0L
        val audioClockObservationAt = AtomicLong(Long.MIN_VALUE)

        // Per-kind/point fixed counters: starts, completions, unnumbered calls,
        // bytes, units, four duration buckets, slow count and maximum duration.
        val metrics = AtomicLongArray(KIND_COUNT * POINT_COUNT * METRIC_FIELDS)
        val slowExampleIds = AtomicLongArray(KIND_COUNT * POINT_COUNT)
        val slowExampleDurations = AtomicLongArray(KIND_COUNT * POINT_COUNT)
        val slowExampleTracks = AtomicLongArray(KIND_COUNT * POINT_COUNT)
        val slowExampleGenerations = AtomicLongArray(KIND_COUNT * POINT_COUNT)
        val slowExamplePts = AtomicLongArray(KIND_COUNT * POINT_COUNT)
        val slowExampleEndPts = AtomicLongArray(KIND_COUNT * POINT_COUNT)
        val slowExampleCounts = AtomicLongArray(KIND_COUNT * POINT_COUNT)
        val slowExampleBytes = AtomicLongArray(KIND_COUNT * POINT_COUNT)
    }

    internal data class LiveAudioStop(
        val atNs: Long, val sourceIdentity: Any?, val requestId: Long?
    )

    private val sessions = ConcurrentHashMap<String, Long>()
    private val deferredSenderSession = AtomicReference<Long?>()
    private class RetirementWork { @Volatile var overflow = false }
    private val retirementScheduled = AtomicReference<RetirementWork?>()
    @Volatile private var capture: Capture? = null
    @Volatile private var senderPrearm: Pair<String, LiveSenderPrearm>? = null
    internal class LiveReservation internal constructor(
        val role: String, val session: Long, val startedNs: Long, val deadlineNs: Long,
        internal val owner: AtomicBoolean,
        internal val independentConsent: Boolean = false,
        internal val diagnosticFlags: Set<String> = emptySet(),
        val captureId: String = UUID.randomUUID().toString()
    )
    private var liveReservation: LiveReservation? = null
    @Volatile private var gate: Capture? = null
    @Volatile internal var afterResponseSnapshot: (() -> Unit)? = null
    @Volatile internal var afterSequenceReservation: (() -> Unit)? = null
    @Volatile internal var beforeVideoTimingSwap: (() -> Unit)? = null
    @Volatile internal var afterVideoTimingReplacement: (() -> Unit)? = null
    @Volatile internal var afterAudioTimingAttemptedSnapshot: (() -> Unit)? = null
    // Tests may disable, but never enable, a build capability.
    internal var disableVideoTimingForTest = false
    private fun supportsVideoTiming() = dev.redrain.cast.BuildConfig.DEBUG && !disableVideoTimingForTest
    private var consent = true
    private var delegatedSession: Long? = null
    private var delegatedActive = false
    @Volatile private var delegatedOwner: (() -> Boolean)? = null
    @Volatile private var proxyOwner: AtomicBoolean? = null

    private fun ownerActive(): Boolean =
        proxyOwner?.get() != false && delegatedOwner?.invoke() != false

    @Synchronized internal fun restrictToReceiver(session: Long, ownerActive: () -> Boolean = { true }) {
        revoke()
        delegatedSession = session
        delegatedActive = true
        delegatedOwner = ownerActive
        consent = true
    }
    @Synchronized internal fun endDelegated(session: Long) {
        if (delegatedSession != session || !delegatedActive) return
        delegatedActive = false
        disconnect("delegation_ended")
        delegatedOwner = null
    }
    @Synchronized internal fun unrestricted() {
        delegatedSession = null
        delegatedActive = false
        delegatedOwner = null
    }
    @Synchronized internal fun scope(): JSONObject? = delegatedSession?.let {
        JSONObject().put("role", "receiver").put("session", "$it")
            .put("active", delegatedActive && ownerActive())
    }
    @Synchronized fun grantConsent() { consent = true }

    @Synchronized internal fun reserveLiveSummary(
        role: String, session: Long, owner: AtomicBoolean, liveConsent: Boolean = false,
        diagnosticFlags: Set<String> = emptySet()
    ): LiveReservation {
        if (role == "sender" && !consent && !liveConsent) throw DiagnosticError("PERMISSION_REQUIRED")
        tick()
        checkCaptureAvailable()
        if (role !in capabilities || session <= 0 || sessions[role] != session || !owner.get())
            throw DiagnosticError("SESSION_ENDED")
        if (diagnosticFlags.any { it !in capabilities.getValue(role) } ||
            "video.timing" in diagnosticFlags && !supportsVideoTiming())
            throw DiagnosticError("UNSUPPORTED_FLAG")
        if ("video.timing" in diagnosticFlags && "video.progress" !in diagnosticFlags ||
            "audio.timing.work" in diagnosticFlags && "audio.timing" !in diagnosticFlags ||
            "audio.timing.detail" in diagnosticFlags && "audio.timing.work" !in diagnosticFlags ||
            "audio.timing.owner" in diagnosticFlags && "audio.timing.detail" !in diagnosticFlags)
            throw DiagnosticError("INVALID_ARGUMENT")
        if (delegatedSession != null) throw DiagnosticError("BUSY")
        val started = clock()
        val deadline = try { Math.addExact(started, 5_000_000_000L) }
        catch (_: ArithmeticException) { throw DiagnosticError("STATE_UNAVAILABLE") }
        return LiveReservation(role, session, started, deadline, owner, liveConsent,
            diagnosticFlags.toSet()).also { liveReservation = it }
    }

    @Synchronized internal fun releaseLiveReservation(reservation: LiveReservation) {
        if (liveReservation === reservation) liveReservation = null
    }

    @Synchronized internal fun armNextLiveSender(arm: LiveSenderPrearm, waitMs: Int): String? {
        val owner = arm.owner
        if (!owner.get() || waitMs !in 1..600_000) throw DiagnosticError("INVALID_ARGUMENT")
        tick()
        if (sessions.containsKey("sender")) return null
        checkCaptureAvailable()
        if (delegatedSession != null) throw DiagnosticError("BUSY")
        val now = clock()
        val expires = try { Math.addExact(now, waitMs * 1_000_000L) }
        catch (_: ArithmeticException) { throw DiagnosticError("STATE_UNAVAILABLE") }
        val id = UUID.randomUUID().toString()
        val c = Capture(id, "sender", null, capabilities.getValue("sender"), now, expires,
            5_000_000_000L, operations.get(), liveSummary = true, liveClock = clock, liveOwner = owner)
        capture = c
        proxyOwner = owner
        senderPrearm = id to arm
        return id
    }

    internal fun senderPrearm(session: Long): LiveSenderPrearm? {
        val c = capture ?: return null
        val entry = senderPrearm ?: return null
        return entry.second.takeIf { c.id == entry.first && c.session == session && c.collecting &&
            c.liveOwner === it.owner && it.owner.get() && gate === c }
    }

    internal class PreparedReceiver internal constructor(internal val capture: Capture, val owner: AtomicBoolean)

    internal fun prepareLiveReceiver(owner: AtomicBoolean): PreparedReceiver {
        val now = clock()
        val expires = Math.addExact(now, 60_000_000_000L)
        val c = Capture(UUID.randomUUID().toString(), "receiver", null, capabilities.getValue("receiver"),
            now, expires, 5_000_000_000L, operations.get(), liveSummary = true, liveClock = clock,
            liveOwner = owner)
        c.audioTiming?.bindOwnerGate(owner)
        return PreparedReceiver(c, owner)
    }

    @Synchronized internal fun bindPreparedReceiver(
        prepared: PreparedReceiver, session: Long, tracks: LiveTrackApplicability,
        audio: (() -> LiveAudioSource?)?, queues: ((Int) -> LiveQueueSource?)?
    ): Boolean {
        val c = prepared.capture
        if (!prepared.owner.get() || capture != null || delegatedSession != null ||
            sessions.containsKey("receiver") || session <= 0) return false
        val now = clock()
        val expires = try { Math.addExact(now, 60_000_000_000L) } catch (_: ArithmeticException) { return false }
        val sampleAt = try { Math.addExact(now, c.period) } catch (_: ArithmeticException) { return false }
        c.session = session
        c.started = now
        c.expires = expires
        c.sampleAt = sampleAt
        c.aggregateAt = now
        c.liveClockLast = now
        c.liveAudioSourceStartNs = now
        c.liveVideoApplicability = tracks.video
        c.liveAudioApplicability = tracks.audio
        c.liveAudioProvider = if (tracks.audio == "disabled") null else audio
        c.liveQueueProvider = queues
        c.audioTiming?.renewDeadline(expires)
        sessions["receiver"] = session
        proxyOwner = prepared.owner
        capture = c
        gate = c
        observe("receiver", session, DiagnosticKind.SESSION, DiagnosticStage.STARTED)
        return true
    }

    @Synchronized internal fun adoptPreparedReceiver(prepared: PreparedReceiver, session: Long) {
        val c = prepared.capture
        if (capture !== c || c.session != session || c.liveOwner !== prepared.owner ||
            !prepared.owner.get() || gate !== c || sessions["receiver"] != session || !c.collecting)
            throw DiagnosticError("SESSION_ENDED")
    }

    @Synchronized internal fun adoptArmedLiveSender(
        id: String, owner: AtomicBoolean, session: Long, tracks: LiveTrackApplicability,
        queues: ((Int) -> LiveQueueSource?)?
    ) {
        val c = capture ?: throw DiagnosticError("SESSION_ENDED")
        if (c.id != id || c.liveOwner !== owner || c.session != session || !owner.get())
            throw DiagnosticError("SESSION_ENDED")
        if (!c.collecting) {
            if (!liveCaptureEnded(id, owner) || sessions["sender"]?.let { it != session } == true)
                throw DiagnosticError("SESSION_ENDED")
            return
        }
        if (gate !== c || sessions["sender"] != session) throw DiagnosticError("SESSION_ENDED")
        c.liveVideoApplicability = tracks.video
        c.liveAudioApplicability = tracks.audio
        c.liveQueueProvider = queues
    }

    @Synchronized internal fun configurePrearmedSender(
        session: Long, arm: LiveSenderPrearm, tracks: LiveTrackApplicability,
        queues: ((Int) -> LiveQueueSource?)?
    ) {
        val entry = senderPrearm ?: return
        if (entry.second !== arm) return
        adoptArmedLiveSender(entry.first, arm.owner, session, tracks, queues)
    }

    @Synchronized internal fun armedLiveSenderEnded(id: String, owner: AtomicBoolean): Boolean {
        val c = capture ?: return true
        return c.id != id || c.liveOwner !== owner || c.session != null && !c.collecting
    }

    @Synchronized internal fun commitLiveReservation(
        reservation: LiveReservation, audioProvider: (() -> LiveAudioSource?)? = null,
        committedNs: Long? = null, applicability: LiveTrackApplicability? = null,
        queueSources: ((Int) -> LiveQueueSource?)? = null
    ): JSONObject {
        val now = clock()
        if (liveReservation !== reservation || !reservation.owner.get() ||
            sessions[reservation.role] != reservation.session || now >= reservation.deadlineNs ||
            liveQueueAgeNs(now, reservation.startedNs) == null)
            throw DiagnosticError("STATE_UNAVAILABLE")
        val boundary = committedNs ?: now
        if (boundary > now || liveQueueAgeNs(boundary, reservation.startedNs) == null)
            throw DiagnosticError("STATE_UNAVAILABLE")
        val receiverLeaseDeadline = if (reservation.role == "receiver") {
            try { Math.addExact(reservation.startedNs, 60_000_000_000L) }
            catch (_: ArithmeticException) { throw DiagnosticError("STATE_UNAVAILABLE") }
        } else null
        liveReservation = null
        return allocateLiveSummary(
            reservation.role, reservation.session, 60_000, reservation.owner,
            if (reservation.role == "receiver" && applicability?.audio == "disabled") null else audioProvider,
            reservation.captureId, boundary, reservation.independentConsent, receiverLeaseDeadline,
            reservation.diagnosticFlags).also {
            val c = requireCapture(reservation.captureId)
            applicability?.let { mask ->
                c.liveVideoApplicability = mask.video
                c.liveAudioApplicability = mask.audio
            }
            c.liveQueueProvider = queueSources
        }
    }

    private fun checkCaptureAvailable() {
        liveReservation?.let { throw DiagnosticError("CAPTURE_ACTIVE") }
        capture?.let { throw DiagnosticError(if (it.collecting) "CAPTURE_ACTIVE" else "RETAINED_CAPTURE_EXISTS") }
    }
    private val operations = AtomicLong()
    val clockId: String = UUID.randomUUID().toString()
    @Volatile var lastEndReason: String? = null
        private set
    val collecting: Boolean get() = gate != null && ownerActive()
    val samplePeriodNs: Long get() = gate?.period ?: Long.MAX_VALUE
    internal val captureIdentity: String? get() = capture?.id

    fun enabled(role: String, session: Long, kind: DiagnosticKind): Boolean {
        val current = gate ?: return false
        return current.collecting && ownerActive() &&
            current.role == role && current.session == session && kind.group in current.flags
    }

    fun senderAudioRead(session: Long, bytes: Int) {
        val c = gate ?: return
        if (c.role != "sender" || c.session != session || !c.collecting || !ownerActive()) return
        if (c.liveOwner?.get() != true || c.liveClockInvalid || c.liveLeaseExpired || clock() >= c.expires) return
        c.liveSenderAudio?.record(bytes)
    }

    internal fun audioTiming(session: Long): DiagnosticAudioTiming? {
        val current = gate ?: return null
        val timing = current.audioTiming ?: return null
        if (!current.collecting || current.role != "receiver" || current.session != session ||
            !ownerActive() || clock() >= current.expires) return null
        return timing
    }

    internal fun audioOwnerTiming(session: Long): DiagnosticAudioTiming? {
        val current = gate ?: return null
        if (!current.collecting || current.role != "receiver" || current.session != session ||
            proxyOwner?.get() != true) return null
        return current.audioTiming?.takeIf { it.ownerEnabled }
    }

    internal fun audioPressure(id: String): DiagnosticAudioTiming.Pressure? {
        val current = capture ?: return null
        if (current.id != id) return null
        return current.audioTiming?.firstPressure()
    }

    fun operation(role: String, session: Long, kind: DiagnosticKind): Long {
        if (!enabled(role, session, kind) && !TelemetryRegistry.has(role, session)) return 0
        return operations.incrementAndGet()
    }

    internal fun transportOperations(role: String, session: Long, includeAudio: Boolean): TransportOperationIds =
        TransportOperationIds(
            if (includeAudio) operation(role, session, DiagnosticKind.AUDIO_TRANSPORT) else 0,
            operation(role, session, DiagnosticKind.TRANSPORT_HEALTH)
        )

    fun videoConfigured(role: String, session: Long, generation: Int, metadata: DiagnosticVideoConfiguration) {
        val c = gate ?: return
        if (!enabled(role, session, DiagnosticKind.VIDEO_PROGRESS) || generation <= 0) return
        if (!advanceVideoGeneration(c, generation, clock())) return
        observe(role, session, DiagnosticKind.VIDEO_PROGRESS, DiagnosticStage.CONFIG, 1, generation, metadata = metadata)
    }

    internal fun videoTiming(session: Long, generation: Int): DiagnosticVideoTiming? {
        if (!supportsVideoTiming()) return null
        val c = gate ?: return null
        if ("video.timing" !in c.flags || !enabled("receiver", session, DiagnosticKind.VIDEO_PROGRESS) || generation <= 0 ||
            clock() >= c.expires || !advanceVideoGeneration(c, generation, clock())) return null
        repeat(4) {
            if (gate !== c || c.videoGeneration.get() != generation.toLong()) return null
            val old = c.videoTiming.get()
            if (old?.generation == generation) return old
            if (old != null && old.generation > generation) return null
            val next = DiagnosticVideoTiming(generation)
            // Reserve before retiring the old tracker so END cannot pass its final snapshot.
            val ticket = old?.let { reserve(c, clock(), false, maxAttempts = 4) ?: return null }
            beforeVideoTimingSwap?.invoke()
            val replaced = c.videoTiming.compareAndSet(old, next)
            val retired = if (replaced) old?.retire() else null
            if (replaced) {
                afterVideoTimingReplacement?.invoke()
            }
            if (old != null) {
                val ns = clock()
                val event = if (replaced) videoTimingObservation(c, old, ns, true, DiagnosticStage.RESET, retired)
                else observation(ns, DiagnosticKind.VIDEO_PROGRESS, DiagnosticStage.SAMPLE, c.role, c.session ?: 0,
                    1, old.generation, 0, -1, -1, -1, -1, -1, DiagnosticReason.STALE,
                    DiagnosticPoint.UNSPECIFIED, null)
                publish(c, checkNotNull(ticket), event)
            }
            if (replaced) {
                if (gate !== c || !c.collecting || c.videoGeneration.get() != generation.toLong()) {
                    next.retire()
                    c.videoTiming.compareAndSet(next, null)
                    return null
                }
                return next
            }
        }
        c.videoTimingContention.incrementAndGet()
        return null
    }

    private fun submitVideoTiming(c: Capture, timing: DiagnosticVideoTiming, ns: Long,
                                  final: Boolean, stage: DiagnosticStage = DiagnosticStage.SAMPLE,
                                  priority: Boolean = false) {
        submit(c, videoTimingObservation(c, timing, ns, final, stage), priority, finalSummary = priority)
    }

    private fun videoTimingObservation(c: Capture, timing: DiagnosticVideoTiming, ns: Long,
                                       final: Boolean, stage: DiagnosticStage,
                                       deferred: DiagnosticMetadata? = null) =
        observation(ns, DiagnosticKind.VIDEO_PROGRESS, stage, c.role, c.session ?: 0,
            1, timing.generation, 0, -1, -1, -1, -1, -1, DiagnosticReason.NONE,
            DiagnosticPoint.UNSPECIFIED, deferred ?: timing.snapshot(final))

    private fun advanceVideoGeneration(c: Capture, generation: Int, ns: Long): Boolean {
        repeat(4) {
            val latest = c.videoGeneration.get()
            if (generation < latest) { c.staleVideoUpdates.incrementAndGet(); return false }
            if (generation.toLong() == latest || c.videoGeneration.compareAndSet(latest, generation.toLong())) return true
        }
        drop(c, Drop.ROUTINE_CAPACITY, ns)
        return false
    }

    fun video(
        role: String, session: Long, generation: Int, stage: DiagnosticVideoStage, pts: Long,
        bytes: Long = -1, count: Long = 1, keyFrame: Boolean? = null,
        reason: DiagnosticReason = DiagnosticReason.NONE, sourceAtNs: Long? = null,
        delayUs: Long? = null, heldNs: Long? = null, releaseCallNs: Long? = null
    ) {
        TelemetryRegistry.video(role, session, generation, stage, pts, bytes)
        val c = gate ?: return
        if (c.liveSummary) {
            c.liveVideoProducers.incrementAndGet()
            try {
                val before = c.liveClockLast
                val now = clock()
                if (gate === c && c.collecting && ownerActive() && c.role == role &&
                    c.session == session) {
                    if (liveQueueAgeNs(now, before) == null || liveQueueAgeNs(now, c.started) == null) {
                        c.liveClockInvalidAt = now
                        c.liveClockInvalid = true
                    } else if (now >= c.expires) {
                        c.liveLeaseExpired = true
                    } else if (!c.liveClockInvalid && !c.liveLeaseExpired) {
                        c.liveVideo?.record(generation, stage, count)
                    }
                }
            } finally {
                c.liveVideoProducers.decrementAndGet()
            }
            if ("video.progress" !in c.flags) return
        }
        if (!enabled(role, session, DiagnosticKind.VIDEO_PROGRESS) || generation <= 0 || count <= 0) return
        val ns = clock()
        if (ns >= c.expires) { drop(c, Drop.EXPIRED, ns); return }
        if (stage != DiagnosticVideoStage.ENCODED && !advanceVideoGeneration(c, generation, ns)) return
        val slot = stage.ordinal
        // Bounded contention: diagnostics must never delay a media producer.
        repeat(4) {
            val old = c.video.get(slot)
            if (old != null && old.generation > generation) {
                c.staleVideoUpdates.incrementAndGet()
                return
            }
            val previous = old?.takeIf { it.generation == generation }
            val interval = previous?.let { nonNegativeDifference(ns, it.lastAtNs) }
            val sourceInterval = if (stage == DiagnosticVideoStage.RENDERED && sourceAtNs != null &&
                previous?.sourceAtNs != null) nonNegativeDifference(sourceAtNs, previous.sourceAtNs) else null
            val next = DiagnosticVideoProgress(generation, stage,
                (previous?.count ?: 0) + count,
                if (bytes >= 0) (previous?.bytes ?: 0).coerceAtLeast(0) + bytes else previous?.bytes ?: -1,
                if (keyFrame != null) (previous?.keyFrames ?: 0).coerceAtLeast(0) + if (keyFrame) count else 0
                    else previous?.keyFrames ?: -1,
                previous?.firstPtsUs ?: pts, pts, previous?.firstAtNs ?: ns, ns, sourceAtNs,
                maxOf(previous?.maxPtsGapUs ?: 0, if (previous != null && pts >= 0 && previous.lastPtsUs >= 0)
                    nonNegativeDifference(pts, previous.lastPtsUs) ?: 0 else 0),
                maxOf(previous?.maxObservationGapNs ?: 0, interval ?: 0),
                reason,
                (previous?.stale ?: 0) + if (reason == DiagnosticReason.STALE) count else 0,
                (previous?.capacity ?: 0) + if (reason == DiagnosticReason.CAPACITY) count else 0,
                (previous?.pressure ?: 0) + if (reason == DiagnosticReason.PRESSURE) count else 0,
                (previous?.sourcePending ?: 0) + if (reason == DiagnosticReason.SOURCE_PENDING) count else 0,
                (previous?.stopped ?: 0) + if (reason == DiagnosticReason.STOPPED) count else 0,
                (previous?.replaced ?: 0) + if (reason == DiagnosticReason.REPLACED) count else 0,
                (previous?.intervalCount ?: 0) + if (interval != null) 1 else 0,
                (previous?.longIntervals ?: 0) + if (interval != null && interval >= VIDEO_LONG_INTERVAL_NS) 1 else 0,
                (previous?.sourceIntervalCount ?: 0) + if (sourceInterval != null) 1 else 0,
                maxOf(previous?.maxSourceIntervalNs ?: 0, sourceInterval ?: 0),
                (previous?.sourceRegressions ?: 0) + if (stage == DiagnosticVideoStage.RENDERED &&
                    sourceAtNs != null && previous?.sourceAtNs != null && sourceAtNs < previous.sourceAtNs) 1 else 0,
                (previous?.scheduledCount ?: 0) + if (delayUs != null) 1 else 0,
                (previous?.lateSchedules ?: 0) + if (delayUs != null && delayUs < 0) 1 else 0,
                if (delayUs == null) previous?.minDelayUs else minOf(previous?.minDelayUs ?: delayUs, delayUs),
                if (delayUs == null) previous?.maxDelayUs else maxOf(previous?.maxDelayUs ?: delayUs, delayUs),
                (previous?.holdSamples ?: 0) + if (heldNs != null && heldNs >= 0) 1 else 0,
                maxOf(previous?.maxHoldNs ?: 0, heldNs?.coerceAtLeast(0) ?: 0),
                (previous?.releaseCallSamples ?: 0) + if (releaseCallNs != null && releaseCallNs >= 0) 1 else 0,
                maxOf(previous?.maxReleaseCallNs ?: 0, releaseCallNs?.coerceAtLeast(0) ?: 0))
            if (c.video.compareAndSet(slot, old, next)) {
                if (old != null && previous == null) submitVideo(c, old, ns, DiagnosticStage.RESET)
                if (role == "receiver" && (stage == DiagnosticVideoStage.DECODED ||
                        stage == DiagnosticVideoStage.RELEASED || stage == DiagnosticVideoStage.RENDERED ||
                        stage == DiagnosticVideoStage.SKIPPED) &&
                    (interval != null && interval >= VIDEO_LONG_INTERVAL_NS ||
                        sourceInterval != null && sourceInterval >= VIDEO_LONG_INTERVAL_NS ||
                        stage == DiagnosticVideoStage.RENDERED && sourceAtNs != null &&
                            previous?.sourceAtNs != null && sourceAtNs < previous.sourceAtNs ||
                        delayUs != null && delayUs <= VIDEO_LATE_DELAY_US ||
                        heldNs != null && heldNs >= VIDEO_LONG_INTERVAL_NS ||
                        releaseCallNs != null && releaseCallNs >= SLOW_OPERATION_NS ||
                        stage == DiagnosticVideoStage.SKIPPED)) {
                    val candidate = reserveVideoTrace(c, ns)
                    if (candidate != null && candidate < VIDEO_TRACE_LIMIT) {
                        val metadata = DiagnosticVideoAnomaly(stage, previous?.lastAtNs, ns, sourceAtNs,
                            if (stage == DiagnosticVideoStage.RENDERED) previous?.sourceAtNs else null,
                            delayUs, heldNs, releaseCallNs, reason)
                        submit(c, observation(ns, DiagnosticKind.VIDEO_PROGRESS, DiagnosticStage.SAMPLE, role, session,
                            1, generation, 0, pts, -1, 1, bytes, -1, reason, DiagnosticPoint.UNSPECIFIED, metadata), false)
                    }
                }
                return
            }
        }
        drop(c, Drop.ROUTINE_CAPACITY, ns)
    }

    private fun nonNegativeDifference(now: Long, before: Long): Long? {
        if (now < before) return null
        return try { Math.subtractExact(now, before) } catch (_: ArithmeticException) { Long.MAX_VALUE }
    }

    private fun reserveVideoTrace(c: Capture, ns: Long): Long? {
        repeat(4) {
            val count = c.videoTraceCandidates.get()
            if (count == Long.MAX_VALUE || c.videoTraceCandidates.compareAndSet(count, count + 1)) return count
        }
        drop(c, Drop.ROUTINE_CAPACITY, ns)
        return null
    }

    private fun submitVideo(c: Capture, value: DiagnosticVideoProgress, ns: Long,
                            stage: DiagnosticStage = DiagnosticStage.SAMPLE, priority: Boolean = false) {
        val metadata = value.copy(traceCandidates = c.videoTraceCandidates.get(),
            retired = value.videoStage != DiagnosticVideoStage.ENCODED &&
                value.generation < c.videoGeneration.get())
        val event = observation(ns, DiagnosticKind.VIDEO_PROGRESS, stage, c.role, c.session ?: 0,
            1, value.generation, 0, value.lastPtsUs, -1, value.count, value.bytes, -1,
            value.reason, DiagnosticPoint.UNSPECIFIED, metadata)
        submit(c, event, priority, finalSummary = priority)
    }

    private fun sampleVideo(c: Capture, now: Long, priority: Boolean = false) {
        for (i in 0 until c.video.length()) c.video.get(i)?.let { submitVideo(c, it, now, priority = priority) }
        c.videoTiming.get()?.let { submitVideoTiming(c, it, now, priority, priority = priority) }
    }

    private fun sampleAudioTiming(c: Capture, now: Long, maxBatches: Int) {
        val timing = c.audioTiming ?: return
        repeat(maxBatches) {
            val entries = timing.drain(8)
            if (entries.isEmpty()) return
            val events = JSONArray()
            entries.forEach { entry ->
                events.put(JSONArray().put(entry.sequence.toString()).put(entry.monoNs.toString())
                    .put(entry.generation).put(entry.packetId.toString()).put(entry.type)
                    .put(entry.value1.toString()).put(entry.value2.toString()))
            }
            val data = audioTimingCounters(c, timing)
                .put("schema", if (entries.any { it.type >= DiagnosticAudioTiming.OWNER_BEGIN }) "audio_timing_v4"
                    else if (entries.any { it.type >= DiagnosticAudioTiming.QUEUE_DETAIL ||
                        it.type in DiagnosticAudioTiming.WORK_BEGIN..DiagnosticAudioTiming.WORK_FAILED &&
                        it.value1 > DiagnosticAudioTiming.STARTUP_SUBMISSION }) "audio_timing_v3"
                    else if (entries.any { it.type >= DiagnosticAudioTiming.WORK_BEGIN }) "audio_timing_v2"
                    else "audio_timing_v1").put("events", events)
            val event = Observation(0, now, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.SAMPLE,
                c.role, c.session ?: 0, 0, 0, 0, -1, -1, -1, -1, -1, DiagnosticReason.NONE,
                DiagnosticPoint.UNSPECIFIED, null, controlKind = "AUDIO_TIMING", controlData = data)
            if (!submit(c, event, false)) c.audioBatchDropped += entries.size
        }
    }

    private fun audioTimingCounters(c: Capture, timing: DiagnosticAudioTiming): JSONObject {
        // A producer reserves its attempt before counting loss. Read loss first so
        // even producers still finishing after close cannot exceed this upper bound.
        val dropped = timing.dropped()
        val droppedBeforeSequence = timing.droppedBeforeSequence()
        val batchDropped = c.audioBatchDropped
        val attempted = timing.attempted()
        afterAudioTimingAttemptedSnapshot?.invoke()
        return JSONObject().put("attempted", attempted.toString()).put("dropped", dropped.toString())
            .put("droppedBeforeSequence", droppedBeforeSequence.toString())
            .put("batchDropped", batchDropped.toString())
    }

    fun observe(
        role: String, session: Long, kind: DiagnosticKind, stage: DiagnosticStage,
        track: Int = 0, generation: Int = 0, operation: Long = 0, pts: Long = -1,
        endPts: Long = -1, count: Long = -1, bytes: Long = -1, cutoff: Long = -1,
        reason: DiagnosticReason = DiagnosticReason.NONE, point: DiagnosticPoint = DiagnosticPoint.UNSPECIFIED,
        metadata: DiagnosticMetadata? = null
    ) {
        TelemetryRegistry.observe(role, session, kind, stage, track, generation, operation, pts, bytes,
            cutoff, reason, point)
        val current = gate ?: return
        if (!ownerActive()) return
        if (!current.collecting || current.role != role || current.session != session || kind.group !in current.flags) return
        if (operation > 0 && operation <= current.operationFloor) return
        if (operation == 0L && point != DiagnosticPoint.UNSPECIFIED && point != DiagnosticPoint.QUEUE &&
            point != DiagnosticPoint.RECOVERY &&
            (stage == DiagnosticStage.BEGIN || stage == DiagnosticStage.COMPLETE || stage == DiagnosticStage.FAILED)) return

        val ns = clock()
        if (ns >= current.expires) {
            drop(current, Drop.EXPIRED, ns)
            return
        }

        if (operation > 0 && (stage == DiagnosticStage.BEGIN || stage == DiagnosticStage.COMPLETE ||
                stage == DiagnosticStage.FAILED)) {
            operationObservation(current, ns, kind, stage, track, generation, operation, bytes, point, reason,
                role, session, pts, endPts, count, cutoff, metadata)
            return
        }
        if (operation == 0L && metadata == null && !isCritical(kind, stage) &&
            (stage == DiagnosticStage.BEGIN || stage == DiagnosticStage.COMPLETE || stage == DiagnosticStage.SAMPLE)) {
            addMetric(current, kind, point, 2, 1)
            if (bytes > 0) addMetric(current, kind, point, 3, bytes)
            if (count > 0) addMetric(current, kind, point, 4, count)
            return
        }
        submit(current, observation(ns, kind, stage, role, session, track, generation, operation, pts,
            endPts, count, bytes, cutoff, reason, point, metadata), isCritical(kind, stage))
    }

    internal class ReceiverQueueToken internal constructor(internal val capture: Capture)
    internal fun receiverQueueToken(session: Long): ReceiverQueueToken? {
        val current = gate ?: return null
        if (!current.collecting || current.role != "receiver" || current.session != session ||
            DiagnosticKind.AUDIO_QUEUE.group !in current.flags || !ownerActive()) return null
        return ReceiverQueueToken(current)
    }
    internal fun receiverQueueFenced(token: ReceiverQueueToken, atNs: Long) =
        drop(token.capture, Drop.CLOSED_CAPTURE, atNs)

    internal fun receiverQueue(session: Long, generation: Int, stage: DiagnosticStage,
                               pts: Long, endPts: Long, count: Int, bytes: Int,
                               maxPackets: Int, maxBytes: Int, oldestAtNs: Long?,
                               spanUs: Long, maxSpanUs: Long, ageAtNs: Long, sequence: Long = 0,
                               token: ReceiverQueueToken? = null,
                               telemetry: TelemetryRegistry.ReceiverQueueCapture? = null) {
        val reason = if (stage == DiagnosticStage.REJECTED) DiagnosticReason.CAPACITY else DiagnosticReason.NONE
        if (token != null && (gate !== token.capture || !ownerActive())) {
            drop(token.capture, Drop.CLOSED_CAPTURE, ageAtNs)
            telemetry?.lost()
            return
        }
        if (telemetry != null) telemetry.observation(stage, generation, ageAtNs, pts, bytes, reason, sequence)
        else if (token == null) TelemetryRegistry.receiverQueueObservation(
            session, stage, generation, pts, bytes, reason, ageAtNs, sequence)
        val current = gate ?: return
        if (!ownerActive() || !current.collecting || current.role != "receiver" ||
            current.session != session || DiagnosticKind.AUDIO_QUEUE.group !in current.flags) return
        val ns = clock()
        if (ns >= current.expires) {
            drop(current, Drop.EXPIRED, ns)
            return
        }
        val metadata = ReceiverQueueMetadata(count, maxPackets, bytes, maxBytes,
            oldestAtNs, ageAtNs, spanUs, maxSpanUs)
        submit(current, observation(if (token == null) ns else ageAtNs,
            DiagnosticKind.AUDIO_QUEUE, stage, "receiver", session, 2,
            generation, 0, pts, endPts, count.toLong(), bytes.toLong(), -1, reason,
            DiagnosticPoint.QUEUE, metadata), isCritical(DiagnosticKind.AUDIO_QUEUE, stage),
            maxAttempts = 8)
    }

    internal fun audioStartDecision(session: Long, generation: Int, operation: Long,
                                    decision: org.screencopy.receiver.media.AudioStartDecision) {
        if (!enabled("receiver", session, DiagnosticKind.AUDIO_OUTPUT)) return
        observe("receiver", session, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.SAMPLE,
            2, generation, operation, pts = decision.targetUs, point = DiagnosticPoint.AUDIO_START_WAIT,
            metadata = DiagnosticAudioStartDecision(decision))
    }

    internal fun audioClockObservation(session: Long, generation: Int,
                                       observation: org.screencopy.receiver.media.AudioClockObservation) {
        val current = gate ?: return
        if (!enabled("receiver", session, DiagnosticKind.AUDIO_OUTPUT)) return
        val now = clock()
        var admitted = false
        for (attempt in 0 until 4) {
            val last = current.audioClockObservationAt.get()
            if (last != Long.MIN_VALUE && now >= last && now - last < 250_000_000L) return
            if (current.audioClockObservationAt.compareAndSet(last, now)) {
                admitted = true
                break
            }
        }
        if (!admitted) { drop(current, Drop.ROUTINE_CAPACITY, now); return }
        observe("receiver", session, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.SAMPLE, 2, generation,
            pts = observation.sourcePtsUs, point = DiagnosticPoint.TIMING,
            metadata = DiagnosticAudioClockObservation(observation))
    }

    private fun operationObservation(
        c: Capture, ns: Long, kind: DiagnosticKind, stage: DiagnosticStage, track: Int, generation: Int,
        operation: Long, bytes: Long, point: DiagnosticPoint, reason: DiagnosticReason, role: String,
        session: Long, pts: Long, endPts: Long, count: Long, cutoff: Long, metadata: DiagnosticMetadata?
    ) {
        val slot = (operation % c.inFlightIds.length()).toInt()
        if (stage == DiagnosticStage.BEGIN) {
            val claimed = c.inFlightIds.compareAndSet(slot, 0, -operation)
            if (claimed) {
                c.inFlightStartedNs.set(slot, ns)
                c.inFlightKinds.set(slot, kind.ordinal.toLong())
                c.inFlightPoints.set(slot, point.ordinal.toLong())
                c.inFlightTracks.set(slot, track.toLong())
                c.inFlightGenerations.set(slot, generation.toLong())
                c.inFlightPts.set(slot, pts)
                c.inFlightEndPts.set(slot, endPts)
                c.inFlightCounts.set(slot, count)
                c.inFlightBytes.set(slot, bytes)
                c.inFlightIds.set(slot, operation)
            } else {
                c.untrackedOperations.incrementAndGet()
            }
            addMetric(c, kind, point, 0, 1)
            return
        }

        var duration = -1L
        if (c.inFlightIds.get(slot) == operation) {
            val started = c.inFlightStartedNs.get(slot)
            duration = (ns - started).coerceAtLeast(0)
            if (!c.inFlightIds.compareAndSet(slot, operation, 0)) duration = -1L
        }
        if (duration < 0) c.untrackedOperations.incrementAndGet()
        addMetric(c, kind, point, 1, 1)
        if (bytes > 0) addMetric(c, kind, point, 3, bytes)
        if (count > 0) addMetric(c, kind, point, 4, count)
        if (duration >= 0) {
            val bucket = when {
                duration < 1_000_000L -> 5
                duration < 5_000_000L -> 6
                duration < SLOW_OPERATION_NS -> 7
                else -> 8
            }
            addMetric(c, kind, point, bucket, 1)
            if (duration >= SLOW_OPERATION_NS) {
                storeSlowExample(c, kind, point, operation, duration, track, generation, pts, endPts, count, bytes)
                addMetric(c, kind, point, 9, 1)
            }
            updateMax(c, kind, point, duration)
        }
        if (stage == DiagnosticStage.FAILED) {
            val event = observation(ns, kind, stage, role, session, track, generation, operation, pts,
                endPts, count, bytes, cutoff, reason, point, metadata).copyDuration(duration)
            submit(c, event, true)
        }
    }

    private fun Observation.copyDuration(value: Long) = Observation(
        seq, ns, kind, stage, role, session, track, generation, operation, pts, endPts, count, bytes,
        cutoff, reason, point, metadata, value, controlKind, controlData
    )

    private fun observation(
        ns: Long, kind: DiagnosticKind, stage: DiagnosticStage, role: String, session: Long,
        track: Int, generation: Int, operation: Long, pts: Long, endPts: Long, count: Long,
        bytes: Long, cutoff: Long, reason: DiagnosticReason, point: DiagnosticPoint,
        metadata: DiagnosticMetadata?
    ) = Observation(0, ns, kind, stage, role, session, track, generation, operation, pts, endPts,
        count, bytes, cutoff, reason, point, metadata)

    private fun isCritical(kind: DiagnosticKind, stage: DiagnosticStage) =
        kind == DiagnosticKind.SESSION || kind == DiagnosticKind.RECOVERY ||
            stage == DiagnosticStage.FAILED || stage == DiagnosticStage.REJECTED ||
            stage == DiagnosticStage.PRESSURE || stage == DiagnosticStage.EVICTED

    private fun metricIndex(kind: DiagnosticKind, point: DiagnosticPoint, field: Int): Int =
        (kind.ordinal * POINT_COUNT + point.ordinal) * METRIC_FIELDS + field

    private fun addMetric(c: Capture, kind: DiagnosticKind, point: DiagnosticPoint, field: Int, value: Long) {
        c.metrics.addAndGet(metricIndex(kind, point, field), value)
    }

    internal fun updateMax(c: Capture, kind: DiagnosticKind, point: DiagnosticPoint, duration: Long,
                           beforeCasForTest: (() -> Unit)? = null) {
        val index = metricIndex(kind, point, 10)
        if (duration < 0) { c.metrics.set(index, -1); return }
        repeat(4) {
            val previous = c.metrics.get(index)
            if (previous < 0 || duration <= previous) return
            beforeCasForTest?.invoke()
            if (c.metrics.compareAndSet(index, previous, duration)) return
        }
        c.metrics.set(index, -1)
    }

    private fun storeSlowExample(
        c: Capture, kind: DiagnosticKind, point: DiagnosticPoint, operation: Long,
        duration: Long, track: Int, generation: Int, pts: Long, endPts: Long, count: Long, bytes: Long
    ) {
        val index = kind.ordinal * POINT_COUNT + point.ordinal
        if (!c.slowExampleIds.compareAndSet(index, 0, -operation)) return
        c.slowExampleDurations.set(index, duration)
        c.slowExampleTracks.set(index, track.toLong())
        c.slowExampleGenerations.set(index, generation.toLong())
        c.slowExamplePts.set(index, pts)
        c.slowExampleEndPts.set(index, endPts)
        c.slowExampleCounts.set(index, count)
        c.slowExampleBytes.set(index, bytes)
        c.slowExampleIds.set(index, operation)
    }

    private data class SlowExample(
        val operation: Long, val duration: Long, val track: Int, val generation: Int,
        val pts: Long, val endPts: Long, val count: Long, val bytes: Long
    )

    private fun takeSlowExample(c: Capture, kind: DiagnosticKind, point: DiagnosticPoint): SlowExample? {
        val index = kind.ordinal * POINT_COUNT + point.ordinal
        val operation = c.slowExampleIds.get(index)
        if (operation <= 0) return null
        val value = SlowExample(operation, c.slowExampleDurations.get(index),
            c.slowExampleTracks.get(index).toInt(), c.slowExampleGenerations.get(index).toInt(),
            c.slowExamplePts.get(index), c.slowExampleEndPts.get(index),
            c.slowExampleCounts.get(index), c.slowExampleBytes.get(index))
        return if (c.slowExampleIds.compareAndSet(index, operation, 0)) value else null
    }

    private enum class Drop(val index: Int) {
        ROUTINE_CAPACITY(0), CRITICAL_CAPACITY(1), CLOSED_CAPTURE(2), EXPIRED(3), OVERSIZED_RECORD(4)
    }

    private fun drop(c: Capture, reason: Drop, ns: Long) {
        recordAdmissionDrop(c, reason.index, ns)
    }

    internal fun recordAdmissionDrop(c: Capture, index: Int, ns: Long, attempts: Int = 4,
                                     beforeCountCasForTest: (() -> Unit)? = null) {
        var firstUpdated = false
        for (attempt in 0 until attempts) {
            val first = c.dropFirstNs.get(index)
            if (first <= ns || c.dropFirstNs.compareAndSet(index, first, ns)) {
                firstUpdated = true
                break
            }
        }
        var lastUpdated = false
        for (attempt in 0 until attempts) {
            val last = c.dropLastNs.get(index)
            if (last >= ns || c.dropLastNs.compareAndSet(index, last, ns)) {
                lastUpdated = true
                break
            }
        }
        if (!firstUpdated || !lastUpdated) c.dropTimeUnknown.set(index, 1)
        repeat(attempts) {
            val before = c.dropCounts.get(index)
            if (before < 0) return
            val next = if (before == Long.MAX_VALUE) -1L else before + 1
            beforeCountCasForTest?.invoke()
            if (c.dropCounts.compareAndSet(index, before, next)) return
        }
        c.dropCounts.set(index, -1L)
    }

    private fun tail(c: Capture) = c.queueState.get() and Long.MAX_VALUE
    private fun submit(
        c: Capture, event: Observation, priority: Boolean,
        countDrop: Boolean = true, finalSummary: Boolean = false, maxAttempts: Int = 8
    ): Boolean {
        val ticket = reserve(c, event.ns, priority, countDrop, finalSummary, maxAttempts) ?: return false
        publish(c, ticket, event)
        return true
    }

    private fun reserve(
        c: Capture, ns: Long, priority: Boolean, countDrop: Boolean = true,
        finalSummary: Boolean = false, maxAttempts: Int = 8
    ): Long? {
        repeat(maxAttempts) {
            val state = c.queueState.get()
            if (state < 0) {
                if (countDrop) drop(c, Drop.CLOSED_CAPTURE, ns)
                return null
            }
            val next = state
            val outstanding = next - c.queueHead.get()
            val limit = when {
                finalSummary -> PENDING - 1
                priority -> NONTERMINAL_PRIORITY_LIMIT
                else -> PENDING - CRITICAL_RESERVED
            }
            if (outstanding >= limit || next >= Long.MAX_VALUE - 1) {
                if (countDrop) drop(c, if (priority) Drop.CRITICAL_CAPACITY else Drop.ROUTINE_CAPACITY, ns)
                return null
            }
            if (!c.queueState.compareAndSet(state, state + 1)) return@repeat
            afterSequenceReservation?.invoke()
            return next + 1
        }
        if (countDrop) drop(c, if (priority) Drop.CRITICAL_CAPACITY else Drop.ROUTINE_CAPACITY, ns)
        return null
    }

    private fun publish(c: Capture, ticket: Long, event: Observation) {
        event.seq = ticket
        c.queue.set(((ticket - 1) % PENDING).toInt(), event)
    }

    private fun submitFinal(c: Capture, event: Observation): Boolean {
        while (true) {
            val state = c.queueState.get()
            if (state < 0) return false
            val next = state
            val outstanding = next - c.queueHead.get()
            if (outstanding >= PENDING || next >= Long.MAX_VALUE - 1) {
                drop(c, Drop.CRITICAL_CAPACITY, event.ns)
                return false
            }
            val closed = Long.MIN_VALUE or (state + 1)
            if (!c.queueState.compareAndSet(state, closed)) continue
            event.seq = next + 1
            c.queue.set((next % PENDING).toInt(), event)
            return true
        }
    }

    private fun lifecycle(c: Capture, kind: String, data: JSONObject, terminal: Boolean = false,
                          retainFencedFinal: Boolean = false) {
        val observedNs = clock()
        val retainedFinal = terminal && retainFencedFinal && capture === c && !c.collecting
        if (c.liveSummary && ((!retainedFinal && (c.liveOwner?.get() != true || !ownerActive())) ||
                c.liveAdmissionDeadline?.let {
                    liveQueueAgeNs(observedNs, c.liveClockLast) == null || observedNs >= it
                } == true)) return
        val event = Observation(0, observedNs, DiagnosticKind.SESSION, DiagnosticStage.SAMPLE,
            c.role, c.session ?: 0, 0, 0, 0, -1, -1, -1, -1, -1, DiagnosticReason.NONE,
            DiagnosticPoint.UNSPECIFIED, null, controlKind = kind, controlData = data)
        if (terminal) submitFinal(c, event) else submit(c, event, true)
    }

    private fun buildInfo() = JSONObject().put("versionName", dev.redrain.cast.BuildConfig.VERSION_NAME)
        .put("versionCode", dev.redrain.cast.BuildConfig.VERSION_CODE)

    @Synchronized fun sessionStarted(role: String, session: Long) {
        if (sessions.put(role, session) == session) return
        val c = capture ?: return
        if (c.liveSummary && c.role == role && c.session == null) {
            val now = clock()
            val expires = try { Math.addExact(now, 60_000_000_000L) }
                catch (_: ArithmeticException) { Long.MIN_VALUE }
            val sampleAt = try { Math.addExact(now, c.period) }
                catch (_: ArithmeticException) { Long.MIN_VALUE }
            if (!c.collecting || !ownerActive() || now >= c.expires || now < c.started ||
                expires <= now || sampleAt <= now) {
                c.collecting = false
                capture = null
                proxyOwner = null
                return
            }
            c.session = session
            c.started = now
            c.liveClockLast = now
            c.liveAudioSourceStartNs = now
            c.aggregateAt = now
            c.sampleAt = sampleAt
            c.expires = expires
            gate = c
            observe(role, session, DiagnosticKind.SESSION, DiagnosticStage.STARTED)
            return
        }
        tick()
        if (c.liveSummary && c.collecting && c.role == role && c.session != session) {
            end(c.id, "session_ended")
            return
        }
        if (c.collecting && c.role == role && c.session == null) {
            gate = null
            c.session = session
            lifecycle(c, "SESSION_BOUND", buildInfo())
            gate = c
        }
        observe(role, session, DiagnosticKind.SESSION, DiagnosticStage.STARTED)
    }

    @Synchronized internal fun claimNextSender(id: String, session: Long): Boolean {
        if (session <= 0) return false
        tick()
        val c = capture ?: return false
        if (!consent || c.id != id || c.role != "sender" || c.session != null || !c.collecting ||
            sessions["sender"] == session) return false
        sessionStarted("sender", session)
        return c.session == session && gate === c && c.collecting
    }

    @Synchronized internal fun pairedSenderActive(id: String, session: Long): Boolean {
        tick()
        val c = capture ?: return false
        return consent && c.id == id && c.role == "sender" && c.session == session &&
            c.collecting && gate === c && ownerActive()
    }

    @Synchronized fun sessionEnded(role: String, session: Long) = sessionEnded(role, session, false)

    private fun sessionEnded(role: String, session: Long, retainFencedFinal: Boolean) {
        try {
            liveReservation?.takeIf { it.role == role && it.session == session }?.let { liveReservation = null }
            val c = capture
            if (c != null && c.collecting && c.role == role && c.session == session) {
                val owner = c.liveOwner
                if (role == "receiver" && c.liveSummary && owner != null) {
                    owner.set(false)
                    retireLiveCapture(c.id, owner)
                } else end(c.id, "session_ended", retainFencedFinal || c.deferredSenderEnd.get() != null)
            }
        } finally {
            sessions.remove(role, session)
        }
    }

    /**
     * The owner supplies a receiver-local absolute deadline derived when its
     * offer was received, rather than restarting the lease at admission.
     */
    @Synchronized internal fun startAdmittedReceiver(
        session: Long, flags: Set<String>, expiresNs: Long, periodMs: Int, owner: AtomicBoolean
    ): JSONObject {
        if (dev.redrain.cast.BuildConfig.DEBUG && dev.redrain.cast.BuildConfig.VIRTUAL_AUDIO_EXPERIMENT)
            throw DiagnosticError("UNSUPPORTED_FLAG")
        tick()
        checkCaptureAvailable()
        if (!owner.get()) throw DiagnosticError("SESSION_ENDED")
        if (session <= 0 || delegatedSession != null || sessions.containsKey("receiver"))
            throw DiagnosticError("SESSION_NOT_FOUND")
        if (flags.isEmpty() || flags.any { it !in capabilities.getValue("receiver") } ||
            "video.timing" in flags && !supportsVideoTiming())
            throw DiagnosticError("UNSUPPORTED_FLAG")
        if ("video.timing" in flags && "video.progress" !in flags ||
            "audio.timing.work" in flags && "audio.timing" !in flags ||
            "audio.timing.detail" in flags && "audio.timing.work" !in flags ||
            "audio.timing.owner" in flags && "audio.timing.detail" !in flags || periodMs !in 100..5000)
            throw DiagnosticError("INVALID_ARGUMENT")
        val now = clock()
        val remaining = try { Math.subtractExact(expiresNs, now) }
            catch (_: ArithmeticException) { throw DiagnosticError("INVALID_ARGUMENT") }
        if (remaining <= 0 || remaining > 180_000_000_000L)
            throw DiagnosticError("INVALID_ARGUMENT")
        val c = Capture(UUID.randomUUID().toString(), "receiver", session, flags.toSet(), now,
            expiresNs, periodMs * 1_000_000L, operations.get(), DiagnosticProxyIntake.BOOTSTRAP_BYTES)
        c.audioTiming?.bindOwnerGate(owner)
        sessions["receiver"] = session
        proxyOwner = owner
        capture = c
        lifecycle(c, "CAPTURE_STARTED", JSONObject())
        lifecycle(c, "SESSION_BOUND", buildInfo())
        gate = c
        observe("receiver", session, DiagnosticKind.SESSION, DiagnosticStage.STARTED)
        return JSONObject().put("captureId", c.id).put("clockId", clockId)
            .put("startedNs", "$now").put("expiresNs", "$expiresNs")
    }

    @Synchronized internal fun finishAdmittedReceiver(id: String, reason: String): JSONObject {
        val owner = proxyOwner ?: throw DiagnosticError("CAPTURE_NOT_FOUND")
        requireCapture(id)
        owner.set(false)
        return end(id, reason)
    }

    @Synchronized internal fun shortenAdmittedReceiver(id: String, remainingMs: Int, receivedNs: Long): Long {
        val owner = proxyOwner ?: throw DiagnosticError("CAPTURE_NOT_FOUND")
        val c = requireCapture(id)
        if (remainingMs !in 1..180_000) throw DiagnosticError("INVALID_ARGUMENT")
        val now = clock()
        if (!owner.get() || !c.collecting) throw DiagnosticError("SESSION_ENDED")
        if (now >= c.expires) {
            end(id, "lease_expired")
            throw DiagnosticError("SESSION_ENDED")
        }
        val offered = try { Math.addExact(receivedNs, remainingMs * 1_000_000L) }
            catch (_: ArithmeticException) { throw DiagnosticError("INVALID_ARGUMENT") }
        c.expires = minOf(c.expires, offered)
        c.audioTiming?.shortenDeadline(c.expires)
        if (now >= c.expires) {
            end(id, "lease_expired")
            throw DiagnosticError("SESSION_ENDED")
        }
        return c.expires
    }

    @Synchronized internal fun discardAdmittedReceiver(id: String) {
        val c = requireCapture(id)
        if (proxyOwner == null) throw DiagnosticError("CAPTURE_NOT_FOUND")
        if (c.collecting) throw DiagnosticError("CAPTURE_ACTIVE")
        sessions.remove("receiver", c.session)
        capture = null
        proxyOwner = null
    }

    @Synchronized fun start(role: String, session: Long?, flags: Set<String>, durationMs: Int, periodMs: Int): JSONObject {
        if (role == "receiver" && dev.redrain.cast.BuildConfig.DEBUG && dev.redrain.cast.BuildConfig.VIRTUAL_AUDIO_EXPERIMENT)
            throw DiagnosticError("UNSUPPORTED_FLAG")
        if (!consent) throw DiagnosticError("PERMISSION_REQUIRED")
        delegatedSession?.let {
            if (role != "receiver" || session != it) throw DiagnosticError("SCOPE_MISMATCH")
            if (!delegatedActive || delegatedOwner?.invoke() == false) throw DiagnosticError("SESSION_ENDED")
        }
        tick()
        checkCaptureAvailable()
        if (role !in capabilities || flags.isEmpty() || flags.any { it !in capabilities.getValue(role) } ||
            "video.timing" in flags && !supportsVideoTiming())
            throw DiagnosticError("UNSUPPORTED_FLAG")
        if ("video.timing" in flags && "video.progress" !in flags) throw DiagnosticError("INVALID_ARGUMENT")
        if ("audio.timing.work" in flags && "audio.timing" !in flags) throw DiagnosticError("INVALID_ARGUMENT")
        if ("audio.timing.detail" in flags && "audio.timing.work" !in flags) throw DiagnosticError("INVALID_ARGUMENT")
        if ("audio.timing.owner" in flags) throw DiagnosticError("UNSUPPORTED_FLAG")
        if (durationMs !in 1000..180000 || periodMs !in 100..5000) throw DiagnosticError("INVALID_ARGUMENT")
        if (session != null && sessions[role] != session) throw DiagnosticError("SESSION_NOT_FOUND")
        val now = clock()
        val c = Capture(UUID.randomUUID().toString(), role, session, flags.toSet(), now,
            now + durationMs * 1_000_000L, periodMs * 1_000_000L, operations.get())
        capture = c
        lifecycle(c, "CAPTURE_STARTED", JSONObject())
        if (session != null) lifecycle(c, "SESSION_BOUND", buildInfo())
        gate = c
        return limits().put("maxRecordBytes", if ("video.timing" in flags) MAX_VIDEO_TIMING_RECORD_BYTES else MAX_RECORD_BYTES)
            .put("captureId", c.id).put("startedNs", "$now").put("expiresNs", "${c.expires}")
    }

    @Synchronized internal fun startPairedSender(flags: Set<String>, durationMs: Int, periodMs: Int): JSONObject {
        val result = start("sender", null, flags, durationMs, periodMs)
        checkNotNull(capture).pairRetentionHeld = true
        return result
    }

    @Synchronized internal fun startLiveSummary(
        role: String, session: Long, leaseMs: Int, owner: AtomicBoolean,
        audioProvider: (() -> AudioPlayer?)? = null
    ): JSONObject = startLiveSummaryWithAudioSource(role, session, leaseMs, owner,
        audioProvider?.let { provider -> { provider()?.let(::PlayerLiveAudioSource) } })

    /** The provider must be a nonblocking current-worker lookup with no retired-worker ABA. */
    @Synchronized internal fun startLiveSummaryWithAudioSource(
        role: String, session: Long, leaseMs: Int, owner: AtomicBoolean,
        audioProvider: (() -> LiveAudioSource?)?
    ): JSONObject = allocateLiveSummary(role, session, leaseMs, owner, audioProvider,
        UUID.randomUUID().toString(), null)

    private fun allocateLiveSummary(
        role: String, session: Long, leaseMs: Int, owner: AtomicBoolean,
        audioProvider: (() -> LiveAudioSource?)?, captureId: String, committedNs: Long?,
        independentConsent: Boolean = false, initialLeaseDeadlineNs: Long? = null,
        diagnosticFlags: Set<String> = emptySet()
    ): JSONObject {
        if (role == "sender" && !consent && !independentConsent) throw DiagnosticError("PERMISSION_REQUIRED")
        tick()
        checkCaptureAvailable()
        if (role !in capabilities || session <= 0 || sessions[role] != session || !owner.get())
            throw DiagnosticError("SESSION_NOT_FOUND")
        if (diagnosticFlags.any { it !in capabilities.getValue(role) } ||
            "video.timing" in diagnosticFlags && !supportsVideoTiming())
            throw DiagnosticError("UNSUPPORTED_FLAG")
        if (delegatedSession != null) throw DiagnosticError("SCOPE_MISMATCH")
        if (role != "receiver" && audioProvider != null) throw DiagnosticError("INVALID_ARGUMENT")
        if (leaseMs != 60_000) throw DiagnosticError("INVALID_ARGUMENT")
        val observed = clock()
        val now = committedNs ?: observed
        if (liveQueueAgeNs(observed, now) == null) throw DiagnosticError("STATE_UNAVAILABLE")
        val expires = initialLeaseDeadlineNs ?: try { Math.addExact(now, leaseMs * 1_000_000L) }
            catch (_: ArithmeticException) { throw DiagnosticError("INVALID_ARGUMENT") }
        if (liveQueueAgeNs(expires, now)?.let { it in 1..60_000_000_000L } != true ||
            observed >= expires) throw DiagnosticError("STATE_UNAVAILABLE")
        val c = Capture(captureId, role, session, diagnosticFlags, now, expires,
            5_000_000_000L, operations.get(), liveSummary = true, liveClock = clock,
            liveAudioProvider = audioProvider, liveOwner = owner)
        c.audioTiming?.bindOwnerGate(owner)
        proxyOwner = owner
        capture = c
        gate = c
        primeLiveAudio(c, now)
        if (liveExpired(c, c.liveClockLast)) {
            end(c.id, "lease_expired")
            throw DiagnosticError("SESSION_ENDED")
        }
        return JSONObject().put("captureId", c.id).put("clockId", clockId)
            .put("startedNs", "$now").put("expiresNs", "$expires")
    }

    @Synchronized internal fun renewLiveSummary(id: String, leaseMs: Int): Long {
        val c = requireCapture(id)
        if (!c.liveSummary || leaseMs != 60_000) throw DiagnosticError("INVALID_ARGUMENT")
        val now = liveNow(c)
        if (!c.collecting || !liveAudioOwnerValid(c) || liveExpired(c, now)) {
            if (c.collecting) end(id, when {
                liveExpired(c, now) -> "lease_expired"
                !ownerActive() -> "owner_revoked"
                else -> "session_ended"
            })
            throw DiagnosticError("SESSION_ENDED")
        }
        if (c.liveAudioStop != null) throw DiagnosticError("SESSION_ENDED")

        c.expires = try { Math.addExact(now, leaseMs * 1_000_000L) }
            catch (_: ArithmeticException) {
                c.liveClockInvalidAt = now
                c.liveClockInvalid = true
                end(id, "lease_expired")
                throw DiagnosticError("SESSION_ENDED")
            }
        c.audioTiming?.renewDeadline(c.expires)
        return c.expires
    }

    /** Shares the collector's single commit-clock sample, including a draining capture. */
    @Synchronized internal fun commitLiveLease(id: String, committedNs: Long) {
        val c = requireCapture(id)
        if (!c.liveSummary || !liveAudioOwnerValid(c) ||
            liveQueueAgeNs(committedNs, c.liveClockLast) == null || committedNs >= c.expires)
            throw DiagnosticError("STATE_UNAVAILABLE")
        c.expires = try { Math.addExact(committedNs, 60_000_000_000L) }
        catch (_: ArithmeticException) { throw DiagnosticError("STATE_UNAVAILABLE") }
        c.audioTiming?.renewDeadline(c.expires)
        c.liveClockLast = committedNs
    }

    /** Exact-owner retirement; never clears a legacy capture or a successor. */
    @Synchronized internal fun retireLiveCapture(id: String, owner: AtomicBoolean) {
        val c = capture ?: return
        if (!c.liveSummary || c.id != id || c.liveOwner !== owner) return
        if (senderPrearm?.first == id) senderPrearm = null
        gate = null
        c.collecting = false
        c.audioTiming?.close()
        c.queueState.getAndUpdate { it or Long.MIN_VALUE }
        capture = null
        if (proxyOwner === owner) proxyOwner = null
    }

    internal fun liveCaptureCurrent(id: String, owner: AtomicBoolean): Boolean {
        val c = capture ?: return false
        if (!c.liveSummary || c.id != id || c.liveOwner !== owner || !owner.get()) return false
        if (!c.collecting)
            return c.reason == "session_ended" && c.queueState.get() < 0 &&
                sessions[c.role]?.let { it == c.session } != false && capture === c && owner.get()
        if (gate !== c ||
            !owner.get() || sessions[c.role] != c.session || c.liveClockInvalid || c.liveLeaseExpired) return false
        val now = clock()
        return now < c.expires && liveQueueAgeNs(now, c.liveClockLast) != null &&
            gate === c && owner.get()
    }

    internal fun liveCaptureEnded(id: String, owner: AtomicBoolean): Boolean =
        capture?.let { it.id == id && it.liveOwner === owner && !it.collecting &&
            it.reason == "session_ended" && it.queueState.get() < 0 } == true

    @Synchronized internal fun finishLiveReceiverTail(id: String, owner: AtomicBoolean, session: Long) {
        val c = capture ?: throw DiagnosticError("SESSION_ENDED")
        if (!c.liveSummary || c.role != "receiver" || c.id != id || c.session != session ||
            c.liveOwner !== owner || !owner.get() || sessions["receiver"] != session)
            throw DiagnosticError("SESSION_ENDED")
        if (c.collecting) end(id, "session_ended")
        sessions.remove("receiver", session)
    }

    internal fun liveSenderCollecting(session: Long): Boolean =
        gate?.let { it.role == "sender" && it.session == session && it.liveSummary && it.collecting } == true

    internal fun deferSenderEnd(session: Long, owner: SenderTelemetrySession?, finished: (() -> Unit)?) {
        capture?.takeIf { it.role == "sender" && it.session == session }?.let {
            it.deferredSenderEnd.compareAndSet(null, Capture.SenderEnd(owner))
        }
        // The map's identity check and publication share the same short map update. A late
        // older end cannot replace an already-pending end for the current sender.
        sessions.computeIfPresent("sender") { _, current ->
            if (current == session) deferredSenderSession.set(session)
            current
        }
        scheduleRetirement(finished)
    }

    internal fun deferLiveCaptureRetirement(id: String, owner: AtomicBoolean) {
        capture?.takeIf { it.liveSummary && it.id == id && it.liveOwner === owner }?.let {
            it.deferredRetirement.set(true)
            scheduleRetirement()
        }
    }

    private fun retirementPending(): Boolean = deferredSenderSession.get() != null ||
        capture?.let { it.deferredSenderEnd.get() != null || it.deferredRetirement.get() } == true

    private fun scheduleRetirement(finished: (() -> Unit)? = null) {
        // Only current capture/session identities hold work. Superseded captures have already
        // been closed by their replacement; they never form a per-session cleanup backlog.
        val work = RetirementWork()
        if (!retirementScheduled.compareAndSet(null, work)) {
            if (retirementScheduled.get()?.overflow == true) fencePendingSender()
            // Observers are optional test/lifecycle acknowledgements, not a per-session queue.
            // Never report completion early or grow an unbounded chain of callbacks.
            if (finished != null) throw java.util.concurrent.RejectedExecutionException(
                "live_tail_retirement_observer_busy")
            return
        }
        val task = Runnable {
            try {
                try { drainRetirement() }
                catch (error: RuntimeException) {
                    android.util.Log.e("RemoteDiagnostics", "live_tail_retirement_failed", error)
                }
            } finally {
                retirementScheduled.compareAndSet(work, null)
                try { finished?.invoke() }
                finally { if (retirementPending()) scheduleRetirement() }
            }
        }
        try { TelemetryRegistry.tailCleanup.execute(task) }
        catch (_: java.util.concurrent.RejectedExecutionException) {
            work.overflow = true
            fencePendingSender()
            android.util.Log.w("RemoteDiagnostics", "live_tail_retirement_queue_full")
            // Reuse the expiry lifecycle's existing worker. Admission is one token per
            // recorder, not one task/owner per rejected session; no retry or trigger is needed.
            TelemetryRegistry.tailWorker.execute(task)
        }
    }

    private fun fencePendingSender() {
        capture?.takeIf { it.deferredSenderEnd.get() != null }?.liveOwner?.set(false)
    }

    @Synchronized private fun drainRetirement() {
        val c = capture
        try {
            val request = c?.deferredSenderEnd?.get()
            if (c != null && request != null) {
                val session = checkNotNull(c.session)
                try {
                    try { request.owner?.preparePrearmedSender(this, session) }
                    catch (_: DiagnosticError) { }
                } finally {
                    try { sessionEnded("sender", session, true) }
                    finally { c.deferredSenderEnd.compareAndSet(request, null) }
                }
            }
        } finally {
            try {
                deferredSenderSession.getAndSet(null)?.let { sessionEnded("sender", it) }
            } finally {
                if (c != null && c.deferredRetirement.getAndSet(false) && capture === c) {
                    c.liveOwner?.let { retireLiveCapture(c.id, it) }
                }
            }
        }
    }

    @Synchronized internal fun setLiveTrackApplicability(id: String, video: String, audio: String) {
        val c = requireCapture(id)
        if (!c.liveSummary || !c.collecting || tail(c) != 0L ||
            video !in setOf("enabled", "disabled", "unknown") ||
            audio !in setOf("enabled", "disabled", "unknown"))
            throw DiagnosticError("INVALID_ARGUMENT")
        c.liveVideoApplicability = video
        c.liveAudioApplicability = audio
        if (audio == "disabled") {
            c.liveAudioProvider = null
            clearLiveAudio(c)
        }
    }

    internal class LiveQueueBinding {
        var source: LiveQueueSource? = null
        var boundAt = 0L
        var firstRequest: Long? = null
        var requested: Long? = null
        var changed = false
        var sourceError = false
        var requestExhausted = false
    }

    /**
     * Provider is a nonblocking current-owner lookup; replacements must use a new source identity.
     * Sender entry counts include configuration messages; sender bytes are unavailable.
     * Samples are current only at observedAtNs and can remain stale while the worker is idle.
     * ageNs is null when same-clock elapsed time cannot be represented safely.
     * Lookup failures report source_error; request-ID exhaustion reports request_exhausted.
     * Neither error includes cached queue values.
     */
    @Synchronized internal fun setLiveSummaryQueueSources(id: String, provider: (Int) -> LiveQueueSource?) {
        val c = requireCapture(id)
        if (!c.liveSummary || !c.collecting || c.liveAudioStop != null || c.liveQueueProvider != null ||
            !liveAudioOwnerValid(c))
            throw DiagnosticError("INVALID_ARGUMENT")
        if (liveExpired(c, liveNow(c))) {
            end(id, "lease_expired")
            throw DiagnosticError("SESSION_ENDED")
        }
        c.liveQueueProvider = provider
        for (track in 1..2) liveQueueData(c, track, liveNow(c), requestNext = false)
        if (liveExpired(c, c.liveClockLast)) {
            end(id, "lease_expired")
            throw DiagnosticError("SESSION_ENDED")
        }
    }

    /**
     * Fences live admissions and requests a worker sample without waiting. The caller must
     * use a bounded deadline, then call end() even if isLiveSummaryStopReady() is false.
     */
    @Synchronized internal fun prepareLiveSummaryStop(id: String): Long {
        val c = requireCapture(id)
        if (!c.liveSummary || !c.collecting) throw DiagnosticError("SESSION_ENDED")
        val now = liveNow(c)
        if (liveExpired(c, now) || !liveAudioOwnerValid(c)) {
            end(id, if (liveExpired(c, now)) "lease_expired" else "session_ended")
            throw DiagnosticError("SESSION_ENDED")
        }
        c.liveAudioStop?.let { return it.atNs }
        val source = resolveLiveAudio(c, now, allowBind = true)
        gate = null
        val stopAt = liveNow(c)
        if (liveExpired(c, stopAt)) {
            end(id, "lease_expired")
            throw DiagnosticError("SESSION_ENDED")
        }
        val request = if (source != null && isCurrentLiveAudio(c, source)) {
            requestLiveAudio(c, source)
        } else null
        c.liveAudioStop = LiveAudioStop(stopAt, source?.identity, request)
        for (track in 1..2) {
            val binding = c.liveQueues[track - 1]
            binding.source?.let {
                binding.requested = it.request()
                if (binding.requested == null) binding.requestExhausted = true
            }
        }
        return stopAt
    }

    @Synchronized internal fun fenceLiveSummaryAdmissions(
        id: String, frozenNs: Long, deadlineNs: Long = Math.addExact(frozenNs, 5_000_000_000L)
    ) {
        val c = requireCapture(id)
        if (!c.liveSummary || !c.collecting || !liveAudioOwnerValid(c) ||
            liveQueueAgeNs(frozenNs, c.started) == null || frozenNs >= c.expires ||
            liveQueueAgeNs(deadlineNs, frozenNs)?.let { it > 0 } != true)
            throw DiagnosticError("STATE_UNAVAILABLE")
        gate = null
        if (c.liveAdmissionDeadline == null) c.liveAdmissionDeadline = deadlineNs
        if (c.retentionAt == null) c.retentionAt = frozenNs
    }

    /** True also means the source became unavailable; final coverage flags remain authoritative. */
    @Synchronized internal fun isLiveSummaryStopReady(id: String): Boolean {
        val c = requireCapture(id)
        if (!c.liveSummary) throw DiagnosticError("INVALID_ARGUMENT")
        if (!c.collecting) return true
        val stop = c.liveAudioStop ?: throw DiagnosticError("INVALID_ARGUMENT")
        if (liveExpired(c, liveNow(c))) {
            end(id, "lease_expired")
            return true
        }
        val source = c.liveAudioSource
        if (source == null || stop.sourceIdentity !== source.identity || stop.requestId == null ||
            !isCurrentLiveAudio(c, source)) return true
        val sample = readLiveAudio(c, source)
        if (liveExpired(c, c.liveClockLast)) {
            end(id, "lease_expired")
            return true
        }
        if (c.liveAudioClockInvalid) return true
        return sample != null && sample.requestId >= stop.requestId &&
            liveQueueAgeNs(sample.observedAtNs, stop.atNs) != null &&
            liveQueueAgeNs(stop.atNs, c.liveAudioSourceStartNs) != null &&
            liveQueueAgeNs(sample.observedAtNs, c.liveAudioLast?.observedAtNs ?: c.liveAudioSourceStartNs) != null
    }

    @Synchronized internal fun releasePairRetention(id: String, frozenAt: Long) {
        val c = requireCapture(id)
        if (c.collecting || !c.pairRetentionHeld) throw DiagnosticError("CAPTURE_ACTIVE")
        c.retentionAt = frozenAt
        c.pairRetentionHeld = false
    }

    @Synchronized internal fun finishPairedSender(id: String, reason: String): Pair<JSONObject, Long> {
        val result = end(id, reason)
        val frozenAt = clock()
        releasePairRetention(id, frozenAt)
        return result to frozenAt
    }

    private fun liveAudioOwnerValid(c: Capture): Boolean =
        capture === c && c.liveOwner?.get() == true && ownerActive() &&
            c.session != null && sessions[c.role] == c.session

    // Called on the diagnostic lane; producer reads only the published high-water mark.
    private fun liveNow(c: Capture): Long {
        val now = clock()
        if (liveQueueAgeNs(now, c.liveClockLast) == null || liveQueueAgeNs(now, c.started) == null ||
            c.liveLeaseExpired && now < c.expires) {
            c.liveClockInvalidAt = now
            c.liveClockInvalid = true
        } else if (!c.liveClockInvalid) c.liveClockLast = now
        return now
    }

    private fun liveExpired(c: Capture, now: Long): Boolean =
        c.liveClockInvalid || c.liveLeaseExpired || now >= c.expires

    private fun lookupLiveAudio(c: Capture): LiveAudioSource? {
        if (!liveAudioOwnerValid(c)) return null
        return try { c.liveAudioProvider?.invoke() }
        catch (_: Exception) { c.liveAudioProviderFailed = true; null }
    }

    private fun isCurrentLiveAudio(c: Capture, source: LiveAudioSource): Boolean {
        val session = c.session ?: return false
        return liveAudioOwnerValid(c) && source.matchesSession(session) &&
            lookupLiveAudio(c)?.identity === source.identity && source.matchesSession(session) &&
            liveAudioOwnerValid(c)
    }

    private fun clearLiveAudio(c: Capture) {
        if (c.liveAudioSource != null) c.liveAudioChanged = true
        c.liveAudioSource = null
        c.liveAudioReader = null
        c.liveAudioLast = null
        c.liveAudioBaselineNs = null
        c.liveAudioNativeBaselineNs = null
        c.liveAudioBaselinePending = false
    }

    private fun requestLiveAudio(c: Capture, source: LiveAudioSource): Long? =
        try { source.request().also { if (it == null) c.liveAudioProviderFailed = true } }
        catch (_: Exception) { c.liveAudioProviderFailed = true; null }

    private fun resolveLiveAudio(c: Capture, now: Long, allowBind: Boolean): LiveAudioSource? {
        val source = lookupLiveAudio(c)
        val current = c.liveAudioSource
        if (current != null && source?.identity === current.identity && isCurrentLiveAudio(c, current)) return current
        if (current != null) clearLiveAudio(c)
        if (!allowBind || source == null || !isCurrentLiveAudio(c, source)) return null
        val start = liveNow(c)
        if (liveExpired(c, start)) return null
        if (c.liveAudioBoundOnce) c.liveAudioChanged = true
        c.liveAudioBoundOnce = true
        c.liveAudioSource = source
        c.liveAudioSourceStartNs = start
        c.liveAudioReader = AudioSummaryReader(start)
        requestLiveAudio(c, source)
        if (!isCurrentLiveAudio(c, source)) {
            clearLiveAudio(c)
            return null
        }
        return source
    }

    private fun readLiveAudio(c: Capture, source: LiveAudioSource): AudioCumulativeSnapshot? {
        val sample = try { source.latest() }
        catch (_: Exception) { c.liveAudioProviderFailed = true; null }
        if (!isCurrentLiveAudio(c, source)) {
            clearLiveAudio(c)
            return null
        }
        if (sample != null && !source.matchesSample(sample)) {
            clearLiveAudio(c)
            return null
        }
        val through = liveNow(c)
        if (liveExpired(c, through)) return null
        if (sample != null && (liveQueueAgeNs(through, sample.observedAtNs) == null ||
                sample.nativeReadAtNs?.let { liveQueueAgeNs(sample.observedAtNs, it) == null } == true)) {
            c.liveAudioProviderFailed = true
            c.liveAudioClockInvalid = true
            return null
        }
        val previous = c.liveAudioLast
        if (sample != null && previous != null && sample.producerId == previous.producerId &&
            sample.epoch == previous.epoch && sample.generation == previous.generation &&
            sample.sampleId > previous.sampleId &&
            (liveQueueAgeNs(sample.observedAtNs, previous.observedAtNs) == null ||
                (sample.nativeReadAtNs != null && previous.nativeReadAtNs != null &&
                    liveQueueAgeNs(sample.nativeReadAtNs, previous.nativeReadAtNs) == null))) {
            c.liveAudioClockInvalid = true
        }
        return sample?.takeIf { it.observedAtNs <= c.expires }
    }

    private fun primeLiveAudio(c: Capture, now: Long) {
        if (c.liveAudioProvider == null || c.liveAudioStop != null) return
        val source = resolveLiveAudio(c, now, allowBind = true) ?: return
        if (c.liveAudioLast != null) return
        val sample = readLiveAudio(c, source) ?: return
        val accepted = c.liveAudioReader?.accept(sample) ?: return
        c.liveAudioLast = accepted.sample
        c.liveAudioBaselineNs = accepted.sample.observedAtNs
        updateNativeBaseline(c, null, accepted.sample)
        c.liveAudioBaselinePending = true
    }

    private fun updateNativeBaseline(c: Capture, previous: AudioCumulativeSnapshot?, sample: AudioCumulativeSnapshot) {
        if (previous != null && (previous.producerId != sample.producerId ||
                previous.epoch != sample.epoch || previous.generation != sample.generation))
            c.liveAudioNativeBaselineNs = null
        if (sample.nativeReadAtNs == null || sample.nativeUnderruns == null) {
            c.liveAudioNativeBaselineNs = null
        } else if (c.liveAudioNativeBaselineNs == null && sample.nativeReadAtNs >= c.liveAudioSourceStartNs) {
            c.liveAudioNativeBaselineNs = sample.nativeReadAtNs
        }
    }

    @Synchronized fun tick() {
        liveReservation?.let {
            val now = clock()
            if (!it.owner.get() || sessions[it.role] != it.session ||
                now >= it.deadlineNs || liveQueueAgeNs(now, it.startedNs) == null)
                liveReservation = null
        }
        if (delegatedActive && delegatedOwner?.invoke() == false) delegatedSession?.let { endDelegated(it) }
        val c = capture ?: return
        if (c.liveSummary && c.session == null) {
            if (!ownerActive() || clock() >= c.expires) {
                c.collecting = false
                capture = null
                proxyOwner = null
            }
            return
        }
        val now = if (c.liveSummary && c.collecting) liveNow(c) else clock()
        if (c.liveSummary && c.collecting && !ownerActive())
            end(c.id, if (c.deferredSenderEnd.get() != null) "session_ended" else "owner_revoked")
        if (c.collecting && (if (c.liveSummary) liveExpired(c, now) else now >= c.expires))
            end(c.id, "lease_expired")
        if (!c.collecting && !c.pairRetentionHeld &&
            (if (c.liveSummary) liveQueueAgeNs(now, checkNotNull(c.retentionAt ?: c.ended))
                ?.let { it >= 120_000_000_000L } ?: true
             else now - checkNotNull(c.retentionAt ?: c.ended) >= 120_000_000_000L)) {
            capture = null
            proxyOwner = null
            return
        }
        drain(c)
        if (c.collecting) sampleAudioTiming(c, now, 8)
        if (c.collecting && c.liveSummary && c.liveAudioStop == null) primeLiveAudio(c, now)
        if (c.collecting && c.liveSummary && liveExpired(c, c.liveClockLast)) {
            end(c.id, "lease_expired")
            return
        }
        if (c.collecting && c.liveAudioStop == null && c.liveAdmissionDeadline == null && now >= c.sampleAt) {
            if (c.liveSummary) {
                if (c.flags.isNotEmpty()) {
                    flushAggregates(c, now)
                    sampleVideo(c, now)
                }
                sampleLiveSummary(c, now, final = false)
                if (liveExpired(c, c.liveClockLast)) end(c.id, "lease_expired")
                else c.sampleAt = try { Math.addExact(now, c.period) }
                    catch (_: ArithmeticException) { c.expires }
                return
            }
            flushAggregates(c, now)
            sampleVideo(c, now)
            c.sampleAt = now + c.period
            val drops = dropReasons(c)
            lifecycle(c, "RECORDER_SAMPLE", JSONObject().put("queueDepth", queueDepth(c))
                .put("droppedBeforeRetention", drops.get("total"))
                .put("evictedAfterRetention", "${c.evicted}")
                .put("inFlightNotTracked", "${c.untrackedOperations.get()}")
                .put("staleVideoUpdates", "${c.staleVideoUpdates.get()}")
                .put("videoTimingContention", "${c.videoTimingContention.get()}")
                .put("inFlightCount", countInFlight(c))
                .put("dropReasons", drops)
                .put("inFlight", inFlight(c, now)))
        }
    }

    private fun liveAudioData(c: Capture, now: Long, final: Boolean): Pair<JSONObject?, String> {
        val source = resolveLiveAudio(c, now, allowBind = !final)
        if (source == null || final && c.liveAudioStop?.sourceIdentity?.let { it !== source.identity } == true)
            return null to if (c.liveAudioProviderFailed) "source_error" else if (c.liveAudioChanged) "worker_changed" else "unavailable"
        val sample = readLiveAudio(c, source)
        val previous = c.liveAudioLast
        val read: AudioSummaryRead? = sample?.let { c.liveAudioReader?.accept(it) }
        if (read != null) {
            c.liveAudioLast = read.sample
            if (c.liveAudioBaselineNs == null) c.liveAudioBaselineNs = read.sample.observedAtNs
            updateNativeBaseline(c, previous, read.sample)
        }
        val latest = c.liveAudioLast
        if (latest == null) {
            if (!final && isCurrentLiveAudio(c, source)) requestLiveAudio(c, source)
            return null to if (c.liveAudioProviderFailed) "source_error" else
                if (c.liveAudioChanged) "worker_changed" else "unavailable"
        }
        val status = when {
            read != null -> read.kind.name.lowercase()
            c.liveAudioBaselinePending -> "baseline"
            else -> "no_new_sample"
        }
        val previousNativeAt = previous?.nativeReadAtNs
        val nativeAt = latest.nativeReadAtNs
        val nativeResetCount = if (read != null && previous != null && previous.producerId == latest.producerId &&
            previous.generation == latest.generation &&
            previousNativeAt != null && previousNativeAt >= c.liveAudioSourceStartNs &&
            nativeAt != null && nativeAt >= previousNativeAt &&
            latest.nativeCounterResets >= previous.nativeCounterResets) {
            val resets = latest.nativeCounterResets - previous.nativeCounterResets
            if (resets > 0 || nativeAt > previousNativeAt && latest.epoch == previous.epoch) resets else null
        } else null
        val partial = final || read == null || read.kind != AudioSummaryReadKind.DELTA ||
            read.fromNs == null || liveQueueAgeNs(read.sample.observedAtNs, read.fromNs) != c.period ||
            read.missedSamples > 0 || c.liveAudioChanged ||
            c.liveAudioBaselinePending && c.liveAudioBaselineNs != c.started
        val audio = JSONObject()
            .put("producer", latest.producerId).put("epoch", "${latest.epoch}")
            .put("generation", latest.generation).put("sampleId", "${latest.sampleId}")
            .put("sampleRate", latest.sampleRate).put("mode", latest.outputMode.name.lowercase())
            .put("fromNs", read?.fromNs?.toString() ?: JSONObject.NULL)
            .put("toNs", "${latest.observedAtNs}")
            .put("baselineNs", c.liveAudioBaselineNs?.toString() ?: JSONObject.NULL)
            .put("partial", partial)
            .put("missedSamples", if (read?.kind == AudioSummaryReadKind.DELTA)
                read.missedSamples.toString() else JSONObject.NULL)
            .put("silenceFrames", read?.silenceFrames?.toString() ?: JSONObject.NULL)
            .put("silenceEpisodes", read?.silenceEpisodes?.toString() ?: JSONObject.NULL)
            .put("discardedFrames", read?.discardedFrames?.toString() ?: JSONObject.NULL)
            .put("zeroWrites", read?.zeroWrites?.toString() ?: JSONObject.NULL)
            .put("nativeAvailable", latest.nativeUnderruns != null)
            .put("nativeReadNs", latest.nativeReadAtNs?.toString() ?: JSONObject.NULL)
            .put("nativeBaselineNs", c.liveAudioNativeBaselineNs?.toString() ?: JSONObject.NULL)
            .put("nativeFromNs", (read?.nativeFromNs ?: previousNativeAt.takeIf {
                nativeResetCount != null && nativeResetCount > 0
            })?.toString() ?: JSONObject.NULL)
            .put("nativeToNs", (read?.nativeToNs ?: nativeAt.takeIf {
                nativeResetCount != null && nativeResetCount > 0
            })?.toString() ?: JSONObject.NULL)
            .put("nativeUnderruns", read?.nativeUnderruns?.toString() ?: JSONObject.NULL)
            .put("nativeResetsObserved", nativeResetCount?.toString() ?: JSONObject.NULL)
        // Sparse flags are false when absent; unknown counter values remain explicit nulls.
        if (c.liveAudioBaselineNs?.let { it > c.started } != false || c.liveAudioChanged)
            audio.put("attachGap", true)
        if (c.liveAudioNativeBaselineNs?.let { it > c.liveAudioSourceStartNs } != false)
            audio.put("nativeAttachGap", true)
        if (c.liveAudioChanged) audio.put("workerChanged", true)
        if (c.liveAudioProviderFailed) audio.put("sourceError", true)
        c.liveAudioBaselinePending = false
        c.liveAudioChanged = false
        if (!final && isCurrentLiveAudio(c, source)) requestLiveAudio(c, source)
        return audio to status
    }

    private fun liveSummaryFits(c: Capture, now: Long, data: JSONObject): Boolean {
        val next = try { Math.incrementExact(tail(c)) }
        catch (_: ArithmeticException) { return false }
        val envelope = JSONObject().put("captureId", c.id).put("seq", next.toString())
            .put("monoNs", "$now").put("kind", "LIVE_SUMMARY").put("data", data)
            .put("role", c.role).put("session", "${c.session}")
        return envelope.toString().toByteArray(Charsets.UTF_8).size <= MAX_RECORD_BYTES
    }

    private fun liveQueueData(c: Capture, track: Int, now: Long, requestNext: Boolean): JSONObject {
        val binding = c.liveQueues[track - 1]
        val provider = c.liveQueueProvider
        fun lookup(): LiveQueueSource? = try {
            if (liveAudioOwnerValid(c)) provider?.invoke(track) else null
        } catch (_: Exception) { binding.sourceError = true; null }
        val source = lookup()
        if (source !== binding.source) {
            if (binding.source != null) binding.changed = true
            binding.source = source
            binding.boundAt = liveNow(c)
            binding.firstRequest = source?.request()
            binding.requested = binding.firstRequest
            binding.requestExhausted = source != null && binding.firstRequest == null
        }
        val value = source?.latest()
        val current = source != null && lookup() === source && liveAudioOwnerValid(c)
        val valid = current && value != null && binding.firstRequest != null &&
            value.requestId >= binding.firstRequest!! && value.session == c.session &&
            value.generation > 0 && value.observedAtNs >= binding.boundAt &&
            value.observedAtNs <= now && value.observedAtNs <= c.expires
        val result = JSONObject()
        if (!valid) {
            result.put("status", if (binding.changed) "worker_changed" else "unavailable")
        } else {
            val sample = checkNotNull(value)
            val age = liveQueueAgeNs(now, sample.observedAtNs)
            result.put("status", if (binding.requested != null && sample.requestId >= binding.requested!! &&
                    age != null && age < c.period)
                "available" else "stale")
                .put("generation", sample.generation).put("observedAtNs", "${sample.observedAtNs}")
                .put("ageNs", age?.toString() ?: JSONObject.NULL)
                .put("requestId", "${sample.requestId}").put("entries", sample.entries)
                .put("entryUnit", if (c.role == "sender") "messages" else "packets")
                .put("bytes", sample.bytes ?: JSONObject.NULL)
                .put("oldestAtNs", sample.oldestAtNs?.toString() ?: JSONObject.NULL)
                .put("maxEntries", sample.maxEntries)
                .put(if (c.role == "sender") "maxMediaBytes" else "maxBytes", sample.maxBytes)
            if (binding.changed) result.put("workerChanged", true)
            binding.changed = false
        }
        if (source != null && (lookup() !== source || !liveAudioOwnerValid(c))) {
            binding.source = null
            binding.changed = true
            return JSONObject().put("status", if (binding.sourceError) "source_error" else "worker_changed")
        }
        if (binding.sourceError) {
            // Require a fresh post-error sample before returning observations again.
            binding.source = null
            if (requestNext) binding.sourceError = false
            return JSONObject().put("status", "source_error")
        }
        if (requestNext && current && !binding.requestExhausted) {
            binding.requested = source?.request()
            if (binding.requested == null) binding.requestExhausted = true
        }
        if (binding.requestExhausted) return JSONObject().put("status", "request_exhausted")
        return result
    }

    private fun sampleLiveSummary(c: Capture, now: Long, final: Boolean,
                                  retainFencedFinal: Boolean = false) {
        if (c.liveAdmissionDeadline != null && !final) return
        val pending = c.liveVideoProducers.get()
        val (audio, audioCoverage) = liveAudioData(c, now, final)
        val sampledNow = liveNow(c)
        val stop = c.liveAudioStop
        val audioTail = if (final && stop != null && audio != null)
            c.liveAudioReader?.unknownTail(stop.atNs, stop.requestId) ?: (true to true)
        else if (final) true to true
        else (c.liveAudioLast?.observedAtNs?.let { liveQueueAgeNs(sampledNow, it) != 0L } ?: true) to
            (c.liveAudioLast?.nativeReadAtNs?.let { liveQueueAgeNs(sampledNow, it) != 0L } ?: true)
        val data = JSONObject().put("schema", "live_summary_v1")
            .put("startedNs", "${c.started}").put("sampledAtNs", "$sampledNow").put("final", final)
            .put("video", c.liveVideo?.sample() ?: JSONObject.NULL)
            .put("audio", audio ?: JSONObject.NULL)
            .put("queue", if (c.liveQueueProvider == null) JSONObject.NULL else
                JSONObject().put("video", liveQueueData(c, 1, sampledNow, !final))
                    .put("audio", liveQueueData(c, 2, sampledNow, !final)))
            .put("videoProducersPending", "$pending")
            .put("videoTailUnknown", final && pending > 0)
            .put("audioCoverage", audioCoverage)
            .put("audioTailUnknown", audioTail.first).put("nativeTailUnknown", audioTail.second)
            .put("admissionDrops", dropReasons(c).get("total"))
        if (c.liveSenderAudio != null && c.liveAudioApplicability != "disabled")
            data.put("senderAudio", c.liveSenderAudio.sample())
        if (final) {
            val last = c.liveAudioLast
            data.put("audioStopNs", stop?.atNs?.toString() ?: JSONObject.NULL)
                .put("audioFenceAcknowledged", if (stop?.requestId == null) JSONObject.NULL else
                    last != null && last.requestId >= stop.requestId &&
                        liveQueueAgeNs(stop.atNs, c.liveAudioSourceStartNs) != null &&
                        liveQueueAgeNs(last.observedAtNs, stop.atNs) != null &&
                        liveQueueAgeNs(sampledNow, last.observedAtNs) != null)
        }
        if (c.liveClockInvalid || c.liveAudioClockInvalid) {
            data.put("audioTailUnknown", true).put("nativeTailUnknown", true)
            if (final && stop?.requestId != null) data.put("audioFenceAcknowledged", false)
        }
        val source = c.liveAudioSource
        if (audio != null && (source == null || !isCurrentLiveAudio(c, source) ||
                c.liveAudioLast?.let { !source.matchesSample(it) } != false)) {
            clearLiveAudio(c)
            data.put("audio", JSONObject.NULL).put("audioCoverage", "worker_changed")
                .put("audioTailUnknown", true).put("nativeTailUnknown", true)
            if (final) data.put("audioFenceAcknowledged", false)
        }
        if (c.liveVideoApplicability == "disabled") {
            data.put("video", JSONObject.NULL).put("videoProducersPending", JSONObject.NULL)
                .put("videoTailUnknown", false)
            data.optJSONObject("queue")?.put("video", JSONObject.NULL)
        }
        if (c.liveAudioApplicability == "disabled" || c.role == "sender") {
            data.put("audio", JSONObject.NULL).put("audioCoverage", "not_applicable")
                .put("audioTailUnknown", false).put("nativeTailUnknown", false)
            if (c.liveAudioApplicability == "disabled") data.optJSONObject("queue")?.put("audio", JSONObject.NULL)
            if (final) data.put("audioStopNs", JSONObject.NULL).put("audioFenceAcknowledged", JSONObject.NULL)
        }
        if (!liveSummaryFits(c, sampledNow, data)) {
            if (!data.isNull("queue")) data.put("queue", JSONObject.NULL).put("queueSizeOmitted", true)
        }
        if (!liveSummaryFits(c, sampledNow, data)) {
            if (!data.isNull("video"))
                data.put("video", JSONObject.NULL).put("videoSizeOmitted", true).put("videoTailUnknown", true)
        }
        if (!liveSummaryFits(c, sampledNow, data)) {
            data.put("audio", JSONObject.NULL).put("audioCoverage", "size_error")
                .put("audioTailUnknown", true).put("nativeTailUnknown", true)
        }
        if (!liveSummaryFits(c, sampledNow, data)) {
            drop(c, Drop.OVERSIZED_RECORD, sampledNow)
            return
        }
        val event = Observation(0, sampledNow, DiagnosticKind.SESSION, DiagnosticStage.SAMPLE, c.role,
            c.session ?: 0, 0, 0, 0, -1, -1, -1, -1, -1, DiagnosticReason.NONE,
            DiagnosticPoint.UNSPECIFIED, null, controlKind = "LIVE_SUMMARY", controlData = data)
        val admittedNs = liveNow(c)
        val retainedFinal = final && retainFencedFinal && capture === c && !c.collecting
        if ((!retainedFinal && !liveAudioOwnerValid(c)) ||
            c.liveAdmissionDeadline?.let { c.liveClockInvalid || admittedNs >= it } == true) return
        submit(c, event, final, finalSummary = final)
    }

    private fun flushAggregates(c: Capture, now: Long, priority: Boolean = false) {
        val start = c.aggregateAt
        for (kind in DiagnosticKind.values()) {
            for (point in DiagnosticPoint.values()) {
                val base = metricIndex(kind, point, 0)
                val values = LongArray(METRIC_FIELDS) { c.metrics.getAndSet(base + it, 0) }
                if (values.all { it == 0L }) continue
                val slowExample = takeSlowExample(c, kind, point)
                val metadata = DiagnosticOperationSummary(point, start, now, values[0], values[1], values[2],
                    values[3], values[4], values[5], values[6], values[7], values[8], values[9], values[10],
                    slowExample?.operation, slowExample?.duration, slowExample?.track, slowExample?.generation,
                    slowExample?.pts?.takeIf { it >= 0 }, slowExample?.endPts?.takeIf { it >= 0 },
                    slowExample?.count?.takeIf { it >= 0 }, slowExample?.bytes?.takeIf { it >= 0 })
                val event = observation(now, kind, DiagnosticStage.SAMPLE, c.role, c.session ?: 0,
                    0, 0, 0, -1, -1, values[0] + values[1] + values[2], values[3], -1,
                    DiagnosticReason.NONE, point, metadata)
                if (!submit(c, event, priority, countDrop = false, finalSummary = priority)) {
                    for (i in values.indices) if (values[i] != 0L) {
                        if (i == 10) updateMax(c, kind, point, values[i])
                        else c.metrics.addAndGet(base + i, values[i])
                    }
                    slowExample?.let {
                        storeSlowExample(c, kind, point, it.operation, it.duration, it.track, it.generation,
                            it.pts, it.endPts, it.count, it.bytes)
                    }
                }
            }
        }
        c.aggregateAt = now
    }

    private fun inFlight(c: Capture, now: Long): JSONArray {
        val events = ArrayList<JSONObject>()
        for (i in 0 until c.inFlightIds.length()) {
            val id = c.inFlightIds.get(i)
            if (id <= 0) continue
            val started = c.inFlightStartedNs.get(i)
            val kind = DiagnosticKind.values().getOrNull(c.inFlightKinds.get(i).toInt()) ?: continue
            val point = DiagnosticPoint.values().getOrNull(c.inFlightPoints.get(i).toInt()) ?: continue
            val event = JSONObject().put("operationId", "$id").put("kind", kind.name)
                .put("point", point.name.lowercase()).put("startedNs", "$started")
                .put("ageNs", "${(now - started).coerceAtLeast(0)}")
                .put("track", c.inFlightTracks.get(i).toInt())
                .put("generation", c.inFlightGenerations.get(i).toInt())
            val pts = c.inFlightPts.get(i)
            val endPts = c.inFlightEndPts.get(i)
            val count = c.inFlightCounts.get(i)
            val bytes = c.inFlightBytes.get(i)
            if (pts >= 0) event.put("ptsUs", "$pts")
            if (endPts >= 0) event.put("endPtsUs", "$endPts")
            if (count >= 0) event.put("count", "$count")
            if (bytes >= 0) event.put("bytes", "$bytes")
            events.add(event)
        }
        return JSONArray(events.sortedBy { it.getString("startedNs").toLong() }.take(4))
    }

    private fun countInFlight(c: Capture): Int {
        var count = 0
        for (i in 0 until c.inFlightIds.length()) if (c.inFlightIds.get(i) > 0) count++
        return count
    }

    private fun queueDepth(c: Capture) = (tail(c) - c.queueHead.get()).coerceAtMost(PENDING.toLong()).toInt()

    @Synchronized fun end(id: String, reason: String = "requested"): JSONObject =
        end(id, reason, capture?.takeIf { it.id == id }?.deferredSenderEnd?.get() != null)

    private fun end(id: String, reason: String, retainFencedFinal: Boolean): JSONObject {
        val c = requireCapture(id)
        if (!c.collecting && !c.pairRetentionHeld &&
            (if (c.liveSummary) liveQueueAgeNs(clock(), checkNotNull(c.retentionAt ?: c.ended))
                ?.let { it >= 120_000_000_000L } ?: true
             else clock() - checkNotNull(c.retentionAt ?: c.ended) >= 120_000_000_000L)) {
            capture = null
            proxyOwner = null
            throw DiagnosticError("CAPTURE_NOT_FOUND")
        }
        if (c.collecting) {
            gate = null
            c.collecting = false
            c.audioTiming?.let { c.audioProducersAtClose = it.close() }
            val now = if (c.liveSummary) liveNow(c) else clock()
            var effective = if ((if (c.liveSummary) liveExpired(c, now) else now >= c.expires) &&
                (c.pairRetentionHeld || proxyOwner != null ||
                    reason in setOf("requested", "client_disconnected", "lease_expired")))
                "lease_expired" else reason
            c.ended = if (effective == "lease_expired" && !c.liveClockInvalid) c.expires else now
            if (!c.liveSummary || c.retentionAt == null) c.retentionAt = c.ended
            c.reason = effective
            lastEndReason = effective
            drain(c)
            sampleAudioTiming(c, now, DiagnosticAudioTiming.CAPACITY / 8)
            if (c.liveSummary) {
                if (c.flags.isNotEmpty()) {
                    flushAggregates(c, now, priority = true)
                    sampleVideo(c, now, priority = true)
                }
                sampleLiveSummary(c, now, final = true, retainFencedFinal = retainFencedFinal)
                if (liveExpired(c, c.liveClockLast)) {
                    effective = "lease_expired"
                    c.ended = if (c.liveClockInvalid) c.liveClockInvalidAt else c.expires
                    c.retentionAt = c.ended
                    c.reason = effective
                    lastEndReason = effective
                }
                c.liveAudioProvider = null
                c.liveAudioSource = null
                c.liveAudioReader = null
                c.liveAudioStop = null
            }
            else {
                flushAggregates(c, now, priority = true)
                sampleVideo(c, now, priority = true)
            }
            val ended = JSONObject().put("reason", effective)
                .put("inFlightCount", countInFlight(c))
                .put("inFlightNotTracked", "${c.untrackedOperations.get()}")
                .put("videoTimingContention", "${c.videoTimingContention.get()}")
                .put("inFlight", inFlight(c, now))
            c.audioTiming?.let {
                ended.put("audioTiming", audioTimingCounters(c, it)
                    .put("producersAtClose", c.audioProducersAtClose.toString())
                    .put("pendingProducers", it.pendingProducers().toString()))
            }
            if (c.liveSummary) {
                val terminalReason = when (effective) {
                    "requested" -> "requested"
                    "lease_expired" -> "lease_expired"
                    "session_ended" -> "session_ended"
                    "owner_revoked", "local_disabled" -> "owner_revoked"
                    else -> "source_error"
                }
                lifecycle(c, "diagnostic_stopped", JSONObject().put("reason", terminalReason)
                    .put("pendingProducers", JSONObject.NULL).put("tailTruncated", JSONObject.NULL),
                    terminal = true, retainFencedFinal = retainFencedFinal)
            } else lifecycle(c, "CAPTURE_ENDED", ended, terminal = true)
            drain(c)
        }
        return JSONObject().put("captureId", id).put("endedNs", "${c.ended}").put("reason", c.reason)
    }

    @Synchronized fun disconnect(reason: String = "client_disconnected") {
        capture?.takeIf { it.collecting }?.let { end(it.id, reason) }
    }
    @Synchronized internal fun disconnectCapture(id: String?, reason: String) {
        capture?.takeIf { it.collecting && it.id == id }?.let { end(it.id, reason) }
    }

    @Synchronized fun revoke() {
        consent = false
        liveReservation = null
        proxyOwner?.set(false)
        disconnect("local_disabled")
        gate = null
        capture = null
        proxyOwner = null
    }

    @Synchronized fun clear(id: String): JSONObject {
        tick()
        val c = requireCapture(id)
        if (c.collecting || c.pairRetentionHeld) throw DiagnosticError("CAPTURE_ACTIVE")
        capture = null
        proxyOwner = null
        return JSONObject().put("captureId", id)
    }

    private fun oldest(c: Capture): Long = listOfNotNull(c.routine.peekFirst()?.seq, c.critical.peekFirst()?.seq)
        .minOrNull() ?: 0L

    private fun latest(c: Capture): Long = c.queueHead.get()

    private fun lossWatermarks(c: Capture, publishedSeq: Long, oldestRetainedSeq: Long) =
        JSONObject().put("schema", "loss_watermarks")
        .put("publishedSeq", "$publishedSeq").put("oldestRetainedSeq", "$oldestRetainedSeq")
        .put("latestRetainedSeq", "${listOfNotNull(c.routine.peekLast()?.seq, c.critical.peekLast()?.seq).maxOrNull() ?: 0}")
        .put("admission", dropReasons(c))
        .put("retention", JSONObject().put("routine", c.routineEvictions.json())
            .put("critical", c.criticalEvictions.json()).put("oversized", c.oversizedRecords.json()))

    private fun dropReasons(c: Capture): JSONObject {
        val reasons = JSONObject()
        var total = 0L
        var known = true
        for (drop in Drop.values()) {
            val count = c.dropCounts.get(drop.index)
            val first = c.dropFirstNs.get(drop.index)
            if (count < 0) known = false
            if (known) total = try { Math.addExact(total, count) }
            catch (_: ArithmeticException) { known = false; 0L }
            val last = c.dropLastNs.get(drop.index)
            val endpointsKnown = count != 0L && first != Long.MAX_VALUE &&
                c.dropTimeUnknown.get(drop.index) == 0L &&
                (!c.liveSummary || !c.liveClockInvalid) && liveQueueAgeNs(last, first) != null
            reasons.put(DROP_NAMES[drop.index], JSONObject().put("count",
                if (count < 0) JSONObject.NULL else "$count")
                .put("firstMonoNs", if (endpointsKnown) "$first" else JSONObject.NULL)
                .put("lastMonoNs", if (endpointsKnown) "$last" else JSONObject.NULL))
        }
        return reasons.put("total", if (known) "$total" else JSONObject.NULL)
    }

    @Synchronized internal fun liveLoss(id: String): JSONArray {
        val c = requireCapture(id)
        if (!c.liveSummary) throw DiagnosticError("INVALID_ARGUMENT")
        drain(c)
        val admission = dropReasons(c)
        val admissionReasons = JSONArray()
        DROP_NAMES.forEach { name ->
            val reason = admission.getJSONObject(name)
            admissionReasons.put(JSONArray().put(reason.get("count"))
                .put(reason.get("firstMonoNs")).put(reason.get("lastMonoNs")))
        }
        val retention = JSONArray()
        listOf(c.routineEvictions, c.criticalEvictions, c.oversizedRecords).forEach {
            val reason = it.json()
            retention.put(JSONArray().put(reason.get("count")).put(reason.get("firstSeq"))
                .put(reason.get("lastSeq")).put(reason.get("exactRange")))
        }
        val newest = listOfNotNull(c.routine.peekLast()?.seq, c.critical.peekLast()?.seq).maxOrNull() ?: 0L
        return JSONArray().put("live1").put(latest(c).toString()).put(oldest(c).toString())
            .put(newest.toString()).put(admission.get("total")).put(admissionReasons).put(retention)
            .also { LiveSummaryWire.validateLoss(it) }
    }

    internal data class LiveLaneSnapshot(
        val records: List<ByteArray>, val watermarks: JSONArray,
        val nextAfterSeq: Long, val hasMore: Boolean, val terminalPinned: Boolean,
        val selectionSkipped: Int = 0
    )

    /** The closed admission queue makes a retained terminal the last, non-evictable entry. */
    @Synchronized internal fun liveLaneSnapshot(
        id: String, after: Long, limit: Int, preferLatestSummary: Boolean = false,
        catchupThreshold: Int = 64
    ): LiveLaneSnapshot {
        require(after >= 0 && limit in 1..LiveDiagnosticBatches.RECORDS && catchupThreshold >= 64)
        val c = requireCapture(id)
        if (!c.liveSummary) throw DiagnosticError("INVALID_ARGUMENT")
        tick()
        if (capture !== c) throw DiagnosticError("STATE_UNAVAILABLE")
        drain(c)
        val retained = (c.routine.toList() + c.critical.toList()).sortedBy { it.seq }
        val remaining = retained.filter { it.seq > after }
        val skip = if (preferLatestSummary && remaining.size > catchupThreshold)
            remaining.indexOfLast { it.event.optString("kind") == "LIVE_SUMMARY" }.coerceAtLeast(0)
        else 0
        val selected = remaining.drop(skip).take(limit)
        val terminal = retained.lastOrNull()?.takeIf { it.event.opt("kind") == "diagnostic_stopped" }
        val pinned = terminal != null && !c.collecting && c.queueState.get() < 0 &&
            c.queueHead.get() == tail(c)
        val next = selected.lastOrNull()?.seq ?: after
        return LiveLaneSnapshot(selected.map { it.event.toString().toByteArray(Charsets.UTF_8) },
            liveLoss(id), next, retained.any { it.seq > next }, pinned, skip)
    }

    private data class ResponseSnapshot(
        val oldestSeq: Long,
        val latestSeq: Long,
        val pendingRecords: Int,
        val droppedBeforeRetention: Any,
        val evictedAfterRetention: Long,
        val lossWatermarks: JSONObject
    )

    private fun responseSnapshot(c: Capture): ResponseSnapshot {
        val oldestSeq = oldest(c)
        val latestSeq = latest(c)
        val pendingRecords = (tail(c) - latestSeq).toInt()
        val lossWatermarks = lossWatermarks(c, latestSeq, oldestSeq)
        val snapshot = ResponseSnapshot(oldestSeq, latestSeq, pendingRecords,
            lossWatermarks.getJSONObject("admission").get("total"), c.evicted, lossWatermarks)
        afterResponseSnapshot?.invoke()
        return snapshot
    }

    @Synchronized fun status(): JSONObject {
        tick()
        val c = capture
        val snapshot = c?.let(::responseSnapshot)
        val available = JSONArray()
        sessions.forEach { (role, session) ->
            if (delegatedSession == null || role == "receiver" && session == delegatedSession)
                available.put(JSONObject().put("role", role).put("session", "$session"))
        }
        return JSONObject().put("state", if (c == null) "idle" else if (c.collecting) "collecting" else "frozen")
            .put("captureId", c?.id ?: JSONObject.NULL).put("sessions", available)
            .put("scope", scope() ?: JSONObject.NULL)
            .put("target", c?.let { JSONObject().put("role", it.role).put("session", it.session?.toString() ?: JSONObject.NULL) } ?: JSONObject.NULL)
            .put("flags", JSONArray(c?.flags?.toList() ?: emptyList<String>()))
            .put("expiresNs", c?.expires?.toString() ?: JSONObject.NULL)
            .put("endedNs", c?.ended?.toString() ?: JSONObject.NULL).put("endReason", c?.reason ?: JSONObject.NULL)
            .put("oldestSeq", "${snapshot?.oldestSeq ?: 0}")
            .put("latestSeq", "${snapshot?.latestSeq ?: 0}")
            .put("pendingRecords", snapshot?.pendingRecords ?: 0)
            .put("droppedBeforeRetention", snapshot?.droppedBeforeRetention ?: "0")
            .put("evictedAfterRetention", "${snapshot?.evictedAfterRetention ?: 0}")
            .put("lossWatermarks", snapshot?.lossWatermarks ?: JSONObject.NULL)
    }

    @Synchronized fun fetch(id: String, after: Long, limit: Int): JSONObject {
        tick()
        val c = requireCapture(id)
        val records = JSONArray()
        val routine = c.routine.iterator().asSequence().filter { it.seq > after }.iterator()
        val critical = c.critical.iterator().asSequence().filter { it.seq > after }.iterator()
        var nextRoutine = if (routine.hasNext()) routine.next() else null
        var nextCritical = if (critical.hasNext()) critical.next() else null
        var next = after
        var size = 2048
        while (nextRoutine != null || nextCritical != null) {
            val entry = when {
                nextRoutine == null -> nextCritical
                nextCritical == null -> nextRoutine
                nextRoutine.seq < nextCritical.seq -> nextRoutine
                else -> nextCritical
            } ?: break
            if (records.length() >= limit || size + entry.bytes > 15000) break
            records.put(entry.event)
            size += entry.bytes + 1
            next = entry.seq
            if (entry === nextRoutine) nextRoutine = if (routine.hasNext()) routine.next() else null
            else nextCritical = if (critical.hasNext()) critical.next() else null
        }
        val snapshot = responseSnapshot(c)
        return JSONObject().put("records", records).put("oldestSeq", "${snapshot.oldestSeq}")
            .put("latestSeq", "${snapshot.latestSeq}").put("nextAfterSeq", "$next")
            .put("hasMore", c.routine.any { it.seq > next } || c.critical.any { it.seq > next })
            .put("pendingRecords", snapshot.pendingRecords)
            .put("droppedBeforeRetention", snapshot.droppedBeforeRetention)
            .put("evictedAfterRetention", "${snapshot.evictedAfterRetention}")
            .put("lossWatermarks", snapshot.lossWatermarks)
    }

    private fun requireCapture(id: String): Capture =
        capture?.takeIf { it.id == id } ?: throw DiagnosticError("CAPTURE_NOT_FOUND")

    private fun drain(c: Capture) {
        repeat(PENDING) {
            val head = c.queueHead.get()
            if (head >= tail(c)) return
            val index = (head % PENDING).toInt()
            val event = c.queue.get(index) ?: return
            if (!c.queue.compareAndSet(index, event, null)) return
            c.queueHead.set(head + 1)
            val data = event.controlData ?: JSONObject().put("stage", event.stage.name.lowercase())
                .put("reason", event.reason.name.lowercase()).put("point", event.point.name.lowercase())
            fun number(name: String, value: Long) { if (value >= 0) data.put(name, "$value") }
            if (event.controlKind == null) {
                number("operationId", event.operation.takeIf { it > 0 } ?: -1)
                number("ptsUs", event.pts); number("endPtsUs", event.endPts); number("count", event.count)
                number("bytes", event.bytes); number("cutoffUs", event.cutoff); number("durationNs", event.durationNs)
                event.metadata?.let { data.put("metrics", it.json()) }
            }
            val eventKind = event.controlKind ?: event.kind.name
            val json = JSONObject().put("captureId", c.id).put("seq", "${event.seq}")
                .put("monoNs", "${event.ns}").put("kind", eventKind).put("data", data)
            val session = if (event.controlKind != null) event.session.takeIf { it > 0 } else event.session
            if (session != null) json.put("role", if (event.controlKind != null) c.role else event.role)
                .put("session", "$session")
            if (event.track > 0) json.put("track", event.track).put("generation", event.generation)
            retain(c, event.seq, json, if (event.controlKind == "LIVE_SUMMARY")
                data.optBoolean("final") else isCritical(event.kind, event.stage) ||
                    event.controlKind != null && event.controlKind != "AUDIO_TIMING")
        }
    }

    private fun retain(c: Capture, seq: Long, event: JSONObject, priority: Boolean) {
        val size = event.toString().toByteArray(Charsets.UTF_8).size
        val recordLimit = if ("video.timing" in c.flags && event.optString("kind") == DiagnosticKind.VIDEO_PROGRESS.name &&
            event.optJSONObject("data")?.optJSONObject("metrics")?.optString("schema") == "video_frame_timing")
            MAX_VIDEO_TIMING_RECORD_BYTES else MAX_RECORD_BYTES
        if (size > recordLimit) {
            c.oversizedRecords.record(seq)
            drop(c, Drop.OVERSIZED_RECORD, clock())
            return
        }
        if (priority) {
            while (c.critical.size >= CRITICAL_RECORDS || c.criticalBytes + size > CRITICAL_BYTES) {
                val evicted = c.critical.removeFirst()
                c.criticalBytes -= evicted.bytes
                c.criticalEvictions.record(evicted.seq)
                c.evicted++
            }
            c.critical.addLast(Retained(seq, event, size))
            c.criticalBytes += size
        } else {
            while (c.routine.size >= ROUTINE_RECORDS || c.routineBytes + size > ROUTINE_BYTES - c.reservedBytes) {
                val evicted = c.routine.removeFirst()
                c.routineBytes -= evicted.bytes
                c.routineEvictions.record(evicted.seq)
                c.evicted++
            }
            c.routine.addLast(Retained(seq, event, size))
            c.routineBytes += size
        }
    }
}

/** Process-wide session identities remain available even before local consent. */
object RemoteDiagnostics {
    val recorder = DiagnosticRecorder().apply { revoke() }
}
