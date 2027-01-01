package org.screencopy.receiver.media

import kotlin.math.abs

data class AudioRegulationDiagnostic(
    val bufferedFrames: Int, val targetFrames: Int, val limitFrames: Int,
    val averageFrames: Double, val speed: Float, val sourceFrames: Long,
    val silenceFrames: Long, val droppedFrames: Long, val recoveries: Long,
    val compensationSamples: Int = 0, val compensationDistance: Int = 0,
    val adaptiveEnabled: Boolean = false, val arrivalJitterUs: Long = 0,
    val arrivalSamples: Int = 0, val stressEpisodes: Int = 0, val arrivalJitterAvailable: Boolean = false
) {
    fun logMessage() = "event=AUDIO_REGULATION buffered_frames=$bufferedFrames target_frames=$targetFrames" +
        " limit_frames=$limitFrames average_frames=${averageFrames.toLong()} equivalent_speed=$speed" +
        " compensation_samples=$compensationSamples compensation_distance=$compensationDistance native_speed=1.0" +
        " source_frames=$sourceFrames inserted_silence_frames=$silenceFrames dropped_output_frames=$droppedFrames" +
        " source_recoveries=$recoveries adaptive=$adaptiveEnabled arrival_jitter_us=$arrivalJitterUs" +
        " arrival_jitter_available=$arrivalJitterAvailable arrival_samples=$arrivalSamples stress_episodes=$stressEpisodes"
}

internal data class AudioChunk(val samples: ShortArray, val offset: Int, val frames: Int, val ptsUs: Long)
internal data class AudioCompensation(val samples: Int, val distance: Int)

data class AudioArrivalJitterDiagnostic(val jitterUs: Long, val peakUs: Long, val samples: Int,
    val ignored: Int, val available: Boolean = false)

/**
 * Worker-local estimator. Arrival is a receiver monotonic timestamp; PTS is only used to remove
 * source cadence. Invalid comparisons clear the timeline's baseline and recent evidence; Opus
 * source reordering only prevents a cadence comparison for that pair.
 */
internal class AudioPtsArrivalJitterEstimator(private val allowPtsReordering: Boolean = false) {
    enum class ObservationResult { BASELINE, SAMPLE, DISCONTINUITY }

    companion object {
        private const val WINDOW_NS = 2_000_000_000L
    }
    private data class Observation(val arrivalNs: Long, val lateUs: Long)
    private var previousArrivalNs: Long? = null
    private var previousPtsUs: Long? = null
    private var envelopeUs = 0.0
    private val recent = ArrayDeque<Observation>()
    private var samples = 0
    private var ignored = 0

    fun observe(arrivalNs: Long, ptsUs: Long): ObservationResult {
        if (arrivalNs < 0 || ptsUs < 0) {
            resetBaseline()
            ignored++
            return ObservationResult.DISCONTINUITY
        }
        val oldArrival = previousArrivalNs
        val oldPts = previousPtsUs
        if (oldArrival == null || oldPts == null) {
            previousArrivalNs = arrivalNs
            previousPtsUs = ptsUs
            return ObservationResult.BASELINE
        }
        val arrivalUs = (arrivalNs - oldArrival) / 1000
        val ptsDeltaUs = ptsUs - oldPts
        if (arrivalUs <= 0 || arrivalUs > 2_000_000L || ptsDeltaUs > 500_000L ||
            ptsDeltaUs <= 0 && !allowPtsReordering) {
            resetBaseline()
            ignored++
            return ObservationResult.DISCONTINUITY
        }
        previousArrivalNs = arrivalNs
        previousPtsUs = ptsUs
        ageOut(arrivalNs)
        if (ptsDeltaUs <= 0) return ObservationResult.BASELINE
        val lateUs = (arrivalUs - ptsDeltaUs).coerceIn(0L, 500_000L)
        envelopeUs += (lateUs - envelopeUs) / 4.0
        if (lateUs == 0L) envelopeUs = maxOf(0.0, envelopeUs - 250.0)
        recent.addLast(Observation(arrivalNs, lateUs))
        samples++
        return ObservationResult.SAMPLE
    }

    fun diagnostic() = AudioArrivalJitterDiagnostic(
        kotlin.math.ceil(maxOf(envelopeUs, recent.maxOfOrNull { it.lateUs }?.times(0.5) ?: 0.0)).toLong(),
        recent.maxOfOrNull { it.lateUs } ?: 0, samples, ignored, recent.isNotEmpty())

    fun clear() {
        resetBaseline()
        samples = 0
        ignored = 0
    }

    fun ageOut(nowNs: Long) {
        while (recent.isNotEmpty() && nowNs - recent.first().arrivalNs > WINDOW_NS)
            recent.removeFirst()
        if (recent.isEmpty()) envelopeUs = 0.0
    }

    private fun resetBaseline() {
        previousArrivalNs = null
        previousPtsUs = null
        envelopeUs = 0.0
        recent.clear()
    }
}

data class AudioAdaptiveBufferDiagnostic(val enabled: Boolean, val targetMs: Int, val limitMs: Int,
    val arrival: AudioArrivalJitterDiagnostic, val stressEpisodes: Int)

