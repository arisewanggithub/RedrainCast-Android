package org.screencopy.receiver.media

import java.util.concurrent.atomic.AtomicReference

/** One session-wide publication. Lane install/retirement and render admission share this order. */
internal class AudioLedPresentation(val estimated: Boolean = false,
                                    private val windowsEstimated: Boolean = false,
                                    val androidEstimated: Boolean = false) {
    private companion object {
        const val MAX_SKEW_US = 50_000L
        // Two ~40 ms native advances leave one advance of jitter room, below native freshness.
        const val MAX_ANCHOR_GAP_NS = DeviceFrameBracket.MAX_GAP_NS
        const val PRESENTATION_DELAY_NS = MAX_ANCHOR_GAP_NS
        const val MAX_HISTORY_NS = PRESENTATION_DELAY_NS + MAX_ANCHOR_GAP_NS
        const val MAX_ANCHORS = 64
    }
    private data class Anchor(val point: PlayedSourcePoint, val connects: Boolean = false)
    private data class State(val video: Any? = null, val audio: Any? = null,
                             val source: PlayedSourcePoint? = null, val progress: PlayedSourcePoint? = null,
                             val anchors: List<Anchor> = emptyList(),
                             val interpolateAndroid: Boolean = false,
                             val stopped: Boolean = false, val videoClosed: Boolean = false)
    private val state = AtomicReference(State())

    private fun interpolates(current: State) = estimated && (windowsEstimated || current.interpolateAndroid)

    fun install(track: Int, worker: Any, supportsAndroidInterpolation: Boolean = true) {
        state.updateAndGet {
            if (it.stopped) it else if (track == 1) {
                if (it.videoClosed) it else it.copy(video = worker)
            }
            else it.copy(audio = worker, source = null, progress = null, anchors = emptyList(),
                interpolateAndroid = androidEstimated && supportsAndroidInterpolation)
        }
    }

    fun closeVideo() {
        state.updateAndGet { if (it.videoClosed) it else it.copy(video = null, videoClosed = true) }
    }

    fun retire(track: Int, worker: Any?) {
        if (worker == null) return
        state.updateAndGet {
            when {
                track == 1 && it.video === worker -> it.copy(video = null)
                track == 2 && it.audio === worker ->
                    it.copy(audio = null, source = null, progress = null, anchors = emptyList(),
                        interpolateAndroid = false)
                else -> it
            }
        }
    }

    fun stop() { state.set(State(stopped = true)) }

    fun invalidate(audio: Any) {
        state.updateAndGet {
            if (it.audio === audio && it.source != null) it.copy(source = null, anchors = emptyList()) else it
        }
    }

    fun publish(audio: Any, source: PlayedSourcePoint) {
        state.updateAndGet {
            val previous = it.progress
            if (it.audio !== audio) it
            else if (previous != null && source.ptsUs == previous.ptsUs &&
                source.timestampNs == previous.timestampNs && source.region == previous.region &&
                source.inputRegion == previous.inputRegion &&
                (source.deviceFrame == previous.deviceFrame || previous.deviceFrame == null)) {
                if (previous.deviceFrame == null && source.deviceFrame != null && it.source == previous) {
                    val mapped = source.copy(bracket = null)
                    val last = it.anchors.lastOrNull()
                    it.copy(source = mapped, progress = mapped, anchors = if (last != null && last.point == previous)
                        it.anchors.dropLast(1) + last.copy(point = mapped) else it.anchors)
                } else it
            }
            else if (previous != null &&
                (source.ptsUs < previous.ptsUs || source.timestampNs <= previous.timestampNs ||
                    (source.ptsUs == previous.ptsUs && source.deviceFrame == null) ||
                    (previous.deviceFrame != null && source.deviceFrame != null &&
                        source.deviceFrame <= previous.deviceFrame))) {
                if (interpolates(it) && source != previous)
                    it.copy(source = null, anchors = emptyList()) else it
            }
            else it.copy(source = source, progress = source,
                anchors = if (interpolates(it)) appendAnchor(it.anchors, source) else emptyList())
        }
    }

    private fun appendAnchor(anchors: List<Anchor>, source: PlayedSourcePoint): List<Anchor> {
        val previous = anchors.lastOrNull()?.point ?: return listOf(Anchor(source))
        val elapsedNs = source.timestampNs - previous.timestampNs
        // A gross rate discontinuity is not a new interpolation slope. Normal SWR drift is far smaller.
        if (source.region != previous.region || source.inputRegion != previous.inputRegion ||
            elapsedNs !in 1..MAX_ANCHOR_GAP_NS)
            return listOf(Anchor(source))
        val startsDeviceMapping = previous.deviceFrame == null && source.deviceFrame != null
        if (!startsDeviceMapping && (source.deviceFrame != null || previous.deviceFrame != null)) {
            val bracket = source.bracket ?: return listOf(Anchor(source))
            if (bracket.leftFrame != previous.deviceFrame || bracket.rightFrame != source.deviceFrame ||
                !bracket.matchesCadence(elapsedNs))
                return listOf(Anchor(source))
        } else if (!startsDeviceMapping) {
            val advanceUs = source.ptsUs - previous.ptsUs
            if (advanceUs <= 0 || (!windowsEstimated && advanceUs > MAX_ANCHOR_GAP_NS / 1000) ||
                advanceUs < elapsedNs / 2000 || advanceUs > elapsedNs / 500)
                return listOf(Anchor(source))
        }
        return (anchors.dropWhile { source.timestampNs - it.point.timestampNs > MAX_HISTORY_NS } +
            Anchor(source, connects = !startsDeviceMapping))
            .takeLast(MAX_ANCHORS)
    }

    enum class Mode { AUDIO, WAIT_AUDIO, INDEPENDENT, RECOVERY }
    data class Decision(val mode: Mode, val delayUs: Long) {
        val due: Boolean get() = mode != Mode.WAIT_AUDIO && delayUs <= 0
    }

    private fun freshSource(current: State, now: Long) = current.source?.takeIf {
        now - it.timestampNs in 0..AudioPosition.TIMESTAMP_VALID_NS
    }

    private fun confirmedPosition(current: State, now: Long): Long? {
        val latest = freshSource(current, now) ?: return null
        val targetNs = now - PRESENTATION_DELAY_NS
        val anchors = current.anchors
        for (index in 1 until anchors.size) {
            val left = anchors[index - 1].point
            val right = anchors[index].point
            if (targetNs < left.timestampNs) return null
            if (targetNs > right.timestampNs) continue
            if (!anchors[index].connects) {
                if (targetNs < right.timestampNs) return null
                continue
            }
            if (now - left.timestampNs !in 0..MAX_HISTORY_NS) return null
            val elapsedNs = targetNs - left.timestampNs
            val spanNs = right.timestampNs - left.timestampNs
            right.bracket?.let { return it.resolve(elapsedNs, spanNs).coerceAtMost(latest.ptsUs) }
            return (left.ptsUs + elapsedNs * (right.ptsUs - left.ptsUs) / spanNs)
                .coerceAtMost(latest.ptsUs)
        }
        return null
    }

    fun sourceAvailable(video: Any, now: Long): Boolean =
        state.get().let {
            it.video === video && (if (interpolates(it)) confirmedPosition(it, now) != null
                else freshSource(it, now) != null)
        }

    private fun decide(current: State, ptsUs: Long, independent: VideoSchedulingClock, now: Long, recovery: Boolean,
                       first: Boolean): Decision {
        if (recovery || estimated && first) return Decision(Mode.RECOVERY, 0)
        val source = freshSource(current, now)
        if (interpolates(current)) {
            val position = confirmedPosition(current, now) ?: return Decision(Mode.WAIT_AUDIO, 0)
            return Decision(Mode.AUDIO, ptsUs - position)
        }
        if (estimated) return if (source == null) Decision(Mode.WAIT_AUDIO, 0)
            else Decision(Mode.AUDIO, ptsUs - source.ptsUs)
        val position = independent.positionUs
        if (!first && source != null && position != null &&
            independent.anchorAtNs?.let { source.timestampNs < it } != true) {
            val videoAtSampleUs = position - (independent.readAtNs - source.timestampNs) / 1000
            if (kotlin.math.abs(videoAtSampleUs - source.ptsUs) <= MAX_SKEW_US)
                return Decision(Mode.AUDIO, ptsUs - source.ptsUs)
        }
        return Decision(Mode.INDEPENDENT, independent.delayUs?.minus((now - independent.readAtNs) / 1000) ?: 0)
    }

    fun schedule(ptsUs: Long, independent: VideoSchedulingClock, recovery: Boolean, first: Boolean): Decision =
        decide(state.get(), ptsUs, independent, independent.readAtNs, recovery, first)

    fun admitCatchup(video: Any, heldPtsUs: Long, nextPtsUs: Long, independent: VideoSchedulingClock,
                     mode: Mode, first: Boolean, ownerCurrent: () -> Boolean, nanoTime: () -> Long): Boolean {
        val current = state.get()
        if (current.video !== video || !ownerCurrent()) return false
        val now = nanoTime()
        val decision = decide(current, heldPtsUs, independent, now, false, first)
        val advanceUs = nextPtsUs - heldPtsUs
        val fallbackLatenessUs = independent.delayUs?.let { (now - independent.readAtNs) / 1000 - it - advanceUs }
        // A replacement may immediately publish a sample up to the native freshness limit behind video.
        if (!estimated && !first && (fallbackLatenessUs ?: Long.MIN_VALUE) <
            MAX_SKEW_US + AudioPosition.TIMESTAMP_VALID_NS / 1000) return false
        // Both pictures are measured against the same clock observation.
        return decision.mode == mode && decision.delayUs < 0 && nextPtsUs > heldPtsUs &&
            advanceUs <= -decision.delayUs &&
            confirmAdmission(current, mode, nextPtsUs, ownerCurrent, nanoTime)
    }

    /** A successful admission is ordered against publication and retirement by the CAS. */
    fun admit(video: Any, ptsUs: Long, scheduledMode: Mode, recovery: Boolean, first: Boolean,
              independent: VideoSchedulingClock, ownerCurrent: () -> Boolean, nanoTime: () -> Long): Long? {
        val current = state.get()
        if (current.video !== video || !ownerCurrent()) return null
        val now = nanoTime()
        val decision = decide(current, ptsUs, independent, now, recovery, first)
        if (decision.mode != scheduledMode || !decision.due) return null
        return now.takeIf { confirmAdmission(current, scheduledMode, ptsUs, ownerCurrent, nanoTime) }
    }

    private fun confirmAdmission(current: State, mode: Mode, ptsUs: Long, ownerCurrent: () -> Boolean,
                                 nanoTime: () -> Long): Boolean {
        val admitted = current.copy()
        if (!state.compareAndSet(current, admitted)) return false
        if (interpolates(current) && mode == Mode.AUDIO) {
            val position = confirmedPosition(current, nanoTime()) ?: return false
            return ptsUs <= position && ownerCurrent() && state.get() === admitted
        }
        return true
    }
}

