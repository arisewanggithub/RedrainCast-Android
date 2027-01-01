package org.screencopy.receiver.media

import android.media.AudioDeviceInfo
import java.util.concurrent.atomic.AtomicReference

internal enum class AudioCatchUpClock { LEGACY, ATTESTED, ESTIMATED, WINDOWS_ESTIMATED }

internal fun AudioCatchUpClock.supportsSpliceCatchUp() =
    this == AudioCatchUpClock.LEGACY || this == AudioCatchUpClock.ESTIMATED

internal fun AudioFormat.catchUpClock(): AudioCatchUpClock = when {
    windowsEstimatedSourceClock -> AudioCatchUpClock.WINDOWS_ESTIMATED
    estimatedSourceClock -> AudioCatchUpClock.ESTIMATED
    sourceClockQualified -> AudioCatchUpClock.ATTESTED
    else -> AudioCatchUpClock.LEGACY
}

internal data class AudioCatchUpRoute(val deviceType: Int, val generation: Long, val deviceCount: Int = 1)

internal interface PhysicalCatchUpOutput {
    val catchUpRoute: AudioCatchUpRoute?
    val catchUpRouteInvalidated: Boolean get() = false
}

internal data class AudioCatchUpDevice(val id: Int, val type: Int)

internal class AudioCatchUpRouteTracker(private val onChanged: () -> Unit) {
    private data class State(val devices: List<AudioCatchUpDevice>, val generation: Long,
        val invalid: Boolean, val active: Boolean)
    private val state = AtomicReference(State(emptyList(), 0, false, false))
    val invalidated: Boolean get() = state.get().invalid

    fun setActive(active: Boolean) {
        while (true) {
            val previous = state.get()
            if (previous.active == active || state.compareAndSet(previous, previous.copy(active = active))) return
        }
    }

    fun observe(query: () -> List<AudioCatchUpDevice>): AudioCatchUpRoute? {
        repeat(4) {
            val previous = state.get()
            if (!previous.active || previous.invalid) return null
            val current = query().sortedBy { it.id }
            val changed = previous.devices != current
            val invalid = changed && previous.devices.isNotEmpty()
            // Every committed query advances the state identity, even when the route is unchanged.
            val next = State(current, previous.generation + if (changed) 1 else 0, invalid, true)
            if (!state.compareAndSet(previous, next)) return@repeat
            if (invalid) {
                onChanged()
                return null
            }
            return current.takeIf { it.isNotEmpty() }?.let {
                AudioCatchUpRoute(it.singleOrNull()?.type ?: AudioDeviceInfo.TYPE_UNKNOWN,
                    next.generation, it.size)
            }
        }
        return null
    }
}

internal data class AudioCatchUpRule(
    val codec: String,
    val clock: AudioCatchUpClock,
    val deviceType: Int,
    val headUncertaintyNs: Long,
    val releaseEvidenceId: String?
) {
    init {
        require(headUncertaintyNs in 0..100_000_000)
        require(releaseEvidenceId == null || releaseEvidenceId.isNotBlank())
    }

    fun matches(format: AudioFormat, route: AudioCatchUpRoute?) =
        codec == format.codec && clock == format.catchUpClock() && clock.supportsSpliceCatchUp() &&
            (clock != AudioCatchUpClock.ESTIMATED || codec == "pcm" || format.sourcePcmOriginUs != null) &&
            route != null && route.deviceCount == 1 && route.deviceType == deviceType
}

internal val audioCatchUpCandidates = listOf("pcm", "opus").flatMap { codec ->
    listOf(AudioCatchUpClock.LEGACY, AudioCatchUpClock.ESTIMATED).map { mode ->
        AudioCatchUpRule(codec, mode, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            headUncertaintyNs = 2_000_000, releaseEvidenceId = null)
    }
}

internal fun qualifiedAudioCatchUpRules(candidates: List<AudioCatchUpRule>) =
    candidates.filter { it.releaseEvidenceId != null }

internal val defaultAudioCatchUpRules = qualifiedAudioCatchUpRules(audioCatchUpCandidates)

internal data class AudioCatchUpRefill(
    val atNs: Long,
    val bufferedFrames: Int,
    val targetFrames: Int,
    val eligible: Boolean,
    val qualified: Boolean,
    val acceptedSourceFrames: Int,
    val extraRate: Int,
    val slowdownCap: Int?,
    val retainedSourceUnits: Long,
    val trimmedSourceUnits: Long,
    val transitionDiscardedSourceUnits: Long
)

