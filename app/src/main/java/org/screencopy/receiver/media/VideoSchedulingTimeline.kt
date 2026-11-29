package org.screencopy.receiver.media

import java.util.concurrent.atomic.AtomicReference

internal data class AudioVideoPrediction(
    val atNs: Long,
    val remainingNs: Long,
    val sampleRate: Int,
    val speed: Float,
    val presentedFrames: Long,
    val estimatedFrames: Long,
    val consumedFrames: Long,
    val presentation: AudioPresentationTimeline.Projection
) {
    fun sourceSampleUs(nowNs: Long): Long? {
        val elapsedNs = nowNs - atNs
        if (elapsedNs !in 0..remainingNs) return null
        val frames = (elapsedNs * sampleRate / 1_000_000_000.0 * speed).toLong()
        val estimate = estimatedFrames + minOf(frames, consumedFrames - estimatedFrames)
        return presentation(maxOf(presentedFrames, estimate))
    }
}

internal data class AudioVideoSnapshot(
    val epoch: Long,
    val revision: Long,
    val observation: SourceTimestampObservation?,
    val observationSequence: Long,
    val timing: AudioOutputTiming?,
    val appliedOffsetUs: Long?,
    val correction: AudioClockCorrection?,
    val evidence: AudioClockObservation?,
    val mapping: AudioSourceClock.Projection?,
    val prediction: AudioVideoPrediction?,
    val recovering: Boolean
)

internal data class VideoRefreshClaim(val epoch: Long, val serial: Long, val submissionSerial: Long)