/** Worker-local pressure control and independent arrival/stress diagnostics. */
internal class AudioAdaptiveBufferController(private val rate: Int, allowPtsReordering: Boolean = false) {
    companion object {
        const val MIN_TARGET_MS = 50
        const val MAX_TARGET_MS = 500
        private const val STEP_MS = 25
        private const val FAST_STEP_MS = 100
        private const val FAST_STEP_FLOOR_MS = 150
        private const val EPISODE_DEBOUNCE_NS = 500_000_000L
        private const val EPISODE_WINDOW_NS = 2_000_000_000L
        private const val REQUIRED_EPISODES = 3
        private const val COOLDOWN_NS = 30_000_000_000L
        private const val OBSERVATION_NS = 100_000_000L
        private const val PROGRESS_NS = 250_000_000L
        private const val ACTIVITY_NS = 250_000_000L
        private const val SOFT_PRESSURE_NS = 40_000_000L
        private const val NANOS_PER_SECOND = 1_000_000_000L
    }
    private val estimator = AudioPtsArrivalJitterEstimator(allowPtsReordering)
    private var targetMs = MIN_TARGET_MS
    private val stressEpisodes = ArrayDeque<Long>()
    private var lastStressNs = Long.MIN_VALUE
    private var eligibleSince: Long? = null
    private var headAtNs: Long? = null
    private var headFrames: Long? = null
    private var advancedAtNs: Long? = null
    private var headDeficitFrameNs = 0L
    private var lastHeadBurstFrames = 0L
    private var activityAtNs: Long? = null
    private var softPressureSince: Long? = null

    val targetFrames get() = frames(targetMs)
    val limitFrames get() = ceiling(targetMs)

    private fun frames(ms: Int) = (rate.toLong() * ms / 1000).toInt()
    private fun ceiling(ms: Int): Int {
        val target = frames(ms)
        return target + target / 10 + frames(60)
    }
    private fun reserve(ms: Int) = (rate.toLong() * ms + 999) / 1000

    fun observeArrival(arrivalNs: Long, ptsUs: Long) {
        if (estimator.observe(arrivalNs, ptsUs) == AudioPtsArrivalJitterEstimator.ObservationResult.DISCONTINUITY) {
            stressEpisodes.clear()
            lastStressNs = Long.MIN_VALUE
        }
    }

    fun evidence(nowNs: Long, stress: Boolean) {
        estimator.ageOut(nowNs)
        while (stressEpisodes.isNotEmpty() && nowNs - stressEpisodes.first() > EPISODE_WINDOW_NS)
            stressEpisodes.removeFirst()
        if (stress) {
            if (lastStressNs == Long.MIN_VALUE || nowNs - lastStressNs >= EPISODE_DEBOUNCE_NS) {
                lastStressNs = nowNs
                if (stressEpisodes.size == REQUIRED_EPISODES) stressEpisodes.removeFirst()
                stressEpisodes.addLast(nowNs)
            }
        }
    }

    private fun recent(nowNs: Long, atNs: Long?, maxAgeNs: Long) =
        atNs != null && nowNs >= atNs && nowNs - atNs <= maxAgeNs

    private fun expireActivity(nowNs: Long) {
        if (!recent(nowNs, activityAtNs, ACTIVITY_NS)) eligibleSince = null
    }

    private fun qualified(nowNs: Long, active: Boolean): Boolean =
        active && headProgressIsRecent(nowNs) && recent(nowNs, activityAtNs, ACTIVITY_NS)

    fun headProgressIsRecent(nowNs: Long): Boolean =
        recent(nowNs, headAtNs, OBSERVATION_NS) && recent(nowNs, advancedAtNs, PROGRESS_NS)

    private fun roundUpHeadFrames(frameNs: Long) =
        frameNs / NANOS_PER_SECOND + if (frameNs % NANOS_PER_SECOND == 0L) 0 else 1

    private fun remainingHeadDeficit(surplusFramesRoundedUp: Long, expectedFrameNs: Long): Long {
        if (surplusFramesRoundedUp == 0L) return headDeficitFrameNs
        // Split the surplus before multiplying so even a large head jump can be compared safely.
        val wholeFrames = surplusFramesRoundedUp - 1
        if (wholeFrames > headDeficitFrameNs / NANOS_PER_SECOND) return 0L
        val partialFrameNs = NANOS_PER_SECOND - expectedFrameNs % NANOS_PER_SECOND
        return (headDeficitFrameNs - wholeFrames * NANOS_PER_SECOND - partialFrameNs).coerceAtLeast(0L)
    }

    fun catchUpHeadMarginFrames(): Long? {
        if (advancedAtNs == null) return null
        return maxOf(roundUpHeadFrames(headDeficitFrameNs), lastHeadBurstFrames)
    }