internal data class AudioCatchUpDebugSnapshot(
    val codec: String, val mode: AudioCatchUpClock, val route: AudioCatchUpRoute?,
    val refill: AudioCatchUpRefill, val reason: String, val decision: String, val freshOutput: Boolean
) : AudioDiagnosticSnapshot {
    override fun lines() = listOf("event=AUDIO_Q5_CATCH_UP codec=$codec mode=$mode" +
        " route_observed_type=${route?.deviceType ?: -1} route_generation=${route?.generation ?: -1}" +
        " route_device_count=${route?.deviceCount ?: -1}" +
        " eligible=${refill.eligible} qualified=${refill.qualified} guard=$reason decision=$decision" +
        " extra_rate=${refill.extraRate} slowdown_cap_frames=${refill.slowdownCap ?: -1}" +
        " fresh_output=$freshOutput q5_frames=${refill.bufferedFrames} target_frames=${refill.targetFrames}" +
        " accepted_frames=${refill.acceptedSourceFrames} retained_source_units=${refill.retainedSourceUnits}" +
        " at_ns=${refill.atNs}")
}

internal class AudioCatchUpController(private val sampleRate: Int) {
    private var entrySince: Long? = null
    private var lastQualified: Long? = null
    private var rateAtNs = 0L
    private var exitLatched = false
    private var ordinaryExit = false
    private var previousTarget: Int? = null
    var extraRate = 0
        private set
    var slowdownCap: Int? = null
        private set

    private val exitFrames = sampleRate * 150 / 1000

    fun observe(nowNs: Long, qualified: Boolean, frames: Int, target: Int, freshOutput: Boolean) {
        if (!qualified || lastQualified?.let { nowNs - it !in 0..100_000_000 } == true) {
            cancel()
            if (!qualified) return
        }
        lastQualified = nowNs
        val raised = previousTarget?.let { target > it } == true
        if (target <= exitFrames || raised) {
            slowdownCap = null
            ordinaryExit = false
        }
        previousTarget = target
        val scaled = frames * 1000L
        val entry = sampleRate * 180L
        if (extraRate == 0) {
            if (scaled < entry) entrySince = null
            else if (freshOutput) {
                val since = entrySince
                if (since == null) entrySince = nowNs
                else if (nowNs - since >= 100_000_000) {
                    extraRate = 300
                    rateAtNs = nowNs
                    entrySince = null
                    ordinaryExit = false
                }
            }
            return
        }
        if (scaled <= sampleRate * 150L) exitLatched = true
        val requested = if (exitLatched) 0 else
            300 + ((scaled - entry).coerceIn(0, sampleRate * 170L) * 700 / (sampleRate * 170L)).toInt()
        val elapsed = nowNs - rateAtNs
        val step = (elapsed.coerceIn(0, 100_000_000) / 500_000).toInt()
        if (step == 0) return
        extraRate += (requested - extraRate).coerceIn(-step, step)
        rateAtNs = nowNs
        if (extraRate == 0) {
            exitLatched = false
            ordinaryExit = target > exitFrames && !raised
        }
    }

    fun nominalSettled() {
        if (ordinaryExit) slowdownCap = exitFrames
        ordinaryExit = false
    }

    fun cancel() {
        extraRate = 0
        exitLatched = false
        entrySince = null
        lastQualified = null
        ordinaryExit = false
        slowdownCap = null
        previousTarget = null
    }
}

internal data class AudioCatchUpPadding(
    val timing: AudioOutputTiming, val acceptedSourceFrames: Int, val silenceEnd: Long
) {
    fun hasReserve(nowNs: Long, uncertaintyNs: Long): Boolean {
        val at = timing.positionAtNs ?: return false
        val age = nowNs - at
        if (age !in 0..100_000_000 || timing.consumedFrames < silenceEnd || timing.bufferFrames < 2) return false
        val rate = timing.sampleRate
        val consumed = ((age + uncertaintyNs) * rate + 999_999_999) / 1_000_000_000
        val reserve = timing.submittedFrames - timing.consumedFrames + acceptedSourceFrames - consumed
        return reserve * 1000 >= minOf(rate * 10L, timing.bufferFrames * 500L)
    }
}