/** Owns video scheduling state; reads only the audio publisher's immutable value. */
internal class VideoSchedulingTimeline(
    internal val audioLed: Boolean,
    private val snapshots: AtomicReference<AudioVideoSnapshot>,
    private val nanoTime: () -> Long
) {
    private var basePtsUs: Long? = null
    private var baseNs = 0L
    private var lastPositionUs: Long? = null
    private data class RefreshState(
        val submittedEpoch: Long? = null,
        val submissionSerial: Long = 0,
        val refreshNeeded: Boolean = false,
        val refreshSerial: Long = 0,
        val pendingRefresh: VideoRefreshClaim? = null,
        val refreshInFlightEpoch: Long? = null,
        val awaitingSubmission: Boolean = false,
        val retryAfterNs: Long = 0
    )
    private val refresh = AtomicReference(RefreshState())

    private fun available(snapshot: AudioVideoSnapshot) = !snapshot.recovering && snapshot.observation != null

    private fun detectRetirement(state: RefreshState, snapshot: AudioVideoSnapshot): RefreshState =
        if (state.submittedEpoch?.let { !available(snapshot) || it != snapshot.epoch } == true ||
            state.refreshInFlightEpoch?.let { !available(snapshot) || it != snapshot.epoch } == true)
            state.copy(refreshNeeded = true)
        else state

    fun holdOutput(): Boolean {
        if (!audioLed) return false
        while (true) {
            val previous = refresh.get()
            val snapshot = snapshots.get()
            val state = detectRetirement(previous, snapshot)
            if (state == previous || refresh.compareAndSet(previous, state))
                return !available(snapshot) || state.refreshNeeded || state.refreshInFlightEpoch != null
        }
    }

    fun discardedWhileHeld() {
        if (audioLed) refresh.updateAndGet {
            if (it.refreshInFlightEpoch == null || !available(snapshots.get()))
                it.copy(refreshNeeded = true) else it
        }
    }

    fun refreshAfterDiscard() {
        // A recovered picture may still be ahead of audio; wait for its submission before another refresh.
        if (audioLed) refresh.updateAndGet {
            if (it.refreshInFlightEpoch == null && !it.awaitingSubmission)
                it.copy(refreshNeeded = true) else it
        }
    }

    fun awaitingRecoveredPicture(): Boolean = audioLed && refresh.get().let {
        it.awaitingSubmission && it.refreshInFlightEpoch == null && !it.refreshNeeded
    }

    fun submitted(epoch: Long?) {
        if (audioLed && epoch != null) {
            refresh.updateAndGet {
                it.copy(submittedEpoch = epoch, submissionSerial = it.submissionSerial + 1,
                    awaitingSubmission = it.refreshInFlightEpoch != null)
            }
        }
    }

    fun claimRefresh(): VideoRefreshClaim? {
        if (!audioLed) return null
        while (true) {
            val previous = refresh.get()
            val snapshot = snapshots.get()
            val state = detectRetirement(previous, snapshot)
            if (!state.refreshNeeded || !available(snapshot) || state.pendingRefresh != null ||
                state.refreshInFlightEpoch != null || nanoTime() < state.retryAfterNs) {
                if (state == previous || refresh.compareAndSet(previous, state)) return null
                continue
            }
            val claim = VideoRefreshClaim(snapshot.epoch, state.refreshSerial + 1, state.submissionSerial)
            if (refresh.compareAndSet(previous, state.copy(refreshSerial = claim.serial, pendingRefresh = claim)))
                return claim
        }
    }

    fun finishRefresh(claim: VideoRefreshClaim, requested: Boolean) {
        refresh.updateAndGet { state ->
            if (state.pendingRefresh != claim) state
            else if (requested) {
                val snapshot = snapshots.get()
                state.copy(pendingRefresh = null, refreshInFlightEpoch = claim.epoch,
                    refreshNeeded = !available(snapshot) || snapshot.epoch != claim.epoch,
                    submittedEpoch = if (state.submissionSerial == claim.submissionSerial) null else state.submittedEpoch,
                    awaitingSubmission = true, retryAfterNs = 0)
            } else state.copy(pendingRefresh = null, refreshNeeded = true,
                retryAfterNs = nanoTime() + 100_000_000L)
        }
    }

    fun recoveryCompleted() {
        refresh.updateAndGet {
            if (it.refreshInFlightEpoch == null) it
            else detectRetirement(it, snapshots.get()).copy(refreshInFlightEpoch = null)
        }
    }

    @Synchronized fun anchorVideo(ptsUs: Long) {
        require(ptsUs >= 0)
        if (!audioLed && basePtsUs == null) {
            basePtsUs = ptsUs
            baseNs = nanoTime()
        }
    }

    @Synchronized fun schedule(ptsUs: Long): VideoSchedulingClock {
        require(ptsUs >= 0)
        if (!audioLed) {
            val now = nanoTime()
            val raw = basePtsUs?.let { it + (now - baseNs) / 1000 }
            val position = raw?.let { maxOf(it, lastPositionUs ?: it) }
            if (position != null) lastPositionUs = position
            return VideoSchedulingClock(position?.let { ptsUs - it }, now, 0,
                if (position == null) "UNAVAILABLE" else "MONOTONIC", position, raw,
                null, null, null, null, null, null, false)
        }
        while (true) {
            val now = nanoTime()
            val snapshot = snapshots.get()
            val observed = if (!snapshot.recovering) snapshot.observation else null
            val raw = observed?.let {
                snapshot.prediction?.sourceSampleUs(now)?.let { sample ->
                    snapshot.mapping?.projected(sample)
                } ?: it.ptsUs
            }
            // A retirement or replacement during calculation cannot publish the old epoch's result.
            if (snapshots.get().epoch != snapshot.epoch) continue
            val position = raw?.let { maxOf(it, lastPositionUs ?: it) }
            if (position != null) lastPositionUs = position
            return VideoSchedulingClock(position?.let { ptsUs - it }, now, snapshot.revision,
                if (position == null) "UNAVAILABLE" else "CACHED_AUDIO",
                position, raw,
                observed?.let { snapshot.observationSequence }, observed?.observedAtNs,
                if (observed != null) snapshot.timing?.clockSource else null,
                if (observed != null) snapshot.timing?.timestampAgeUs else null,
                if (observed != null) snapshot.appliedOffsetUs else null,
                if (observed != null) snapshot.correction else null,
                snapshot.recovering, if (observed != null) snapshot.evidence else null,
                if (observed != null) snapshot.epoch else null)
        }
    }

    fun revision(): Long = if (audioLed) snapshots.get().revision else 0

    fun isCurrent(epoch: Long?): Boolean = !audioLed ||
        epoch != null && snapshots.get().let { it.epoch == epoch && !it.recovering && it.observation != null }
}
