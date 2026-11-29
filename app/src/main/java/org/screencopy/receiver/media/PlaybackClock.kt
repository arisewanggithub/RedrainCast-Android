package org.screencopy.receiver.media

import dev.redrain.cast.diagnostics.CausalEvidence
import dev.redrain.cast.diagnostics.TelemetryRegistry
import dev.redrain.cast.diagnostics.RemoteDiagnostics
import dev.redrain.cast.diagnostics.DiagnosticKind
import dev.redrain.cast.diagnostics.DiagnosticStage
import dev.redrain.cast.diagnostics.DiagnosticPoint
import dev.redrain.cast.diagnostics.DiagnosticAudioClockObservation
import java.util.concurrent.atomic.AtomicReference

internal data class VideoSchedulingClock(
    val delayUs: Long?, val readAtNs: Long, val mappingRevision: Long,
    val mode: String, val positionUs: Long?, val sourcePositionUs: Long?,
    val audioObservationSequence: Long?, val audioObservationAtNs: Long?,
    val audioOutputSource: AudioClockSource?, val audioTimestampAgeUs: Long?,
    val observedAppliedOffsetUs: Long?, val lastPacketCorrection: AudioClockCorrection?,
    val recoveringAudio: Boolean,
    val audioObservation: AudioClockObservation? = null,
    val audioEpoch: Long? = null
)

internal data class AudioClockObservation(
    val sequence: Long, val atNs: Long, val sampleUs: Long, val sourcePtsUs: Long,
    val timing: AudioOutputTiming?, val appliedOffsetUs: Long
)

internal data class AudioStartDecision(
    val reason: Int, val mode: Int, val targetUs: Long, val positionUs: Long?,
    val delayUs: Long?, val firstVideoUs: Long?, val releasedVideoUs: Long?,
    val waitedUs: Long, val revision: Long, val flags: Long,
    val observationAgeUs: Long? = null,
    val retainedDecodedBytes: Int = 0, val retainedDecodedPackets: Int = 0,
    val encodedQueueBytes: Int = 0, val encodedQueuePackets: Int = 0,
    val sampledAtNs: Long? = null, val queueSampledAtNs: Long? = null,
    val observationSequence: Long? = null, val observationAtNs: Long? = null,
    val observationPtsUs: Long? = null, val outputSource: AudioClockSource? = null,
    val nativeTimestampAtNs: Long? = null, val nativeTimestampFrame: Long? = null,
    val appliedOffsetUs: Long? = null, val correctionSequence: Long? = null,
    val omittedRepeats: Long = 0
)