    fun observeHead(nowNs: Long, timing: AudioOutputTiming, active: Boolean) {
        expireActivity(nowNs)
        val at = timing.headObservationAtNs
        val previousAt = headAtNs
        val previousHead = headFrames
        if (!active || timing.virtualDiscard) {
            resetObservations()
            return
        }
        if (timing.consumedFrames < 0 || timing.consumedFrames > timing.submittedFrames ||
            at == null || !recent(nowNs, at, OBSERVATION_NS)) {
            resetHead()
            return
        }
        val discontinuity = previousAt != null && (at < previousAt || at - previousAt > OBSERVATION_NS) ||
            previousHead != null && timing.consumedFrames < previousHead
        if (discontinuity) resetHead()
        else {
            if (!recent(nowNs, advancedAtNs, PROGRESS_NS)) eligibleSince = null
            if (previousAt != null && previousHead != null) {
                val expectedFrameNs = (at - previousAt) * rate
                val advanced = timing.consumedFrames - previousHead
                val surplus = (advanced - expectedFrameNs / NANOS_PER_SECOND).coerceAtLeast(0L)
                // Only a flat head adds lag; ordinary oscillator skew during progress does not.
                headDeficitFrameNs = when {
                    timing.consumedFrames == timing.submittedFrames -> 0L // A confirmed empty client queue has no hidden consumption.
                    advanced == 0L -> minOf(headDeficitFrameNs, Long.MAX_VALUE - expectedFrameNs) + expectedFrameNs
                    else -> remainingHeadDeficit(surplus, expectedFrameNs)
                }
                if (advanced > 0) {
                    lastHeadBurstFrames = surplus
                    advancedAtNs = at
                }
            }
        }
        headAtNs = at
        headFrames = timing.consumedFrames
        if (!qualified(nowNs, active))
            eligibleSince = null
        else if (eligibleSince == null) eligibleSince = nowNs
    }

    fun acceptedBatch(nowNs: Long, active: Boolean, projectedFrames: Long, hasOutput: Boolean) {
        expireActivity(nowNs)
        activityAtNs = nowNs
        observeResidual(nowNs, active, projectedFrames, canIncrease = hasOutput, canDecrease = hasOutput)
    }

    fun observeResidual(nowNs: Long, active: Boolean, frames: Long,
        canIncrease: Boolean = false, canDecrease: Boolean = false) {
        expireActivity(nowNs)
        if (!qualified(nowNs, active)) {
            eligibleSince = null
            softPressureSince = null
            return
        }
        if (frames + reserve(25) > limitFrames) {
            eligibleSince = null
            val since = softPressureSince ?: nowNs.also { softPressureSince = it }
            if (canIncrease && (frames > limitFrames || nowNs - since >= SOFT_PRESSURE_NS)) {
                while (targetMs < MAX_TARGET_MS && frames + reserve(25) > limitFrames)
                    targetMs = minOf(MAX_TARGET_MS, targetMs * 2)
                softPressureSince = null
            }
            return
        }
        softPressureSince = null
        val since = eligibleSince
        if (since == null) eligibleSince = nowNs
        else if (canDecrease && targetMs > MIN_TARGET_MS && nowNs - since >= COOLDOWN_NS) {
            val fast = targetMs > FAST_STEP_FLOOR_MS
            val floor = if (fast) FAST_STEP_FLOOR_MS else MIN_TARGET_MS
            val maxStep = if (fast) FAST_STEP_MS else STEP_MS
            val requiredFrames = frames + reserve(30)
            for (decrement in maxStep downTo STEP_MS step STEP_MS) {
                val candidate = maxOf(floor, targetMs - decrement)
                if (requiredFrames <= ceiling(candidate)) {
                    targetMs = candidate
                    eligibleSince = null
                    break
                }
            }
        }
    }

    fun clipped() { eligibleSince = null; softPressureSince = null }

    private fun resetHead() {
        eligibleSince = null
        headAtNs = null
        headFrames = null
        advancedAtNs = null
        headDeficitFrameNs = 0
        lastHeadBurstFrames = 0
        softPressureSince = null
    }

    fun resetObservations() {
        resetHead()
        activityAtNs = null
    }

    fun diagnostic() = AudioAdaptiveBufferDiagnostic(true, targetMs, limitFrames * 1000 / rate,
        estimator.diagnostic(), stressEpisodes.size)

    fun clear() {
        targetMs = MIN_TARGET_MS
        estimator.clear()
        stressEpisodes.clear()
        lastStressNs = Long.MIN_VALUE
        resetObservations()
    }
}

/** Atomic window rollover keeps playback independent of the panel sampler. */
internal class PcmBufferPeak {
    internal data class Window(val epoch: Long, val current: Int, val peak: Int)
    private val state = java.util.concurrent.atomic.AtomicReference(Window(0, 0, 0))

    fun record(epoch: Long, current: Int) {
        state.updateAndGet { previous ->
            when {
                epoch > previous.epoch -> Window(epoch, current, maxOf(previous.current, current))
                epoch == 0L -> previous.copy(current = current)
                else -> previous.copy(current = current, peak = maxOf(previous.peak, current))
            }
        }
    }

    fun reset(epoch: Long) {
        state.updateAndGet { Window(maxOf(it.epoch, epoch), 0, 0) }
    }

    fun sample(epoch: Long): Window {
        while (true) {
            val previous = state.get()
            val current = if (epoch > previous.epoch) Window(epoch, previous.current, previous.current) else previous
            if (state.compareAndSet(previous, current.copy(peak = current.current))) return current
        }
    }
}

internal class AudioPcmCharge(val bytes: Int) {
    private var references = 0
    val retained: Boolean get() = references > 0
    init { require(bytes > 0) }
    fun retain() { references++ }
    fun release() {
        check(references > 0)
        references--
    }
}

