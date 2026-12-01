package org.screencopy.receiver.media

import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

private fun orderedInterval(start: Long, end: Long): Boolean =
    end >= start && end - start >= 0

/** Immutable worker observation. Frame counts are output PCM frames, not samples. */
internal enum class AudioSummaryOutputMode { PLAYBACK_OUTPUT, VIRTUAL_DISCARD }

internal data class AudioCumulativeSnapshot(
    val producerId: String,
    val epoch: Long,
    val sampleId: Long,
    val requestId: Long,
    val generation: Int,
    val observedAtNs: Long,
    val sampleRate: Int,
    val outputMode: AudioSummaryOutputMode,
    val nativeReadAtNs: Long?,
    val nativeUnderruns: Long?,
    val nativeCounterResets: Long,
    val silenceFrames: Long,
    val silenceEpisodes: Long,
    val discardedFrames: Long,
    val zeroWrites: Long
)

/** Mutation is worker-only; requests and the latest immutable publication are thread-safe. */
internal class AudioCumulativeObservation(private val physicalPlayback: Boolean, private val sampleRate: Int) {
    private val producerId = UUID.randomUUID().toString()
    private val requests = AtomicLong()
    @Volatile private var published: AudioCumulativeSnapshot? = null
    private var epoch = 0L
    private var sampleId = 0L
    private var exhausted = false
    private var nativePrevious: Int? = null
    private var nativeReadAtNs: Long? = null
    private var nativeUnderruns = 0L
    private var nativeCounterResets = 0L
    private var silenceFrames = 0L
    private var silenceEpisodes = 0L
    private var discardedFrames = 0L
    private var zeroWrites = 0L
    private var inSilence = false
    private var publishedAtNs: Long? = null

    /** Returns a request fence, or null if request IDs are exhausted. Never waits for the worker. */
    fun request(): Long? {
        while (true) {
            val old = requests.get()
            if (old == Long.MAX_VALUE) return null
            if (requests.compareAndSet(old, old + 1)) return old + 1
        }
    }

    fun latest(): AudioCumulativeSnapshot? = published
    fun pendingRequest(): Long = requests.get()

    private fun nextEpoch() {
        if (epoch == Long.MAX_VALUE) {
            exhausted = true
            published = null
            return
        }
        epoch++
        sampleId = 0
        nativePrevious = null
        nativeReadAtNs = null
        nativeUnderruns = 0
        silenceFrames = 0
        silenceEpisodes = 0
        discardedFrames = 0
        zeroWrites = 0
    }

    private inline fun add(current: Long, amount: Long, assign: (Long) -> Unit) {
        if (exhausted || amount <= 0) return
        if (current > Long.MAX_VALUE - amount) {
            nextEpoch()
            if (!exhausted) assign(amount)
        } else assign(current + amount)
    }

    fun wrote(frames: Int, source: Boolean) {
        if (frames == 0) {
            add(zeroWrites, 1) { zeroWrites = it }
            return
        }
        if (!source) {
            add(silenceFrames, frames.toLong()) { silenceFrames = it }
            if (!inSilence) add(silenceEpisodes, 1) { silenceEpisodes = it }
        }
        inSilence = !source
    }

    fun discarded(frames: Long) {
        add(discardedFrames, frames) { discardedFrames = it }
    }

    fun discardedCounterDiscontinuity() = nextEpoch()

    fun nativeRead(count: Int, atNs: Long) {
        if (!physicalPlayback) return
        if (count < 0) {
            if (nativePrevious != null) nextEpoch()
            nativePrevious = null
            nativeReadAtNs = null
            return
        }
        if (nativeReadAtNs?.let { !orderedInterval(it, atNs) } == true ||
            publishedAtNs?.let { published?.epoch == epoch && !orderedInterval(it, atNs) } == true) nextEpoch()
        val previous = nativePrevious
        if (previous != null && count < previous) {
            nextEpoch()
            if (nativeCounterResets == Long.MAX_VALUE) {
                exhausted = true
                published = null
            } else nativeCounterResets++
        } else if (previous != null) {
            add(nativeUnderruns, count.toLong() - previous) { nativeUnderruns = it }
        }
        nativePrevious = count
        nativeReadAtNs = atNs
    }

    fun due(nowNs: Long, requestId: Long): Boolean {
        val before = publishedAtNs ?: return true
        return epoch != published?.epoch || requestId > (published?.requestId ?: 0) ||
            !orderedInterval(before, nowNs) || nowNs - before >= 5_000_000_000L
    }

    fun publish(nowNs: Long, generation: Int, requestId: Long) {
        if (exhausted) return
        if (publishedAtNs?.let { published?.epoch == epoch && !orderedInterval(it, nowNs) } == true ||
            nativeReadAtNs?.let { !orderedInterval(it, nowNs) } == true) nextEpoch()
        if (sampleId == Long.MAX_VALUE) nextEpoch()
        if (exhausted) return
        sampleId++
        publishedAtNs = nowNs
        published = AudioCumulativeSnapshot(producerId, epoch, sampleId, requestId, generation, nowNs, sampleRate,
            if (physicalPlayback) AudioSummaryOutputMode.PLAYBACK_OUTPUT else AudioSummaryOutputMode.VIRTUAL_DISCARD,
            nativeReadAtNs, nativeUnderruns.takeIf { nativeReadAtNs != null },
            nativeCounterResets, silenceFrames, silenceEpisodes, discardedFrames, zeroWrites)
    }
}