/** Immutable snapshot of accepted writes between two native DAC anchors; used only for scheduling. */
internal class DeviceFrameBracket(val leftFrame: Long, val rightFrame: Long, val leftTimestampNs: Long, rate: Int,
                                  private val positionAt: (Long) -> Long) {
    companion object {
        const val MAX_GAP_NS = 80_000_000L
        fun matchesCadence(frameAdvance: Long, rate: Int, spanNs: Long): Boolean {
            val durationNs = frameAdvance * 1_000_000_000L / rate
            return spanNs in 1..MAX_GAP_NS && durationNs in spanNs / 2..spanNs * 2
        }
    }
    private val sampleRate = rate
    fun matchesCadence(spanNs: Long) = matchesCadence(rightFrame - leftFrame, sampleRate, spanNs)
    fun resolve(elapsedNs: Long, spanNs: Long) =
        positionAt(leftFrame + elapsedNs * (rightFrame - leftFrame) / spanNs)
}

internal data class PlayedSourcePoint(val ptsUs: Long, val timestampNs: Long, val region: Long = 0,
                                     val deviceFrame: Long? = null, val bracket: DeviceFrameBracket? = null,
                                     val inputRegion: Long? = 0) {
    fun freshForCatchUp(nowNs: Long) = nowNs - timestampNs in 0..AudioPosition.TIMESTAMP_VALID_NS &&
        bracket?.let { nowNs - it.leftTimestampNs in 0..AudioPosition.TIMESTAMP_VALID_NS } == true
}