/** Decoded FIFO only: compressed packets always retain their codec dependencies. */
internal class AudioRegulator(private val rate: Int, private val channels: Int, allowPtsReordering: Boolean = false,
    private val statisticsEpoch: () -> Long = { 0L }) {
    private data class Entry(val samples: ShortArray, val slice: TrimmedAudio, val sourceUnits: Long,
        val originalStartUnits: Long?, val stretched: StretchedSource?, val charge: AudioPcmCharge?,
        val region: Long? = 0, var used: Int = 0) {
        fun accountedThrough(frames: Int) =
            stretched?.accountedThrough(frames, slice.frames) ?: (frames * sourceUnits / slice.frames)
        fun positionThrough(frames: Int): Long = stretched?.position?.let {
            frames * (it.end - it.start) / slice.frames
        } ?: accountedThrough(frames)
    }
    private val queue = ArrayDeque<Entry>()
    private val adaptive = AudioAdaptiveBufferController(rate, allowPtsReordering)
    var targetFrames = adaptive.targetFrames
        private set
    private val startupLimit = targetFrames + rate * 10 / 1000
    var bufferedFrames = 0
        private set
    internal val pcmBufferPeak = PcmBufferPeak()
    var started = false
        private set
    private var average = targetFrames.toDouble()
    private var convertedSinceCorrection = 0L
    private var compensating = false
    private var empty = false
    private var source = 0L
    private var silence = 0L
    private var dropped = 0L
    internal val discardedFrames: Long get() = dropped
    var discardedSourceUnits = 0L
        private set
    private var recoveries = 0L
    private var speed = 1f
    private var lastCompensation = AudioCompensation(0, 0)
    private var previousRefillNs = Long.MIN_VALUE
    private var previousPaddingFrames = 0L
    private data class StagedBatch(val active: Boolean, val hasOutput: Boolean)
    private var stagedBatch: StagedBatch? = null
    val hasStagedBatch get() = stagedBatch != null
    private val conversionBound = maxConvertedPcmFrames(rate).toLong()
    private val preservedLimit get() = targetFrames + conversionBound
    val canStageBatch get() = bufferedFrames <= maxOf(limit().toLong(), preservedLimit)

    init { require(rate in 1..96000 && channels in 1..2) }
    fun observeArrival(arrivalNs: Long, ptsUs: Long) {
        adaptive.observeArrival(arrivalNs, ptsUs)
    }
    fun observeRefill(nowNs: Long, paddingFrames: Long, pcmFrames: Int, q1Busy: Boolean) {
        if (previousRefillNs != Long.MIN_VALUE) {
            val gap = nowNs - previousRefillNs
            val lowPadding = paddingFrames < rate * 5L / 1000
            val refillGap = gap >= 20_000_000 && previousPaddingFrames <= rate * 10L / 1000 &&
                lowPadding && pcmFrames == 0
            adaptive.evidence(nowNs, refillGap || lowPadding && pcmFrames == 0 && q1Busy)
        }
        previousRefillNs = nowNs
        previousPaddingFrames = paddingFrames
    }
    fun observeUnderrun(nowNs: Long) {
        if (bufferedFrames == 0) adaptive.evidence(nowNs, stress = true)
    }
    private fun updateTarget() { targetFrames = adaptive.targetFrames }
    fun observeHead(nowNs: Long, timing: AudioOutputTiming, active: Boolean) =
        adaptive.observeHead(nowNs, timing, active)
    fun headProgressIsRecent(nowNs: Long) = adaptive.headProgressIsRecent(nowNs)
    fun catchUpHeadMarginFrames() = adaptive.catchUpHeadMarginFrames()

    fun stageBatch(samples: ShortArray, spans: List<MappedPcm>, active: Boolean,
        charge: AudioPcmCharge? = null) {
        check(stagedBatch == null) { "A converted audio batch is already staged" }
        val total = spans.sumOf { it.frames.toLong() }
        check(total <= conversionBound) { "Converted audio batch exceeded its bound" }
        check(canStageBatch) { "Audio backlog exceeded its bounded window" }
        // Recovery can end with a live suffix above the steady ceiling. Retain only
        // that bounded remainder plus one conversion until native refill settles it.
        val maximum = maxOf(limit().toLong(), bufferedFrames.toLong()) + conversionBound
        check(bufferedFrames.toLong() + total <= maximum) { "Staged audio exceeded its bounded window" }
        stagedBatch = StagedBatch(active, total > 0)
        for (span in spans) {
            offer(samples, TrimmedAudio(span.offsetFrames, span.frames, span.ptsUs), span.sourceUnits,
                observe = false, stage = true, originalStartUnits = span.originalStartUnits,
                stretched = span.stretched, charge = charge, region = span.region)
        }
    }

    fun finishRefill(nowNs: Long, active: Boolean, driftEnabled: Boolean = true): AudioCompensation? {
        val batch = stagedBatch
        stagedBatch = null
        if (batch != null)
            adaptive.acceptedBatch(nowNs, batch.active && active, bufferedFrames.toLong(), batch.hasOutput)
        else adaptive.observeResidual(nowNs, active, bufferedFrames.toLong())
        updateTarget()
        val excess = (bufferedFrames - limit()).coerceAtLeast(0)
        if (batch?.hasOutput == true && excess > 0) trimExcess(excess)
        return if (driftEnabled && batch != null) compensationIfDue() else null
    }

    fun offerBatch(samples: ShortArray, spans: List<MappedPcm>, nowNs: Long, active: Boolean,
        preserve: Boolean) {
        val total = spans.sumOf { it.frames.toLong() }
        adaptive.acceptedBatch(nowNs, active && started && !preserve,
            bufferedFrames.toLong() + total, total > 0)
        updateTarget()
        for (span in spans) {
            offer(samples, TrimmedAudio(span.offsetFrames, span.frames, span.ptsUs), span.sourceUnits,
                observe = false, preserve = preserve, originalStartUnits = span.originalStartUnits,
                stretched = span.stretched, region = span.region)
        }
    }

    fun resetAdaptation() {
        adaptive.clear()
        updateTarget()
    }
    fun offer(samples: ShortArray, slice: TrimmedAudio,
        sourceUnits: Long = slice.frames * 1_000_000L, observe: Boolean = true, preserve: Boolean = false,
        originalStartUnits: Long? = Math.multiplyExact(slice.audiblePtsUs, rate.toLong()),
        stage: Boolean = false, stretched: StretchedSource? = null, charge: AudioPcmCharge? = null,
        region: Long? = 0) {
        require(slice.skipFrames >= 0 && slice.frames > 0 &&
            (slice.skipFrames.toLong() + slice.frames) * channels <= samples.size)
        require(sourceUnits >= 0)
        if (preserve) check(bufferedFrames.toLong() + slice.frames <= preservedLimit) {
            "Preserved audio exceeded its bounded converted-frame window"
        }
        charge?.retain()
        queue.addLast(Entry(samples, slice, sourceUnits, originalStartUnits, stretched, charge, region))
        bufferedFrames += slice.frames
        pcmBufferPeak.record(statisticsEpoch(), bufferedFrames)
        val excess = if (preserve || stage) 0 else (bufferedFrames - limit()).coerceAtLeast(0)
        if (excess > 0) trimExcess(excess)
        if (!started && bufferedFrames >= targetFrames) started = true
        if (observe && started) average += (bufferedFrames - average) / 128
    }
    fun peek(maxFrames: Int): AudioChunk? {
        require(maxFrames > 0)
        if (!started || queue.isEmpty()) return null
        val first = queue.first()
        return AudioChunk(first.samples, (first.slice.skipFrames + first.used) * channels,
            minOf(maxFrames, first.slice.frames - first.used),
            first.stretched?.position?.let { (it.start + first.positionThrough(first.used)) / rate }
                ?: (first.slice.audiblePtsUs + first.positionThrough(first.used) / rate))
    }
    fun sourceUnits(frames: Int): Long {
        val first = queue.first()
        require(frames in 1..first.slice.frames - first.used)
        return first.accountedThrough(first.used + frames) - first.accountedThrough(first.used)
    }
    fun originalSourceStartUnits(): Long? {
        val first = queue.first()
        return first.originalStartUnits?.let {
            Math.addExact(it, first.used * first.sourceUnits / first.slice.frames)
        }
    }
    fun stretchedWrite(): StretchedWrite? {
        val first = queue.first()
        return first.stretched?.let { StretchedWrite(it, first.used, first.slice.frames) }
    }
    fun sourceRegion(): Long? = queue.first().region
    fun startAfterPreroll() { started = true }
    fun take(maxFrames: Int): AudioChunk? = peek(maxFrames)?.also { discard(it.frames) }
    fun consumed(frames: Int) {
        require(frames in 1..bufferedFrames)
        discard(frames)
        sourceWritten(frames)
    }
    fun sourceWritten(frames: Int) {
        require(frames > 0)
        source += frames
        if (empty) { recoveries++; empty = false }
    }
    fun insertedSilence(frames: Int, nowNs: Long = System.nanoTime()) {
        require(frames > 0)
        silence += frames
        if (started) {
            empty = true
            average += frames
        }
        adaptive.evidence(nowNs, stress = true)
    }
    fun converted(inputFrames: Int, outputFrames: Int, deferCompensation: Boolean = false): AudioCompensation? {
        require(inputFrames > 0 && outputFrames >= 0)
        average = (average + outputFrames - inputFrames).coerceAtLeast(0.0)
        if (started) average += (bufferedFrames - average) / 128
        convertedSinceCorrection += outputFrames
        return if (deferCompensation) null else compensationIfDue()
    }

    fun rebaseDrift() {
        average = bufferedFrames.toDouble()
        convertedSinceCorrection = 0
        compensating = false
        speed = 1f
        lastCompensation = AudioCompensation(0, 0)
    }

    internal fun compensationIfDue(slowdownCap: Int? = null): AudioCompensation? {
        if (convertedSinceCorrection < rate || !started) return null
        convertedSinceCorrection %= rate
        var difference = targetFrames - average
        if (difference > 0 && slowdownCap != null)
            difference = (minOf(targetFrames, slowdownCap) - average).coerceAtLeast(0.0)
        val deadband = rate * (if (compensating) 1 else 4) / 1000.0
        if (abs(difference) < deadband || difference < 0 && bufferedFrames < targetFrames) difference = 0.0
        val distance = rate * 4
        val correction = difference.coerceIn(-distance / 50.0, distance / 50.0).toInt()
        speed = 1f - correction.toFloat() / distance
        compensating = correction != 0
        return AudioCompensation(correction, if (compensating) distance else 0).also { lastCompensation = it }
    }
    fun diagnostic(): AudioRegulationDiagnostic {
        val state = adaptive.diagnostic()
        return AudioRegulationDiagnostic(bufferedFrames, targetFrames, limit(), average, speed,
            source, silence, dropped, recoveries, lastCompensation.samples, lastCompensation.distance)
            .copy(adaptiveEnabled = true, arrivalJitterUs = state.arrival.jitterUs,
                arrivalSamples = state.arrival.samples, stressEpisodes = state.stressEpisodes,
                arrivalJitterAvailable = state.arrival.available)
    }
    fun clear() {
        adaptive.clear()
        targetFrames = adaptive.targetFrames
        while (queue.isNotEmpty()) queue.removeFirst().charge?.release()
        bufferedFrames = 0
        pcmBufferPeak.reset(statisticsEpoch())
        started = false
        average = targetFrames.toDouble()
        convertedSinceCorrection = 0
        compensating = false
        empty = false
        source = 0
        silence = 0
        dropped = 0
        discardedSourceUnits = 0
        recoveries = 0
        speed = 1f
        lastCompensation = AudioCompensation(0, 0)
        previousRefillNs = Long.MIN_VALUE
        previousPaddingFrames = 0
        stagedBatch = null
    }
    private fun trimExcess(excess: Int) {
        adaptive.clipped()
        discard(excess, trimming = true)
        dropped += excess
        average = (average - excess).coerceAtLeast(0.0)
    }
    private fun limit() = if (started) adaptive.limitFrames else startupLimit + (targetFrames - rate * 50 / 1000)
    private fun discard(frames: Int, trimming: Boolean = false) {
        var remaining = frames
        while (remaining > 0) {
            val first = queue.first()
            val count = minOf(remaining, first.slice.frames - first.used)
            if (trimming) discardedSourceUnits = Math.addExact(discardedSourceUnits, sourceUnits(count))
            first.used += count
            remaining -= count
            bufferedFrames -= count
            if (first.used == first.slice.frames) queue.removeFirst().charge?.release()
        }
        pcmBufferPeak.record(statisticsEpoch(), bufferedFrames)
    }
}