internal enum class AudioSummaryReadKind { BASELINE, DELTA, DISCONTINUITY }

internal data class AudioSummaryRead(
    val kind: AudioSummaryReadKind,
    val sample: AudioCumulativeSnapshot,
    val fromNs: Long?,
    val missedSamples: Long,
    val silenceFrames: Long?,
    val silenceEpisodes: Long?,
    val discardedFrames: Long?,
    val zeroWrites: Long?,
    val nativeFromNs: Long?,
    val nativeToNs: Long?,
    val nativeUnderruns: Long?
)

/** A capture owns its reader. Old workers must be fenced by the caller before replacement. */
internal class AudioSummaryReader(private val attachAtNs: Long) {
    private var previous: AudioCumulativeSnapshot? = null
    private var nativeBaseline: AudioCumulativeSnapshot? = null
    private var clockDiscontinuityPending = false

    fun accept(sample: AudioCumulativeSnapshot): AudioSummaryRead? {
        val before = previous
        if (before != null && sample.producerId == before.producerId &&
            sample.epoch < before.epoch) return null
        val sameEpoch = before != null && sample.producerId == before.producerId &&
            sample.epoch == before.epoch && sample.generation == before.generation
        if (sameEpoch && sample.sampleId <= before!!.sampleId) return null
        if (!orderedInterval(attachAtNs, sample.observedAtNs)) {
            if (before != null) {
                clockDiscontinuityPending = true
                nativeBaseline = null
            }
            return null
        }
        val nativeAt = sample.nativeReadAtNs
        val nativeTimeInvalid = nativeAt != null && !orderedInterval(nativeAt, sample.observedAtNs)
        val nativeRegression = nativeAt != null && nativeBaseline?.nativeReadAtNs?.let {
            !orderedInterval(it, nativeAt)
        } == true
        val valid = sameEpoch && !clockDiscontinuityPending && !nativeTimeInvalid && !nativeRegression &&
            orderedInterval(before!!.observedAtNs, sample.observedAtNs) &&
            sample.silenceFrames >= before.silenceFrames && sample.silenceEpisodes >= before.silenceEpisodes &&
            sample.discardedFrames >= before.discardedFrames && sample.zeroWrites >= before.zeroWrites
        val kind = when {
            before == null && !nativeTimeInvalid -> AudioSummaryReadKind.BASELINE
            valid -> AudioSummaryReadKind.DELTA
            else -> AudioSummaryReadKind.DISCONTINUITY
        }
        clockDiscontinuityPending = false
        if (!valid) nativeBaseline = null
        val nativeBefore = nativeBaseline
        val nativeValue = sample.nativeUnderruns
        var nativeFrom: Long? = null
        var nativeTo: Long? = null
        var nativeDelta: Long? = null
        if (nativeAt != null && nativeValue != null && !nativeTimeInvalid && orderedInterval(attachAtNs, nativeAt)) {
            if (nativeBefore != null && nativeBefore.nativeReadAtNs != null &&
                nativeBefore.nativeUnderruns != null && nativeAt > nativeBefore.nativeReadAtNs &&
                nativeValue >= nativeBefore.nativeUnderruns) {
                nativeFrom = nativeBefore.nativeReadAtNs
                nativeTo = nativeAt
                nativeDelta = nativeValue - nativeBefore.nativeUnderruns
            }
            if (nativeBefore == null || nativeAt > nativeBefore.nativeReadAtNs!!) nativeBaseline = sample
        } else if (nativeAt == null || nativeValue == null || nativeTimeInvalid) nativeBaseline = null
        previous = sample
        return AudioSummaryRead(kind, sample, before?.observedAtNs.takeIf { valid },
            if (valid) sample.sampleId - before!!.sampleId - 1 else 0,
            if (valid) sample.silenceFrames - before!!.silenceFrames else null,
            if (valid) sample.silenceEpisodes - before!!.silenceEpisodes else null,
            if (valid) sample.discardedFrames - before!!.discardedFrames else null,
            if (valid) sample.zeroWrites - before!!.zeroWrites else null,
            nativeFrom, nativeTo, nativeDelta)
    }

    /** A missing fence or source timestamp leaves the relevant STOP tail unknown. */
    fun unknownTail(stopAtNs: Long, requestId: Long?): Pair<Boolean, Boolean> {
        val sample = previous
        val acknowledged = !clockDiscontinuityPending && orderedInterval(attachAtNs, stopAtNs) &&
            requestId != null && requestId > 0 && sample != null && sample.requestId >= requestId
        return (!acknowledged || !orderedInterval(stopAtNs, sample!!.observedAtNs)) to
            (!acknowledged || sample!!.nativeReadAtNs == null || sample.nativeUnderruns == null ||
                !orderedInterval(attachAtNs, sample.nativeReadAtNs) ||
                !orderedInterval(sample.nativeReadAtNs, sample.observedAtNs) ||
                !orderedInterval(stopAtNs, sample.nativeReadAtNs))
    }
}