class PlaybackClock(
    private val nanoTime: () -> Long = System::nanoTime,
    private val sleepMs: (Long) -> Unit = Thread::sleep
) {
    internal var hybridVideoSync = dev.redrain.cast.BuildConfig.DEBUG &&
        dev.redrain.cast.BuildConfig.HYBRID_AUDIO_EXPERIMENT
        set(value) { field = dev.redrain.cast.BuildConfig.DEBUG && value }
    private var basePtsUs = -1L
    private var baseNs = 0L
    private var audioPositionUs: (() -> Long)? = null
    private var audioSource: AudioSourceClock? = null
    private var virtualVideoSync: VirtualVideoSyncClock? = null
    private var lastPositionUs: Long? = null
    private data class PlayedAudioState(
        val source: AudioSourceClock, val observation: SourceTimestampObservation,
        val coverage: PlayedAudioCoverage?, val cutoffUs: Long?
    )
    @Volatile private var playedAudioState: PlayedAudioState? = null
    private val observedAudio: SourceTimestampObservation? get() = playedAudioState?.observation
    private var audioObservationSequence = 0L
    private var observedOutputTiming: AudioOutputTiming? = null
    private var observedAppliedOffsetUs: Long? = null
    private var coherentObservation: AudioClockObservation? = null
    private var lastPacketCorrection: AudioClockCorrection? = null
    private var audioProjection: ((Long) -> Long?)? = null
    private var immutableAudioProjection: AudioVideoPrediction? = null
    private var audioVideoEpoch = 0L
    private var audioVideoObserved = false
    private var publishAudioVideo = false
    private val audioVideoSnapshot = AtomicReference(AudioVideoSnapshot(0, 0, null, 0, null, null,
        null, null, null, null, false))
    private var lastVideoPositionUs: Long? = null
    private var releasedVideoUs: Long? = null
    internal fun cachedPlayedAudioSource(): Long? = observedAudio?.ptsUs
    internal fun cachedAudioDiscardCutoffUs(): Long? = playedAudioState?.cutoffUs
    internal fun cachedPlayedAudioCoverage(source: AudioSourceClock): PlayedAudioCoverage? =
        playedAudioState?.takeIf { it.source === source }?.coverage
    @Synchronized internal fun invalidateAudioDiscardCutoff(source: AudioSourceClock) {
        if (audioSource === source) playedAudioState = playedAudioState?.copy(coverage = null, cutoffUs = null)
    }
    internal fun cachedPlayedAudioObservation(): SourceTimestampObservation? = observedAudio
    @Volatile var audioExpected = false
    @Volatile internal var audioOwnsPlayback = false
    @Volatile internal var recoveryStartup = false
    private var firstVideoPtsUs: Long? = null
    private var startupAtNs: Long? = null
    private var audioStarted = false
    @Volatile private var resumingAudio = false
    private var recoveringAudio = false
    @Volatile private var audioRecoveryFloorUs: Long? = null
    private var audioRecoverySerial = 0L
    private var firstVideoAtNs: Long? = null
    private var videoPrerollEnded = false
    private var mappingRevision = 0L
    @Volatile internal var diagnosticSession = 0L
    @Volatile internal var diagnosticGeneration = 0
    internal var mappingObserved: (LongArray, Long, Int) -> Unit = { values, at, generation ->
        TelemetryRegistry.causal(diagnosticSession, CausalEvidence.Stage.MAPPING,
            generation, *values, atNs = at)
    }
    private fun modeLocked(): Long = when {
        audioSource == null -> if (basePtsUs < 0) 0 else 1
        observedAudio == null -> 2
        audioPositionUs != null -> 3
        else -> 4
    }
    private fun flagsLocked(): Long = (if (audioExpected) 1L else 0L) +
        (if (audioStarted) 2L else 0L) + (if (resumingAudio) 4L else 0L) + (if (recoveringAudio) 8L else 0L)
    private inline fun <T> mapped(reason: CausalEvidence.Mapping, block: () -> T): T {
        var transition: LongArray? = null
        var atNs = 0L
        var generation = 0
        var recoveryBase: LongArray? = null
        var recoveryObservation: AudioClockObservation? = null
        try {
            return synchronized(this) {
                val oldRevision = mappingRevision
                val oldBase = basePtsUs
                val oldNs = baseNs
                val oldMode = modeLocked()
                val oldFloor = lastPositionUs
                val oldObservation = observedAudio
                val oldCoherentObservation = coherentObservation
                try { block() } finally {
                    if (publishAudioVideo) publishAudioVideoLocked()
                    if (mappingRevision != oldRevision) {
                        atNs = nanoTime()
                        generation = diagnosticGeneration
                        if (reason == CausalEvidence.Mapping.RECOVERY_BEGIN ||
                            reason == CausalEvidence.Mapping.RECOVERY_END || reason == CausalEvidence.Mapping.DETACH) {
                            RemoteDiagnostics.recorder.audioTiming(diagnosticSession)?.takeIf { it.workEnabled }?.let {
                                // DETACH clears the observation: retain the last coherent native sample, not a new query.
                                recoveryObservation = if (reason == CausalEvidence.Mapping.DETACH)
                                    oldCoherentObservation else coherentObservation
                                recoveryBase = longArrayOf(basePtsUs, baseNs, mappingRevision)
                            }
                        }
                        transition = longArrayOf(reason.ordinal.toLong(), oldRevision, mappingRevision,
                            oldBase, oldNs, basePtsUs, baseNs, oldMode, modeLocked(), oldFloor ?: -1,
                            lastPositionUs ?: -1, observedAudio?.ptsUs ?: -1, observedAudio?.observedAtNs ?: -1,
                            flagsLocked(), audioObservationSequence,
                            oldObservation?.ptsUs ?: -1, oldObservation?.observedAtNs ?: -1,
                            lastPacketCorrection?.beforeOffsetUs ?: -1, lastPacketCorrection?.afterOffsetUs ?: -1,
                            lastPacketCorrection?.sequence ?: 0)
                    }
                }
            }
        } finally {
            transition?.let { mappingObserved(it, atNs, generation) }
            recoveryBase?.let { base ->
                RemoteDiagnostics.recorder.observe("receiver", diagnosticSession, DiagnosticKind.AUDIO_OUTPUT,
                    when (reason) {
                        CausalEvidence.Mapping.RECOVERY_BEGIN -> DiagnosticStage.CONFIG
                        CausalEvidence.Mapping.RECOVERY_END -> DiagnosticStage.SETTLED
                        else -> DiagnosticStage.RESET
                    }, 2, generation, pts = base[0], cutoff = base[1], count = base[2],
                    point = DiagnosticPoint.RECOVERY,
                    metadata = recoveryObservation?.let(::DiagnosticAudioClockObservation))
            }
        }
    }
    @Synchronized internal fun mappingRevision(): Long = mappingRevision

    @Synchronized internal fun videoTimeline(audioLed: Boolean): VideoSchedulingTimeline {
        if (audioLed) {
            publishAudioVideo = true
            publishAudioVideoLocked()
        }
        return VideoSchedulingTimeline(audioLed, audioVideoSnapshot, nanoTime)
    }

    private fun publishAudioVideoLocked() {
        val source = audioSource
        val observation = observedAudio.takeIf { source != null && audioVideoObserved }
        audioVideoSnapshot.set(AudioVideoSnapshot(audioVideoEpoch, mappingRevision, observation,
            audioObservationSequence, observedOutputTiming, observedAppliedOffsetUs, lastPacketCorrection,
            coherentObservation, source?.projection(), immutableAudioProjection, recoveringAudio))
    }

    fun anchorVideo(ptsUs: Long) = mapped(CausalEvidence.Mapping.VIDEO_ANCHOR) {
        if (audioOwnsPlayback) return@mapped
        if (firstVideoPtsUs == null) {
            firstVideoPtsUs = ptsUs
            firstVideoAtNs = nanoTime()
        }
        noteMedia()
        if (!audioExpected) anchor(ptsUs)
    }

    @Synchronized
    fun noteAudioPacket() = noteMedia()

    @Synchronized
    fun checkStartup() {
        if (!recoveryStartup && !recoveringAudio && audioExpected && !audioStarted &&
            startupAtNs?.let { nanoTime() - it >= 3_000_000_000L } == true)
            throw PlaybackException("Audio/video startup did not complete within three seconds")
    }

    fun prepareAudio(slice: TrimmedAudio): TrimmedAudio = mapped(CausalEvidence.Mapping.PREPARE) {
        if (audioOwnsPlayback) {
            if (slice.frames > 0 && (!audioStarted || resumingAudio)) {
                basePtsUs = slice.audiblePtsUs
                baseNs = nanoTime()
                lastPositionUs = null
                mappingRevision++
            }
            return@mapped slice
        }
        if (!audioExpected || audioStarted) return@mapped slice
        if (!resumingAudio) checkStartup()
        if (slice.frames > 0 && basePtsUs < 0) {
            basePtsUs = slice.audiblePtsUs
            baseNs = nanoTime() + 50_000_000L
            mappingRevision++
        }
        slice
    }

    internal fun beginAudioRecovery(serial: Long? = null) = mapped(CausalEvidence.Mapping.RECOVERY_BEGIN) {
        if (serial != null) {
            if (serial <= audioRecoverySerial) return@mapped
            audioRecoverySerial = serial
        }
        if (audioOwnsPlayback && !recoveringAudio) audioRecoveryFloorUs = observedAudio?.ptsUs
        audioProjection = null
        immutableAudioProjection = null
        audioVideoEpoch = Math.incrementExact(audioVideoEpoch)
        audioVideoObserved = false
        mappingRevision++
        recoveringAudio = true
        resumingAudio = true
        if (!audioOwnsPlayback && basePtsUs < 0) firstVideoPtsUs?.let {
            basePtsUs = it
            baseNs = checkNotNull(firstVideoAtNs)
        }
    }

    internal fun endAudioRecovery(serial: Long? = null) = mapped(CausalEvidence.Mapping.RECOVERY_END) {
        if (serial != null && serial != audioRecoverySerial) return@mapped
        audioProjection = null
        immutableAudioProjection = null
        mappingRevision++
        recoveringAudio = false
        resumingAudio = false
        audioRecoveryFloorUs = null
    }

    internal fun videoPresented(ptsUs: Long, presentationAtNs: Long = nanoTime(),
                                virtualScheduling: Boolean = false) = mapped(CausalEvidence.Mapping.VIDEO_RELEASE) {
        require(ptsUs >= 0) { "Negative video presentation timestamp" }
        if (audioOwnsPlayback) return@mapped
        releasedVideoUs = ptsUs
        if (virtualScheduling) return@mapped
        if (!recoveringAudio || audioSource != null) return@mapped
        val current = positionLocked()
        if (current == null || ptsUs > current) {
            basePtsUs = ptsUs
            baseNs = presentationAtNs
            lastPositionUs = current
            mappingRevision++
        }
    }

    @Synchronized
    fun videoDelayUs(ptsUs: Long): Long? {
        checkStartup()
        require(ptsUs >= 0) { "Negative presentation timestamp" }
        return 0
    }

    @Synchronized
    fun endVideoPreroll() { videoPrerollEnded = true }

    fun audioStartDelayUs(ptsUs: Long): Long {
        observeCallback()
        return mapped(CausalEvidence.Mapping.ANCHOR) { audioStartDelayLocked(ptsUs) }
    }

    private fun audioStartDelayLocked(ptsUs: Long): Long {
        if (audioOwnsPlayback && audioSource == null) {
            require(ptsUs >= 0) { "Negative presentation timestamp" }
            basePtsUs = ptsUs
            baseNs = nanoTime()
            lastPositionUs = null
            mappingRevision++
            return 0
        }
        anchor(ptsUs)
        val delay = Math.subtractExact(ptsUs, checkNotNull(positionLocked()))
        if (!resumingAudio && delay > 3_000_000) throw PlaybackException("Audio startup exceeds the three-second synchronization budget")
        if (!resumingAudio && delay < -250_000) throw PlaybackException("Audio arrived over 250 ms behind the presentation clock")
        return delay
    }

    fun awaitAudioStart(ptsUs: Long, running: () -> Boolean): Boolean =
        awaitAudioStartObserved(ptsUs, {}, running = running)

    internal fun awaitAudioStartObserved(ptsUs: Long, observed: (AudioStartDecision) -> Unit,
                                         waitForFuture: Boolean = true, startedAtNs: Long? = null,
                                         running: () -> Boolean): Boolean {
        val started = startedAtNs ?: nanoTime()
        var publishedAt: Long? = null
        var publishedReason = -1
        var publishedRevision = -1L
        var publishedMode = -1
        fun snapshotLocked(reason: Int, delay: Long? = null): AudioStartDecision? {
            val mode = when {
                audioSource == null -> if (basePtsUs < 0) 0 else 1
                observedAudio == null -> 2
                audioPositionUs != null -> 3
                else -> 4
            }
            val now = nanoTime()
            if (publishedReason == reason && publishedRevision == mappingRevision && publishedMode == mode &&
                publishedAt?.let { now - it < 1_000_000_000L } == true) return null
            publishedAt = now
            publishedReason = reason
            publishedRevision = mappingRevision
            publishedMode = mode
            return AudioStartDecision(reason, mode, ptsUs,
                delay?.let { ptsUs - it } ?: positionLocked(), delay, firstVideoPtsUs, releasedVideoUs,
                (now - started).coerceAtLeast(0) / 1000, mappingRevision,
                (if (audioExpected) 1L else 0L) + (if (audioStarted) 2L else 0L) +
                    (if (resumingAudio) 4L else 0L) + (if (recoveringAudio) 8L else 0L),
                observedAudio?.observedAtNs?.let { (now - it).coerceAtLeast(0) / 1000 },
                sampledAtNs = now, observationSequence = observedAudio?.let { audioObservationSequence },
                observationAtNs = observedAudio?.observedAtNs, observationPtsUs = observedAudio?.ptsUs,
                outputSource = observedOutputTiming?.clockSource,
                nativeTimestampAtNs = observedOutputTiming?.timestampAtNs,
                nativeTimestampFrame = observedOutputTiming?.timestampFramePosition,
                appliedOffsetUs = observedAppliedOffsetUs, correctionSequence = lastPacketCorrection?.sequence)
        }
        try {
            while (running()) {
                val preroll = synchronized(this) {
                    if (audioExpected && !audioStarted && !resumingAudio && basePtsUs < 0)
                        snapshotLocked(2) else null
                }
                if (preroll != null) { observed(preroll); return false }
                observeCallback()
                var reason = 0
                val snapshot = mapped(CausalEvidence.Mapping.ANCHOR) {
                    val delay = audioStartDelayLocked(ptsUs)
                    reason = when {
                        resumingAudio && delay < -250_000 -> 3
                        delay <= 0 -> 4
                        else -> 1
                    }
                    snapshotLocked(reason, delay)
                }
                snapshot?.let(observed)
                if (reason == 3) return false
                if (reason == 4) return true
                if (nanoTime() - started >= if (resumingAudio) 10_000_000_000L else 3_000_000_000L)
                    throw PlaybackException(if (resumingAudio) "Audio recovery produced no usable source audio within ten seconds"
                        else "Audio startup did not complete within three seconds",
                        if (resumingAudio) "AUDIO_FAILED" else "DECODER_FAILED")
                sleepMs(2)
                if (!waitForFuture) return false
            }
            synchronized(this) { snapshotLocked(5) }?.let(observed)
            return false
        } catch (error: Exception) {
            synchronized(this) { snapshotLocked(6) }?.let(observed)
            throw error
        }
    }

    internal fun anchorAudio(ptsUs: Long, sampleRate: Int = 48000, positionUs: () -> Long) {
        observeCallback()
        mapped(CausalEvidence.Mapping.AUDIO_ATTACH) {
            attachAudio(ptsUs, sampleRate)
            audioPositionUs = positionUs
        }
    }

    internal fun anchorObservedAudio(ptsUs: Long, sampleRate: Int): AudioSourceClock =
        mapped(CausalEvidence.Mapping.AUDIO_ATTACH) { attachAudio(ptsUs, sampleRate) }

    private fun attachAudio(ptsUs: Long, sampleRate: Int): AudioSourceClock {
        check(audioStartDelayLocked(ptsUs) <= 0) { "Audio cannot start before its source presentation time" }
        audioPositionUs = null
        audioVideoEpoch = Math.incrementExact(audioVideoEpoch)
        audioVideoObserved = false
        mappingRevision++
        return AudioSourceClock(ptsUs, sampleRate).also {
            audioSource = it
            virtualVideoSync = if (hybridVideoSync) VirtualVideoSyncClock(ptsUs, nanoTime()) else null
            playedAudioState = null
            audioProjection = null
            immutableAudioProjection = null
            observedOutputTiming = null
            observedAppliedOffsetUs = null
            coherentObservation = null
            lastPacketCorrection = null
            audioStarted = true
            resumingAudio = recoveringAudio
        }
    }

    @Synchronized
    internal fun observeAudio(source: AudioSourceClock, sampleUs: Long, observedAtNs: Long,
                              timing: AudioOutputTiming? = null,
                              retainEvidence: Boolean = true,
                              presentedSourceCutoffUs: Long? = null,
                              playedCoverage: PlayedAudioCoverage? = null,
                              presentedSourceAtFrame: ((Long) -> Long)? = null): AudioClockObservation? {
        if (audioSource !== source) return null
        val positionAtNs = timing?.positionAtNs ?: observedAtNs
        if (observedAudio?.let { positionAtNs < it.observedAtNs } == true) return null
        val observation = SourceTimestampObservation(source.current(sampleUs), positionAtNs)
        audioVideoObserved = true
        // Destructive trimming never uses the slewed sync clock or its head/projection floor.
        val qualified = timing?.virtualDiscard != true && timing?.clockSource == AudioClockSource.TIMESTAMP &&
            timing.qualifiedTimestampFrames != null
        playedAudioState = PlayedAudioState(source, observation, if (qualified) playedCoverage else null,
            if (qualified) presentedSourceCutoffUs else null)
        audioObservationSequence++
        observedOutputTiming = timing?.takeUnless { it.virtualDiscard }
        observedAppliedOffsetUs = source.appliedOffsetUs()
        coherentObservation = if (retainEvidence && timing?.virtualDiscard != true) AudioClockObservation(audioObservationSequence, positionAtNs, sampleUs,
            checkNotNull(observedAudio).ptsUs, timing, checkNotNull(observedAppliedOffsetUs)) else null
        immutableAudioProjection = null
        audioProjection = if (!recoveringAudio && timing?.virtualDiscard != true && timing?.clockSource == AudioClockSource.TIMESTAMP &&
            timing.positionAtNs != null && timing.timestampAtNs != null && timing.timestampEstimateFrames != null &&
            timing.positionAtNs <= observedAtNs && timing.sampleRate > 0 &&
            timing.positionAtNs - timing.timestampAtNs in 0..AudioPosition.TIMESTAMP_VALID_NS &&
            timing.playbackSpeed.isFinite() && timing.playbackSpeed > 0 &&
            timing.presentedFrames in 0..timing.consumedFrames &&
            timing.timestampEstimateFrames in 0..timing.consumedFrames &&
            presentedSourceAtFrame != null) {
            val atNs = timing.positionAtNs
            val remainingNs = AudioPosition.TIMESTAMP_VALID_NS - (atNs - timing.timestampAtNs)
            if (presentedSourceAtFrame is AudioPresentationTimeline.Projection) {
                immutableAudioProjection = AudioVideoPrediction(atNs, remainingNs, timing.sampleRate,
                    timing.playbackSpeed, timing.presentedFrames, timing.timestampEstimateFrames,
                    timing.consumedFrames, presentedSourceAtFrame)
            }
            val prediction: (Long) -> Long? = { nowNs ->
                val elapsedNs = nowNs - atNs
                if (elapsedNs in 0..remainingNs) {
                    val frames = (elapsedNs * timing.sampleRate / 1_000_000_000.0 * timing.playbackSpeed).toLong()
                    val estimate = timing.timestampEstimateFrames +
                        minOf(frames, timing.consumedFrames - timing.timestampEstimateFrames)
                    presentedSourceAtFrame(maxOf(timing.presentedFrames, estimate))
                } else null
            }
            prediction
        } else null
        if (publishAudioVideo) publishAudioVideoLocked()
        return coherentObservation
    }

    internal fun audioPacket(sampleUs: Long, ptsUs: Long): AudioClockCorrection? {
        val source = synchronized(this) { checkNotNull(audioSource) }
        observeCallback()
        return mapped(CausalEvidence.Mapping.PACKET) {
            check(audioSource === source) { "Audio source changed during packet observation" }
            source.packet(sampleUs, ptsUs).also {
                if (it != null) {
                    mappingRevision++
                    lastPacketCorrection = it
                }
            }
        }
    }

    @Synchronized
    internal fun audioWritten(sampleUs: Long) {
        checkNotNull(audioSource).written(sampleUs)
        virtualVideoSync?.submit(sampleUs, nanoTime())
        if (publishAudioVideo) publishAudioVideoLocked()
    }

    internal fun monotonicNs(): Long = nanoTime()

    fun detachAudio() {
        val source = synchronized(this) { audioSource }
        try {
            observeCallback()
        } finally {
            detachAudioIfCurrent(source)
        }
    }

    internal fun detachObservedAudio(source: AudioSourceClock) {
        detachAudioIfCurrent(source)
    }

    private fun detachAudioIfCurrent(source: AudioSourceClock?) {
        mapped(CausalEvidence.Mapping.DETACH) {
            if (audioSource !== source) return
            if (source != null) {
                basePtsUs = checkNotNull(positionLocked())
                baseNs = nanoTime()
            }
            resumingAudio = audioStarted || recoveringAudio
            audioPositionUs = null
            audioSource = null
            audioVideoEpoch = Math.incrementExact(audioVideoEpoch)
            audioVideoObserved = false
            virtualVideoSync = null
            if (hybridVideoSync) lastVideoPositionUs = null
            playedAudioState = null
            audioProjection = null
            immutableAudioProjection = null
            observedOutputTiming = null
            observedAppliedOffsetUs = null
            coherentObservation = null
            lastPacketCorrection = null
            mappingRevision++
        }
    }

    fun currentUs(): Long? {
        observeCallback()
        return synchronized(this) { positionLocked() }
    }

    internal fun recoveryTrimPositionUs(): Long? = if (audioOwnsPlayback) audioRecoveryFloorUs else currentUs()

    internal fun refreshAudioObservation() = observeCallback()

    @Synchronized internal fun currentUsCached(): Long? = positionLocked()

    @Synchronized
    internal fun canProveVideo(ptsUs: Long, previousObservation: SourceTimestampObservation?): Boolean {
        if (audioSource != null && (observedAudio == null || observedAudio === previousObservation)) return false
        return positionLocked()?.let { ptsUs - it >= -250_000 } != false
    }

    private fun observeCallback() {
        val (source, callback) = synchronized(this) {
            val source = audioSource ?: return
            val callback = audioPositionUs ?: return
            source to callback
        }
        val sampleUs = callback()
        observeAudio(source, sampleUs, nanoTime())
    }

    internal fun videoSchedulingClock(ptsUs: Long): VideoSchedulingClock {
        observeCallback()
        return synchronized(this) {
            val now = nanoTime()
            var raw: Long? = null
            val actual = positionLocked(now) { raw = it }
            val virtual = virtualVideoSync?.position(now)
            if (virtual != null) raw = virtual
            else audioProjection?.invoke(now)?.let { sampleUs -> raw = audioSource?.projected(sampleUs) }
            val position = raw?.let {
                maxOf(it, if (virtual == null) actual ?: it else it, lastVideoPositionUs ?: it)
                    .also { guarded -> lastVideoPositionUs = guarded }
            }
            VideoSchedulingClock(position?.let { ptsUs - it }, now, mappingRevision,
                when {
                    virtual != null -> "VIRTUAL_SYNC"
                    audioSource != null && observedAudio == null -> "AUDIO_INITIAL"
                    audioSource != null && audioPositionUs != null -> "CALLBACK_AUDIO"
                    audioSource != null -> "CACHED_AUDIO"
                    position != null -> "MONOTONIC"
                    else -> "UNAVAILABLE"
                }, position, raw,
                observedAudio?.let { audioObservationSequence }, observedAudio?.observedAtNs,
                observedOutputTiming?.clockSource, observedOutputTiming?.timestampAgeUs,
                observedAppliedOffsetUs, lastPacketCorrection, recoveringAudio, coherentObservation)
        }
    }

    private fun positionLocked(atNs: Long = nanoTime(), onSourcePosition: ((Long?) -> Unit)? = null): Long? {
        val position = audioSource?.let {
            observedAudio?.ptsUs ?: it.current(0)
        } ?: run {
            if (basePtsUs < 0) {
                onSourcePosition?.invoke(null)
                return null
            }
            basePtsUs + (atNs - baseNs) / 1000
        }
        onSourcePosition?.invoke(position)
        return maxOf(position, lastPositionUs ?: position).also { lastPositionUs = it }
    }

    fun delayUs(ptsUs: Long): Long? = currentUs()?.let { ptsUs - it }

    private fun anchor(ptsUs: Long) {
        require(ptsUs >= 0) { "Negative presentation timestamp" }
        val now = nanoTime()
        if (basePtsUs < 0) {
            basePtsUs = ptsUs
            baseNs = now
            mappingRevision++
        } else if (audioSource == null && !resumingAudio && now < baseNs && ptsUs < basePtsUs) {
            // Only initial preroll may move a future anchor to an earlier audio PTS.
            // During recovery baseNs can be a scheduled video deadline on a running timeline.
            basePtsUs = ptsUs
            mappingRevision++
        }
    }

    private fun noteMedia() {
        if (startupAtNs == null) startupAtNs = nanoTime()
    }

}