/** Device frames include underrun silence; source presentation must not. */
internal class AudioPresentationTimeline(private val rate: Int, trackPlayedSource: Boolean = false) {
    internal data class Span(val deviceStart: Long, val deviceEnd: Long, val sourceStart: Long, val sourceEnd: Long)
    private val spans = ArrayDeque<Span>()
    private var deviceWritten = 0L
    private var sourceWritten = 0L
    private var sourcePresented = 0L
    private data class OriginalSpan(val start: Long, val end: Long, val sourceStart: Long, val sourceUnits: Long,
                                    val region: Long = 0, val mixed: Boolean = false, val stretch: StretchedWrite? = null,
                                    val inputRegion: Long? = 0) {
        val mapped get() = stretch != null || sourceUnits > 0
        fun schedulingUnits(frame: Long): Long {
            val through = frame - start
            return stretch?.schedulingThrough(through.toInt()) ?: (sourceStart + through * sourceUnits / (end - start))
        }
    }
    private val original = ArrayDeque<OriginalSpan>()
    private var playedSourceSpans = if (trackPlayedSource) ArrayDeque<OriginalSpan>() else null
    private var playedSourceRegion = 0L
    private var playedSourceEndUnits: Long? = null
    private var lastDevicePoint: PlayedSourcePoint? = null
    private val proofSpans = ArrayDeque<OriginalSpan>()
    private var proofComplete = false
    private var exactMapping = true
    internal data class Coverage(val startUnits: Long, val endUnits: Long)
    private var originalPresentedStart: Long? = null
    private var originalPresentedEnd: Long? = null
    private var hadGap = false
    @Synchronized fun disableDiscardMapping() {
        exactMapping = false
        original.clear()
        originalPresentedStart = null
        originalPresentedEnd = null
    }
    internal data class SourceObservation(val coverage: Pair<Coverage, Boolean>?, val point: PlayedSourcePoint?,
                                          val unmapped: Boolean = false)