/** The video lane can wait on one AU at a time; freeze its deadline outcome across later clock changes. */
internal class ManualAudioAdmission(private val nanoTime: () -> Long = System::nanoTime) {
    private data class State(val mode: AudioLedPresentation.Mode? = null, val deadlineNs: Long? = null,
                             val heldAtDeadline: Boolean? = null)
    private val state = AtomicReference(State())
    val mode: AudioLedPresentation.Mode? get() = state.get().mode

    fun publish(mode: AudioLedPresentation.Mode?) {
        state.updateAndGet {
            if (it.mode == mode) it else {
                val held = it.heldAtDeadline ?: it.deadlineNs?.takeIf { end -> nanoTime() - end >= 0 }
                    ?.let { _ -> it.mode != null }
                it.copy(mode = mode, heldAtDeadline = held)
            }
        }
    }

    fun holdAtPressure(deadlineNs: Long, expired: Boolean): Boolean {
        if (expired) return state.get().let {
            it.deadlineNs == deadlineNs && (it.heldAtDeadline ?: (it.mode != null))
        }
        return state.updateAndGet {
            if (it.mode == null || nanoTime() - deadlineNs >= 0) it
            else it.copy(deadlineNs = deadlineNs, heldAtDeadline = null)
        }.deadlineNs == deadlineNs
    }

    fun finish() {
        state.updateAndGet { if (it.deadlineNs == null) it else it.copy(deadlineNs = null, heldAtDeadline = null) }
    }
}
