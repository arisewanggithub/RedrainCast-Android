package org.screencopy.receiver.media

import java.util.concurrent.atomic.AtomicReference

/** One session-wide publication. Lane install/retirement and render admission share this order. */
internal class AudioLedPresentation {
    private companion object { const val MAX_SKEW_US = 50_000L }
    private data class State(val video: Any? = null, val audio: Any? = null,
                             val source: PlayedSourcePoint? = null, val progress: PlayedSourcePoint? = null,
                             val stopped: Boolean = false, val videoClosed: Boolean = false)
    private val state = AtomicReference(State())

    fun install(track: Int, worker: Any) {
        state.updateAndGet {
            if (it.stopped) it else if (track == 1) {
                if (it.videoClosed) it else it.copy(video = worker)
            }
            else it.copy(audio = worker, source = null, progress = null)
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
                track == 2 && it.audio === worker -> it.copy(audio = null, source = null, progress = null)
                else -> it
            }
        }
    }

    fun stop() { state.set(State(stopped = true)) }

    fun invalidate(audio: Any) {
        state.updateAndGet { if (it.audio === audio && it.source != null) it.copy(source = null) else it }
    }

    fun publish(audio: Any, source: PlayedSourcePoint) {
        state.updateAndGet {
            val previous = it.progress
            if (it.audio !== audio || previous != null &&
                (source.ptsUs <= previous.ptsUs || source.timestampNs <= previous.timestampNs)) it
            else it.copy(source = source, progress = source)
        }
    }

    enum class Mode { AUDIO, INDEPENDENT, RECOVERY }
    data class Decision(val mode: Mode, val delayUs: Long) {
        val due: Boolean get() = delayUs <= 0
    }

    private fun decide(current: State, ptsUs: Long, independent: VideoSchedulingClock, now: Long, recovery: Boolean,
                       first: Boolean): Decision {
        if (recovery) return Decision(Mode.RECOVERY, 0)
        val source = current.source?.takeIf { now - it.timestampNs in 0..AudioPosition.TIMESTAMP_VALID_NS }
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
        if (!first && (fallbackLatenessUs ?: Long.MIN_VALUE) <
            MAX_SKEW_US + AudioPosition.TIMESTAMP_VALID_NS / 1000) return false
        // Both pictures are measured against the same clock observation.
        return decision.mode == mode && decision.delayUs < 0 && nextPtsUs > heldPtsUs &&
            advanceUs <= -decision.delayUs &&
            state.compareAndSet(current, current.copy())
    }

    /** A successful CAS orders this call before any competing publication or owner retirement. */
    fun admit(video: Any, ptsUs: Long, scheduledMode: Mode, recovery: Boolean, first: Boolean,
              independent: VideoSchedulingClock, ownerCurrent: () -> Boolean, nanoTime: () -> Long): Long? {
        val current = state.get()
        if (current.video !== video || !ownerCurrent()) return null
        val now = nanoTime()
        val decision = decide(current, ptsUs, independent, now, recovery, first)
        if (decision.mode != scheduledMode || !decision.due) return null
        return now.takeIf { state.compareAndSet(current, current.copy()) }
    }
}

internal data class PlayedSourcePoint(val ptsUs: Long, val timestampNs: Long)