    private fun qualifiedDeviceFrame(timing: AudioOutputTiming, nowNs: Long): Long? {
        val stamp = timing.timestampAtNs ?: return null
        return timing.qualifiedTimestampFrames?.takeIf {
            !timing.virtualDiscard && timing.clockSource == AudioClockSource.TIMESTAMP &&
                nowNs - stamp in 0..AudioPosition.TIMESTAMP_VALID_NS && it in 1..deviceWritten
        }
    }

    @Synchronized fun retainDeviceBracket(timing: AudioOutputTiming, nowNs: Long): Boolean {
        val frame = qualifiedDeviceFrame(timing, nowNs)
        val span = frame?.let { playedSourceSpans?.firstOrNull { span -> span.end >= frame } }
        val previous = lastDevicePoint
        if (span != null && frame > span.start && span.mapped && span.inputRegion != null && previous != null &&
            previous.region == span.region && previous.inputRegion == span.inputRegion) {
            val stamp = checkNotNull(timing.timestampAtNs)
            val left = previous.deviceFrame
            if (left == frame && previous.timestampNs == stamp) {
                return true
            } else if (left != null && frame > left &&
                nowNs - previous.timestampNs in 0..AudioPosition.TIMESTAMP_VALID_NS) {
                val between = playedSourceSpans?.filter { it.start < frame && it.end > left }.orEmpty()
                if (between.firstOrNull()?.start?.let { it <= left } == true &&
                    between.last().end >= frame &&
                    between.all { it.mapped && it.region == span.region && it.inputRegion == span.inputRegion } &&
                    DeviceFrameBracket.matchesCadence(frame - left, rate, stamp - previous.timestampNs)) return true
            }
        }
        lastDevicePoint = null
        return false
    }

    @Synchronized fun observeSource(timing: AudioOutputTiming, nowNs: Long,
                                    mapDeviceFrames: Boolean = false): SourceObservation {
        val coverage = discardCoverageLocked(timing)
        val history = playedSourceSpans
        val frame = qualifiedDeviceFrame(timing, nowNs)
        val stamp = timing.timestampAtNs
        if (history == null || frame == null || stamp == null) {
            lastDevicePoint = null
            return SourceObservation(coverage, null)
        }
        val previous = lastDevicePoint.takeIf { mapDeviceFrames }
        if (previous != null && previous.deviceFrame == frame && previous.timestampNs == stamp)
            return SourceObservation(coverage, previous)
        val previousFrame = previous?.deviceFrame
        val between = if (previous != null && previousFrame != null && previousFrame < frame &&
            nowNs - previous.timestampNs in 0..AudioPosition.TIMESTAMP_VALID_NS &&
            stamp - previous.timestampNs in 1..DeviceFrameBracket.MAX_GAP_NS)
            history.asSequence().takeWhile { it.start < frame }.filter { it.end > previousFrame }.toList()
        else emptyList()
        // Use the last handed-off position at a boundary, not the next unplayed span.
        while (history.firstOrNull()?.let { it.end < frame } == true) history.removeFirst()
        val span = history.firstOrNull()
        if (span == null || frame <= span.start || !span.mapped) {
            lastDevicePoint = null
            return SourceObservation(coverage, null, unmapped = true)
        }
        val ptsUs = span.schedulingUnits(frame) / rate
        val bracket = if (previous != null && previousFrame != null && span.inputRegion != null &&
            previous.region == span.region &&
            between.firstOrNull()?.start?.let { it <= previousFrame } == true &&
            previous.inputRegion == span.inputRegion && between.last().end >= frame &&
            between.all { it.mapped && it.region == span.region && it.inputRegion == span.inputRegion }) {
            val leftPtsUs = previous.ptsUs
            val sampleRate = rate
            DeviceFrameBracket(previousFrame, frame, previous.timestampNs, sampleRate) { target ->
                if (target == previousFrame) leftPtsUs
                else {
                    val match = between.binarySearchBy(target) { it.end }
                    between[if (match >= 0) match else -match - 1].schedulingUnits(target) / sampleRate
                }
            }.takeIf { it.matchesCadence(stamp - previous.timestampNs) }
        } else null
        val point = PlayedSourcePoint(ptsUs, stamp, span.region, frame.takeIf { mapDeviceFrames }, bracket,
            span.inputRegion)
        lastDevicePoint = point.takeIf { mapDeviceFrames }
        return SourceObservation(coverage, point)
    }

    @Synchronized fun discardCoverage(timing: AudioOutputTiming,
                                      disablePlayedSource: Boolean = false,
                                      resetDeviceBracket: Boolean = false): Pair<Coverage, Boolean>? {
        if (disablePlayedSource) playedSourceSpans = null
        if (disablePlayedSource || resetDeviceBracket) lastDevicePoint = null
        return discardCoverageLocked(timing)
    }

    private fun discardCoverageLocked(timing: AudioOutputTiming): Pair<Coverage, Boolean>? {
        val frame = timing.qualifiedTimestampFrames ?: return null
        if (!exactMapping || timing.virtualDiscard || timing.clockSource != AudioClockSource.TIMESTAMP || frame !in 1..deviceWritten)
            return null
        while (original.isNotEmpty() && original.first().end < frame) {
            val span = original.removeFirst()
            if (span.mixed) breakCoverage()
            else if (span.sourceUnits > 0) cover(span.sourceStart, span.sourceStart + span.sourceUnits)
        }
        val span = original.firstOrNull() ?: return null
        if (frame < span.start) return null
        if (span.mixed && frame > span.start) breakCoverage()
        else if (span.sourceUnits > 0) cover(span.sourceStart, span.sourceStart +
            (frame - span.start) * span.sourceUnits / (span.end - span.start))
        val start = originalPresentedStart ?: return null
        val end = originalPresentedEnd ?: return null
        return Coverage(start, end) to !hadGap
    }
    @Synchronized fun presentedSourceProof(timing: AudioOutputTiming, observedAtNs: Long? = null): Long? {
        val frame = timing.qualifiedTimestampFrames ?: return null
        if (proofComplete || timing.virtualDiscard || timing.clockSource != AudioClockSource.TIMESTAMP ||
            timing.timestampAgeUs?.let { it in 0..AudioPosition.TIMESTAMP_VALID_NS / 1000 } != true ||
            frame !in 1..deviceWritten) return null
        if (observedAtNs != null && timing.timestampAtNs != null &&
            (observedAtNs < timing.timestampAtNs ||
                observedAtNs - timing.timestampAtNs > AudioPosition.TIMESTAMP_VALID_NS)) return null
        while (proofSpans.isNotEmpty()) {
            val span = proofSpans.first()
            if (frame <= span.start) return null
            val end = span.sourceStart + (minOf(frame, span.end) - span.start) *
                span.sourceUnits / (span.end - span.start)
            val firstUs = span.sourceStart / rate + if (span.sourceStart % rate == 0L) 0 else 1
            if (end > 0 && firstUs <= (end - 1) / rate) {
                proofComplete = true
                proofSpans.clear()
                return firstUs
            }
            if (frame < span.end) return null
            proofSpans.removeFirst()
        }
        return null
    }
    private fun cover(start: Long, end: Long) {
        if (end <= start) return
        val previousEnd = originalPresentedEnd
        if (previousEnd == null || start > previousEnd) {
            if (previousEnd != null) hadGap = true
            originalPresentedStart = start
            originalPresentedEnd = end
        } else {
            originalPresentedEnd = maxOf(previousEnd, end)
        }
    }
    private fun breakCoverage() {
        hadGap = true
        originalPresentedStart = null
        originalPresentedEnd = null
    }
    @Synchronized fun write(source: Boolean, channels: Int, frames: Int,
        sourceUnits: (Int) -> Long = { it * 1_000_000L },
        originalSourceStartUnits: Long? = null, stretched: StretchedWrite? = null,
        inputRegion: Long? = 0, operation: () -> Int): Int {
        val samples = operation()
        check(samples >= 0) { "AudioTrack write failed ($samples)" }
        check(samples <= frames * channels && samples % channels == 0) { "AudioTrack returned an invalid sample count" }
        if (samples > 0) {
            val accepted = samples / channels
            val units = if (source) sourceUnits(accepted) else 0
            if (!proofComplete && source && units > 0 && originalSourceStartUnits != null && stretched == null) {
                if (proofSpans.size >= rate / 4 + 2) proofSpans.removeFirst()
                proofSpans.addLast(OriginalSpan(deviceWritten, deviceWritten + accepted,
                    originalSourceStartUnits, units))
            }
            if (exactMapping) {
                if ((source && originalSourceStartUnits == null && stretched == null) || original.size >= rate / 4 + 2)
                    disableDiscardMapping()
                else original.addLast(OriginalSpan(deviceWritten, deviceWritten + accepted,
                    originalSourceStartUnits ?: 0, if (stretched == null) units else 0, mixed = stretched != null))
            }
            playedSourceSpans?.let {
                val mappedStart = stretched?.continuityStart()
                    ?: originalSourceStartUnits?.takeIf { source && units > 0 }
                // Match input continuity: integer-us wire PTS can differ by less than one microsecond.
                if (mappedStart == null ||
                    playedSourceEndUnits?.let { end -> abs(end - mappedStart) >= rate } == true)
                    playedSourceRegion++
                playedSourceEndUnits = stretched?.continuityEnd(accepted)
                    ?: mappedStart?.let { start -> Math.addExact(start, units) }
                if (it.size >= rate / 4 + 2) it.removeFirst()
                it.addLast(OriginalSpan(deviceWritten, deviceWritten + accepted,
                    originalSourceStartUnits ?: 0, if (originalSourceStartUnits != null) units else 0,
                    playedSourceRegion, stretch = stretched, inputRegion = inputRegion))
            }
            submittedUnits(accepted, units)
        }
        return samples
    }
    @Synchronized fun presentedUs(position: () -> Long): Long = presentedUs(position())
    @Synchronized fun submitted(frames: Int, source: Boolean) {
        submittedUnits(frames, if (source) frames * 1_000_000L else 0)
    }
    private fun submittedUnits(frames: Int, units: Long) {
        require(frames > 0)
        require(units >= 0)
        if (spans.size >= rate / 4 + 2) throw PlaybackException("Audio presentation history exceeded its bound", "CONGESTION")
        val endDevice = Math.addExact(deviceWritten, frames.toLong())
        val endSource = Math.addExact(sourceWritten, units)
        spans.addLast(Span(deviceWritten, endDevice, sourceWritten, endSource))
        deviceWritten = endDevice
        sourceWritten = endSource
    }
    @Synchronized fun presentedUs(deviceFrames: Long): Long {
        require(deviceFrames in 0..deviceWritten)
        while (spans.isNotEmpty() && spans.first().deviceEnd <= deviceFrames) {
            sourcePresented = maxOf(sourcePresented, spans.removeFirst().sourceEnd)
        }
        spans.firstOrNull()?.let {
            val current = it.sourceStart + (deviceFrames - it.deviceStart) *
                (it.sourceEnd - it.sourceStart) / (it.deviceEnd - it.deviceStart)
            sourcePresented = maxOf(sourcePresented, current)
        }
        return sourcePresented / rate
    }
    internal class Projection internal constructor(
        private val rate: Int, private val floor: Long, private val limit: Long, spans: List<Span>
    ) : (Long) -> Long {
        private val history = spans.toList()

        override fun invoke(deviceFrames: Long): Long {
            require(deviceFrames in 0..limit)
            var units = floor
            for (span in history) {
                if (deviceFrames >= span.deviceEnd) units = maxOf(units, span.sourceEnd)
                else {
                    if (deviceFrames >= span.deviceStart)
                        units = maxOf(units, span.sourceStart + (deviceFrames - span.deviceStart) *
                            (span.sourceEnd - span.sourceStart) / (span.deviceEnd - span.deviceStart))
                    break
                }
            }
            return units / rate
        }
    }
    @Synchronized fun projection(): Projection = Projection(rate, sourcePresented, deviceWritten, spans)
    @Synchronized fun clear() {
        spans.clear()
        deviceWritten = 0
        sourceWritten = 0
        sourcePresented = 0
        original.clear()
        playedSourceSpans?.clear()
        lastDevicePoint = null
        playedSourceRegion++
        playedSourceEndUnits = null
        proofSpans.clear()
        proofComplete = false
        exactMapping = true
        originalPresentedStart = null
        originalPresentedEnd = null
        hadGap = false
    }
}
