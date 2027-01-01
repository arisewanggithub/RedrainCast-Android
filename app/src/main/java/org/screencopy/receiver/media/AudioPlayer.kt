package org.screencopy.receiver.media

import dev.redrain.cast.MediaThreadDiagnostic
import dev.redrain.cast.MediaThreadRole
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import dev.redrain.cast.diagnostics.*

const val DEFAULT_AUDIO_QUEUE_SPAN_US = 250_000L
// Packet count and byte caps remain independent safety bounds.
private const val AUDIO_QUEUE_MAX_PACKETS = 512

internal class AudioCausalStartGate {
    private val resets = AtomicLong()
    private var observedReset = 0L
    private var previous: List<Long>? = null
    private var capture: String? = null
    private var generation = -1
    private var session = -1L

    fun reset() { resets.incrementAndGet() }

    fun take(session: Long, generation: Int, capture: String?, decision: AudioStartDecision): Boolean {
        val epoch = resets.get()
        if (epoch != observedReset) {
            previous = null
            observedReset = epoch
        }
        val transition = listOf(decision.reason.toLong(), decision.mode.toLong(),
            decision.targetUs, decision.revision, decision.flags)
        if (this.session == session && this.generation == generation && this.capture == capture &&
            previous == transition) return false
        this.session = session
        this.generation = generation
        this.capture = capture
        previous = transition
        return true
    }
}

/** Diagnostic callbacks must only use process-lifetime resources; reports may outlive this player. */
class AudioPlayer(
    private val format: AudioFormat,
    private val clock: PlaybackClock,
    failure: (String, String) -> Unit,
    outputFactory: () -> AudioOutput = {
        if (dev.redrain.cast.BuildConfig.DEBUG && dev.redrain.cast.BuildConfig.VIRTUAL_AUDIO_EXPERIMENT)
            VirtualDiscardAudioOutput(format.sampleRate, format.channels)
        else PlatformAudioOutput(format, failure)
    },
    private val onClockCorrection: (AudioClockCorrection) -> Unit = {},
    private val onOutputTiming: (AudioOutputTiming) -> Unit = {},
    private val onUnderrunRecovery: (AudioUnderrunDiagnostic) -> Unit = {},
    opusFactory: (AudioFormat) -> OpusPacketDecoder = { OpusDecoder(it.channels, it.outputGainQ8) },
    private val onRegulation: (AudioRegulationDiagnostic) -> Unit = {},
    private val resamplerFactory: (Int, Int) -> PcmResampler = ::FfmpegPcmResampler,
    private val onServiceDiagnostic: ((String) -> Unit)? = null,
    private val threadCpuNs: () -> Long = android.os.Debug::threadCpuTimeNanos,
    prepareThread: () -> Unit = { MediaThreadDiagnostic.report(MediaThreadRole.AUDIO) },
    audioQueueSpanUs: Long = DEFAULT_AUDIO_QUEUE_SPAN_US
) : TrackWorker("ScreenCopy-audio", 1024 * 1024, { code, detail -> failure(if (code == "DECODER_FAILED") "AUDIO_FAILED" else code, detail) },
    track = 2, prepareThread = prepareThread, maxPackets = AUDIO_QUEUE_MAX_PACKETS, maxSpanUs = audioQueueSpanUs) {
    internal var audioLedPresentation: AudioLedPresentation? = null
    private val output: AudioOutput
    internal fun supportsAudibleProof(): Boolean = output !is VirtualDiscardAudioOutput
    internal fun supportsVirtualExperimentProgress(): Boolean =
        dev.redrain.cast.BuildConfig.DEBUG && dev.redrain.cast.BuildConfig.VIRTUAL_AUDIO_EXPERIMENT &&
            output is VirtualDiscardAudioOutput
    private val opus: OpusPacketDecoder?
    private var resampler: PcmResampler
    private val audioCommit = AtomicReference<org.screencopy.receiver.protocol.AudioRecoveryCommit.Commit?>()
    private val deferredCommitApplied = CountDownLatch(1)
    private var deferredCommitDeadlineNs: Long? = null
    private var bootstrapApplied = false
    internal fun requiresAudioCommit(): Boolean = deferredCommitDeadlineNs != null
    internal fun applyAudioCommit(commit: org.screencopy.receiver.protocol.AudioRecoveryCommit.Commit): Boolean {
        if (!running.get() || workerRetirementStarted || !requiresAudioCommit()) return false
        check(audioCommit.compareAndSet(null, commit)) { "Audio COMMIT was already applied" }
        recoveryCutoffUs = commit.recoveryPtsUs
        deferredCommitApplied.countDown()
        return true
    }
    internal fun armDeferredCommit(remainingBudgetMs: Long) {
        require(remainingBudgetMs in 1..10_000 && deferredCommitDeadlineNs == null)
        deferredCommitDeadlineNs = Math.addExact(clock.monotonicNs(), remainingBudgetMs * 1_000_000)
    }
    private var resampledTimeline = ResampledAudioTimeline(format.sampleRate)
    private var contiguousSourceStartUs: Long? = null
    private var contiguousSourceEndUnits: Long? = null
    private var sourceRegion = 0L
    private val catchUpMode = format.spliceCatchUpClock()
    private val catchUpConfigured get() = catchUpMode != null && catchUpPhysicalOutput != null
    private val catchUpPhysicalOutput get() = (output as? PhysicalCatchUpOutput)
        ?.takeUnless { output is VirtualDiscardAudioOutput }
    private val catchUp = AudioCatchUpController(format.sampleRate)
    private var catchUpRoute: AudioCatchUpRoute? = null
    private var catchUpRouteInvalid = false
    private var catchUpPadding: AudioCatchUpPadding? = null
    private var catchUpDeviceScheduling = format.windowsEstimatedSourceClock
    private var catchUpMappedSource: PlayedSourcePoint? = null
    private var submittedStretchedAudio = false
    private var lastSilenceEnd = 0L
    private var stretcher: AudioBacklogStretcher? = null
    private var catchUpStorageBytes = 0
    private var catchUpOverflow: ShortArray? = null
    private var overflowCharge: AudioPcmCharge? = null
    private val catchUpQ5Charges = ArrayDeque<AudioPcmCharge>()
    private var overflowSpans = emptyList<MappedPcm>()
    private var catchUpOwnsRate = false
    private var freshCatchUpOutput = false
    private var catchUpBoundary = false
    private var catchUpDebugAtNs = Long.MIN_VALUE
    private var catchUpDebugRoute: AudioCatchUpRoute? = null
    private var catchUpEligibilityReason = "UNKNOWN"
    private var catchUpGuardReason = "UNKNOWN"
    private var deferUnstagedDrift = false
    @Volatile internal var transitionDiscardedSourceUnits = 0L
        private set
    @Volatile internal var catchUpRefill: AudioCatchUpRefill? = null
        private set
    private var catchUpTestCapture = false
    internal fun enableCatchUpRefillCaptureForTest() {
        check(firstPtsUs == null)
        catchUpTestCapture = true
    }
    @Volatile private var discardCoverage: AudioPresentationTimeline.Coverage? = null
    private var pending: DecodedAudio? = null
    private val recoveryAudio = ArrayDeque<DecodedAudio>()
    private var decodeReservation = 0
    private var recoveryStartAtNs: Long? = null
    private var reportedLateRecoveryPcm = false
    private val codedPcmEvidence = format.sourcePcmOriginUs?.let { CodedPcmEvidence(format, it) }
    internal val supportsAndroidInterpolation: Boolean
        get() = format.estimatedSourceClock && !format.windowsEstimatedSourceClock &&
            (format.codec == "pcm" || codedPcmEvidence != null)
    private var startup = StartupTrim(format.preSkip, format.sampleRate)
    private var codecWarmup = StartupTrim(0, format.sampleRate)
    @Volatile private var totalFrames = 0L
    @Volatile private var sourceWrittenUnits = 0L
    internal val sourceSubmittedUnits: Long get() = sourceWrittenUnits
    internal val sourceSubmittedFrames: Long get() = sourceWrittenUnits / 1_000_000
    internal val retainedSourceFrames: Int get() = resampledTimeline.retainedFrames
    @Volatile internal var processedSourceFrames = 0L
        private set
    @Volatile internal var staleDiscardedSourceFrames = 0L
        private set
    @Volatile private var presentedSourceUs = 0L
    @Volatile private var sourceClock: AudioSourceClock? = null
    internal fun sourcePositionUs(): Long = presentedSourceUs
    @Volatile private var firstPtsUs: Long? = null
    private val underruns = AudioUnderrunMonitor()
    private var lastUnderrunObservationNs: Long? = null
    private val regulator = AudioRegulator(format.sampleRate, format.channels, format.codec == "opus") { statisticsEpoch() }
    private val presentation: AudioPresentationTimeline
    private val outputBlockFrames = maxOf(1, format.sampleRate * 5 / 1000)
    private val silence = ShortArray(outputBlockFrames * format.channels)
    private var deviceFrames = 0L
    private var lastOutputProgressNs = 0L
    private var lastConsumedFrames = 0L
    private var stage = "STARTUP_CHECK"
        set(value) {
            field = value
            causalPhase(CausalEvidence.phases.indexOf(value).toLong())
        }
    private var lastClockEventNs: Long? = null
    private var lastLoggedOffsetUs = 0L
    private var pendingClockCorrection: AudioClockCorrection? = null
    private var lastDecodedPtsUs: Long? = null
    @Volatile internal var recoveryCutoffUs: Long? = null
    internal var onFirstSubmitted: (Long) -> Unit = {}
    @Volatile internal var onAudibleSource: (Long) -> Unit = {}
    private var audibleSourceReported = false
    internal var onPositiveSourceSubmitted: () -> Unit = {}
    internal var onRecoveryPressure: (QueuePressure) -> Unit = {}
    private var recoveryPressureReported = false
    private var submittedReported = false
    private data class AudioObservation(val atNs: Long, val epoch: Long, val value: AudioStatistics)
    @Volatile private var audioObservation: AudioObservation? = null
    @Volatile private var audioObservationGeneration = 0L
    internal val audioStatistics: AudioStatistics?
        get() = audioObservation?.takeIf { it.epoch == statisticsEpoch() }?.value
    internal fun freshAudioStatistics(nowMs: Long): AudioStatistics? {
        val observed = audioObservation ?: return null
        return observed.value.takeIf { observed.epoch == statisticsEpoch() &&
            nowMs - observed.atNs / 1_000_000 in 0..1000 }
    }
    internal fun sampleAudioStatistics(nowMs: Long, epoch: Long): AudioStatistics? {
        val generation = audioObservationGeneration
        val observed = audioObservation ?: return null
        if (observed.epoch != epoch || statisticsEpoch() != epoch ||
            nowMs - observed.atNs / 1_000_000 !in 0..1000) return null
        val window = regulator.pcmBufferPeak.sample(epoch)
        if (audioObservationGeneration != generation || statisticsEpoch() != epoch) return null
        val rate = format.sampleRate.toDouble()
        return observed.value.copy(bufferedMs = window.current * 1000.0 / rate,
            bufferedPeakMs = window.peak * 1000.0 / rate)
    }
    private var statisticsAtNs = Long.MIN_VALUE
    private var statisticsAtEpoch = 0L
    private var startupCatchup = true
    private var recoveryInputBoundary: Long? = null
    @Volatile internal var preservingRecovery = false
        private set
    @Volatile internal var recoverySourceBoundary: Long? = null
        private set
    private var cachedOutputTiming: AudioOutputTiming? = null
    private var cachedOutputAtNs = -1L
    private var cachedUnderruns = -1L
    private var outputOperation = 0L
    private var outputPoint = 0L
    private var outputCallAt = -1L
    private var outputActive = false
    private var outputCompleteAt = -1L
    private var outputDuration = -1L
    private var maxOutputDuration = -1L
    private var zeroWrites = 0L
    private var partialWrites = 0L
    private var firstZeroAt = -1L
    private var firstPartialAt = -1L
    private var lastCompletePoint = -1L
    private var trimPublished = false
    private val startEvidenceGate = AudioStartEvidenceGate()
    private val causalStartGate = AudioCausalStartGate()
    private fun recordTrim(reason: Long, before: TrimmedAudio, after: TrimmedAudio, cutoff: Long, position: Long) {
        if (trimPublished && before.audiblePtsUs == after.audiblePtsUs && before.frames == after.frames) return
        trimPublished = true
        TelemetryRegistry.causal(diagnosticSession, CausalEvidence.Stage.TRIM, diagnosticGeneration,
            reason, before.audiblePtsUs, after.audiblePtsUs, cutoff, position,
            before.frames.toLong(), after.frames.toLong(), atNs = clock.monotonicNs())
    }
    private fun outputCheckpoint(boundary: Int) {
        if (!TelemetryRegistry.has("receiver", diagnosticSession)) return
        val timing = cachedOutputTiming
        TelemetryRegistry.causal(diagnosticSession, CausalEvidence.Stage.OUTPUT, diagnosticGeneration,
            boundary.toLong(), outputOperation, outputPoint, outputCallAt, outputCompleteAt,
            outputDuration, maxOutputDuration, zeroWrites, partialWrites, firstZeroAt, firstPartialAt,
            cachedOutputAtNs, timing?.submittedFrames ?: -1, timing?.consumedFrames ?: -1,
            timing?.presentedFrames ?: -1, timing?.timestampAgeUs ?: -1,
            timing?.clockSource?.ordinal?.toLong() ?: -1, cachedUnderruns,
            lastOutputProgressNs.takeIf { it > 0 } ?: -1, lastCompletePoint, atNs = clock.monotonicNs())
    }
    private fun observedUnderrunCount(): Int =
        diagnosticCall(DiagnosticPoint.TIMING) {
            outputCheckpoint(CausalEvidence.Output.UNDERRUN_BEGIN.ordinal)
            val count = output.underrunCount
            outputCheckpoint(CausalEvidence.Output.UNDERRUN_END.ordinal)
            count
        }

    private fun readOutputTiming(checkCatchUpEvidence: Boolean = false): AudioOutputTiming {
        val timing = diagnosticCall(DiagnosticPoint.TIMING) { output.timing() }
        if (checkCatchUpEvidence && catchUpDeviceScheduling) {
            val now = clock.monotonicNs()
            if (!presentation.retainDeviceBracket(timing, now)) revokeCatchUpSource()
            else if (catchUpMappedSource?.freshForCatchUp(now) != true)
                revokeCatchUpSource(invalidateVideo = false)
        }
        return timing
    }

    private fun revokeCatchUpSource(invalidateVideo: Boolean = true) {
        catchUpMappedSource = null
        catchUpPadding = null
        catchUp.cancel()
        if (invalidateVideo) audioLedPresentation?.invalidate(this)
    }
    internal fun resetAudioStartEvidence() {
        startEvidenceGate.reset()
        causalStartGate.reset()
        TelemetryRegistry.state("receiver", diagnosticSession, 60,
            DiagnosticKind.AUDIO_OUTPUT.ordinal + 1, DiagnosticStage.SAMPLE.ordinal,
            2, diagnosticGeneration, -1, listOf(DiagnosticPoint.AUDIO_START_WAIT.ordinal.toLong(),
                0, 0, 0, -1, Long.MIN_VALUE, -1, -1, 0, -1, 0, -1, -1, -1, -1, -1, -1, -1, -1, -1))
        TelemetryRegistry.state("receiver", diagnosticSession, 63,
            DiagnosticKind.AUDIO_OUTPUT.ordinal + 1, DiagnosticStage.SAMPLE.ordinal,
            2, diagnosticGeneration, -1, listOf(DiagnosticPoint.AUDIO_START_WAIT.ordinal.toLong(),
                0, -1, 0, 0, 0, 0, -1, -1, -1, -1, -1, -1, -1, -1, Long.MIN_VALUE, 0))
    }
    internal inline fun <T> diagnosticCall(point: DiagnosticPoint, pts: Long = -1,
                                         requestedSamples: Long = -1, call: (Long) -> T): T {
        val diagnostics = PassiveObservations
        val session = diagnosticSession
        if (!TelemetryRegistry.has("receiver", session)) return call(0)
        val operation = diagnostics.operation("receiver", session)
        val outputCall = point != DiagnosticPoint.AUDIO_START_WAIT
        val parentActive = outputActive
        val parentOperation = outputOperation
        val parentPoint = outputPoint
        val parentCallAt = outputCallAt
        val callAt = if (outputCall) clock.monotonicNs() else -1
        if (outputCall) {
            outputOperation = operation
            outputPoint = point.ordinal.toLong()
            outputCallAt = callAt
            outputActive = true
            outputCheckpoint(CausalEvidence.Output.CALL_BEGIN.ordinal)
        }
        var restored = false
        try {
            diagnostics.observe("receiver", session, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN,
                2, diagnosticGeneration, operation, pts, point = point)
            val result = call(operation)
            if (result is AudioOutputTiming) {
                cachedOutputTiming = result
                cachedOutputAtNs = clock.monotonicNs()
            }
            if (outputCall) {
                outputCompleteAt = clock.monotonicNs()
                lastCompletePoint = point.ordinal.toLong()
                outputDuration = outputCompleteAt - callAt
                maxOutputDuration = maxOf(maxOutputDuration, outputDuration)
                if (point == DiagnosticPoint.WRITE && result is Int) {
                    if (result == 0) {
                        zeroWrites++
                        if (firstZeroAt < 0) firstZeroAt = outputCompleteAt
                    } else if (result > 0 && result < requestedSamples) {
                        partialWrites++
                        if (firstPartialAt < 0) firstPartialAt = outputCompleteAt
                    }
                }
                if (parentActive) {
                    outputOperation = parentOperation
                    outputPoint = parentPoint
                    outputCallAt = parentCallAt
                    restored = true
                }
                outputCheckpoint(if (parentActive) CausalEvidence.Output.CALL_BEGIN.ordinal
                    else CausalEvidence.Output.CALL_END.ordinal)
            }
            diagnostics.observe("receiver", session, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.COMPLETE,
                2, diagnosticGeneration, operation, pts, point = point,
                bytes = if (point == DiagnosticPoint.WRITE && result is Int && result >= 0) result.toLong() * 2 else -1)
            return result
        } catch (e: Exception) {
            if (outputCall) {
                outputOperation = operation
                outputPoint = point.ordinal.toLong()
                outputCallAt = callAt
                restored = false
                outputCheckpoint(CausalEvidence.Output.CALL_FAILED.ordinal)
            }
            diagnostics.observe("receiver", session, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.FAILED,
                2, diagnosticGeneration, operation, pts, reason = DiagnosticReason.FAILURE, point = point)
            throw e
        } finally {
            if (outputCall) {
                outputActive = parentActive
                if (parentActive && !restored) {
                    outputOperation = parentOperation
                    outputPoint = parentPoint
                    outputCallAt = parentCallAt
                    outputCheckpoint(CausalEvidence.Output.CALL_BEGIN.ordinal)
                }
            }
        }
    }

    private val serviceDiagnostic = AudioServiceDiagnostic(format.sampleRate)

    private val eventHistory = onServiceDiagnostic?.let { AudioEventHistory() }
    private val diagnosticReports = onServiceDiagnostic?.let { AudioDiagnosticReports.dispatcher }

    private fun <T> reportDiagnostic(value: T, callback: (T) -> Unit) {
        AudioDiagnosticReports.dispatcher.publishAction { callback(value) }
    }

    internal fun packetReceived(ptsUs: Long, bytes: Int) {
        eventHistory?.record(clock.monotonicNs(), "receive", ptsUs, bytes.toLong())
    }
    override fun packetEvent(kind: String, packet: AccessUnit, queued: Int, sequence: Long, atNs: Long) {
        eventHistory?.recordQueue(sequence, atNs, kind, packet.ptsUs, queued.toLong())
    }
    override fun packetDequeued(packet: AccessUnit) {
        packet.receiverArrivalNs?.let { regulator.observeArrival(it, packet.ptsUs) }
    }

    val decoderDescription: String
        get() = when (format.codec) {
            "opus" -> "bundled libopus 1.5.2"
            else -> "PCM s16le direct"
        } + if (output is VirtualDiscardAudioOutput)
            "; FFmpeg PCM compensation, virtual discard (no audio playback)"
        else "; FFmpeg PCM compensation, fixed AudioTrack rate"

    init {
        require(format.channels in 1..2) { "Only mono/stereo audio is supported" }
        require(format.sampleRate in listOf(8000, 12000, 16000, 24000, 32000, 44100, 48000, 96000)) { "Unsupported audio sample rate" }
        require(format.preSkip in 0..65535) { "Invalid audio pre-skip" }
        require(format.codec in setOf("opus", "pcm")) { "Unsupported audio codec ${format.codec}" }
        require(format.codec != "opus" || format.sampleRate == 48000) { "Opus output clock must be 48000 Hz" }
        output = outputFactory()
        presentation = AudioPresentationTimeline(format.sampleRate,
            (format.sourceClockQualified || format.estimatedSourceClock) && output !is VirtualDiscardAudioOutput)
        if (output is VirtualDiscardAudioOutput)
            android.util.Log.w("ScreenCopyReceiver", "event=VIRTUAL_AUDIO_EXPERIMENT mode=2 physical_playback=false pcm=discarded")
        else if ((output as? PlatformAudioOutput)?.nativeAndroid == true && dev.redrain.cast.BuildConfig.DEBUG &&
            dev.redrain.cast.BuildConfig.HYBRID_AUDIO_EXPERIMENT)
            android.util.Log.w("ScreenCopyReceiver", "event=HYBRID_AUDIO_EXPERIMENT mode=3 output=AudioTrack video_timeline=independent physical_progress=native")
        else if ((output as? PlatformAudioOutput)?.nativeAndroid == true && dev.redrain.cast.BuildConfig.DEBUG)
            android.util.Log.i("ScreenCopyReceiver", "event=AUDIO_MODE mode=1 output=AudioTrack video_timeline=independent")
        (output as? AudioTimingDiagnostic)?.timingCheckpoint = ::outputCheckpoint
        var createdResampler: PcmResampler? = null
        try {
            createdResampler = resamplerFactory(format.sampleRate, format.channels)
            resampler = createdResampler
            opus = if (format.codec == "opus") opusFactory(format) else null
        } catch (e: Exception) {
            try { createdResampler?.close() } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            try { output.close() } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            if (e.suppressed.isNotEmpty())
                throw IllegalStateException("Audio construction cleanup failed", e)
            throw e
        }
    }

    override fun step() {
        if (!running.get()) return
        measured("step") { serviceStep() }
        reportService()
    }
    override fun causalNowNs(): Long = clock.monotonicNs()


    private fun reportService(final: Boolean = false) {
        if (output is VirtualDiscardAudioOutput) return
        serviceDiagnostic.capture(clock.monotonicNs(), regulator.discardedFrames, final)?.let { report ->
            onServiceDiagnostic?.let { callback ->
                diagnosticReports?.publish(report, callback)
            }
        }
    }

    private inline fun <T> measured(operation: String, block: () -> T): T {
        val diagnostic = serviceDiagnostic
        if (!diagnostic.started && !TelemetryRegistry.has("receiver", diagnosticSession)) return block()
        val start = clock.monotonicNs()
        val cpu = if (onServiceDiagnostic != null || TelemetryRegistry.has("receiver", diagnosticSession))
            threadCpuNs() else -1
        try {
            return block()
        } finally {
            val end = clock.monotonicNs()
            val usedCpu = if (cpu >= 0) threadCpuNs() - cpu else -1
            diagnostic.duration(operation, end - start, usedCpu.coerceAtLeast(0))
            causalInterval(start, end, usedCpu, when (operation) {
                "step" -> 0; "input" -> 1; "decode" -> 2; else -> 3
            })
        }
    }

    private fun serviceStep() {
        deferredCommitDeadlineNs?.let { deadline ->
            if (deferredCommitApplied.count != 0L) {
                stage = "COMMIT_HOLD"
                val remaining = deadline - clock.monotonicNs()
                if (remaining <= 0 || !deferredCommitApplied.await(remaining, TimeUnit.NANOSECONDS))
                    throw PlaybackException("Audio COMMIT did not apply within the original recovery budget", "TIMEOUT")
                if (!running.get() || workerRetirementStarted) throw TrackStoppedException()
            }
            if (!bootstrapApplied) {
                val initial = checkNotNull(audioCommit.get()).bootstrap ==
                    org.screencopy.receiver.protocol.AudioRecoveryCommit.Bootstrap.INITIAL
                startup = StartupTrim(if (initial) format.preSkip else 0, format.sampleRate)
                val warmup = if (!initial && format.codec == "opus") format.sampleRate * 80 / 1000 else 0
                codecWarmup = StartupTrim(warmup, format.sampleRate)
                bootstrapApplied = true
            }
        }
        stage = "STARTUP_CHECK"
        clock.checkStartup()
        if (firstPtsUs == null && rejectsLateRecoveryPcm())
            recoveryStartAtNs?.let(clock::checkAudioRecoveryStartDeadline)
        if (pending != null || firstPtsUs == null && recoveryAudio.isNotEmpty()) {
            flushPending()
        }
        measured("refill") { pumpOutput(allowSilence = false) }
        if (overflowSpans.isNotEmpty()) stageCatchUpOverflow()
        else if (catchUp.extraRate == 0 && stretcher != null) takeCatchUpTail()?.let(::stageCatchUpBatch)
        if (firstPtsUs != null && recoveryAudio.isNotEmpty() &&
            regulator.bufferedFrames < regulator.targetFrames) {
            val decoded = recoveryAudio.removeFirst()
            releaseDecodedInput(decoded.samples.size * 2)
            queueRecoveryPcm(decoded.samples, decoded.slice, decoded.rawPtsUs)
        }
        recoveryQueueEmpty()
        if (regulator.hasStagedBatch) {
            // The post-decode refill must settle this bounded batch before another conversion.
        } else if ((startupCatchup || preservingRecovery) && regulator.bufferedFrames >= regulator.targetFrames) {
            stage = "STARTUP_OUTPUT_WAIT"
            Thread.sleep(2)
        } else {
            val retaining = recoveryCutoffUs != null && (firstPtsUs == null || recoveryAudio.isNotEmpty())
            val maxDecodedBytes = format.sampleRate * format.channels * 2 * 120 / 1000
            val retainedPacketCapacity = recoveryAudio.size + (if (pending != null) 1 else 0) < 256
            val capacity = !retaining || (retainedPacketCapacity &&
                reserveInputBytes(maxDecodedBytes))
            if (!capacity) {
                // Leave encoded dependencies in arrival order for admission pressure to
                // request a track-local reset, or for the source deadline to free space.
                if (!recoveryPressureReported && firstPtsUs == null && pending == null && recoveryAudio.isEmpty()) {
                    reservationPressure(maxDecodedBytes)?.let {
                        recoveryPressureReported = true
                        onRecoveryPressure(it)
                    }
                }
                Thread.sleep(2)
            } else {
                if (retaining) decodeReservation = maxDecodedBytes
                try {
                    measured("input") {
                        next { recoveryQueueEmpty() }
                    }?.let { packet ->
                        measured("decode") {
                            eventHistory?.record(clock.monotonicNs(), "decode_begin", packet.ptsUs, packet.bytes.size.toLong())
                            stage = if (opus != null) "OPUS_DECODE" else "PCM_DECODE"
                            val samples = run {
                                diagnosticCall(DiagnosticPoint.DECODE, packet.ptsUs) {
                                    opus?.decode(packet.bytes) ?: pcm16(packet.bytes)
                                }
                            }
                            validatePcmLength(samples.size * 2)
                            val priming = codedPcmEvidence?.opusOutput(packet.ptsUs,
                                samples.size / format.channels, packet.bytes, audioCommit.get()?.bootstrap)
                            validateCodedPcmTiming(priming)
                            write(samples, packet.ptsUs, priming)
                            eventHistory?.record(clock.monotonicNs(), "decode_end", packet.ptsUs, regulator.bufferedFrames.toLong())
                        }
                    }
                } finally {
                    if (decodeReservation > 0) releaseInputReservation(decodeReservation)
                    decodeReservation = 0
                }
            }
        }
        measured("refill") { pumpOutput() }
        run { observeUnderruns() }
    }

    private fun recoveryQueueEmpty() {
        if (!preservingRecovery || pending != null || recoveryAudio.isNotEmpty()) return
        val boundary = recoveryInputBoundary ?: return
        // Recovery protects the backlog present at first output, not indefinitely
        // arriving live audio. Counts also preserve Opus packets with overlapping PTS.
        if (!dequeuedThrough(boundary)) return
        if (recoverySourceBoundary == null) {
            recoverySourceBoundary = resampledTimeline.acceptedFrames
        }
        finishRecoveryPreservation()
    }

    private fun finishRecoveryPreservation() {
        val boundary = recoverySourceBoundary ?: return
        if (sourceWrittenUnits / 1_000_000 >= boundary)
            preservingRecovery = false
    }

    private fun validateCodedPcmTiming(priming: Int?) {
        if (codedPcmEvidence == null || priming != null) return
        audioLedPresentation?.invalidate(this)
        if (format.estimatedSourceClock && !format.windowsEstimatedSourceClock) return
        // An unmatched buffer cannot establish where real PCM starts or prove recovery.
        val profile = if (format.windowsEstimatedSourceClock) "Windows-v2" else "attested"
        throw PlaybackException("${format.codec.uppercase()} decoder output does not match $profile PCM timing", "AUDIO_FAILED")
    }

    private fun write(samples: ShortArray, ptsUs: Long, sourcePriming: Int? = null) {
        stage = "STARTUP_TRIM"
        if (codedPcmEvidence?.valid == false) audioLedPresentation?.invalidate(this)
        if (ptsUs < 0) throw PlaybackException("Decoded audio PTS is negative within a generation")
        if (format.codec != "opus" && lastDecodedPtsUs?.let { ptsUs < it } == true)
            throw PlaybackException("Decoded audio PTS decreased within a generation")
        lastDecodedPtsUs = ptsUs
        clock.noteAudioPacket()
        require(samples.size % format.channels == 0) { "PCM packet is not frame aligned" }
        val frames = samples.size / format.channels
        var slice = if (sourcePriming == null) {
            val defaultTrim = startup.apply(frames, ptsUs)
            val warmed = codecWarmup.apply(defaultTrim.frames, defaultTrim.audiblePtsUs)
            warmed.copy(skipFrames = defaultTrim.skipFrames + warmed.skipFrames)
        } else {
            // Both trims are prefixes of the decoded PCM; priming also warms the decoder.
            if (format.estimatedSourceClock) startup.apply(frames, ptsUs)
            val skip = maxOf(sourcePriming, codecWarmup.apply(frames, ptsUs).skipFrames)
            TrimmedAudio(skip, frames - skip, originalSourceUnits(ptsUs, skip) / format.sampleRate)
        }
        var trimReason = if (slice.audiblePtsUs != ptsUs) 0L else -1L
        var trimCutoff = if (trimReason == 0L) slice.audiblePtsUs else -1L
        recordTrim(0, TrimmedAudio(0, samples.size / format.channels, ptsUs), slice, -1, -1)
        recoveryCutoffUs?.takeUnless { requiresAudioCommit() }?.let { cutoff ->
            val position = if (firstPtsUs == null) clock.recoveryTrimPositionUs() else null
            val before = slice
            val effectiveCutoff = if (firstPtsUs == null) maxOf(cutoff, position ?: cutoff) else cutoff
            slice = trimRecoveryAudio(slice, effectiveCutoff, format.sampleRate)
            if (slice != before) {
                trimReason = 1
                trimCutoff = effectiveCutoff
            }
            recordTrim(1, before, slice, cutoff, position ?: -1)
        }
        val intervalStartUnits = originalSourceUnits(ptsUs, slice.skipFrames)
        val intervalEndUnits = Math.addExact(intervalStartUnits, slice.frames * 1_000_000L)
        if (contiguousSourceStartUs?.let { slice.audiblePtsUs < it } == true ||
            contiguousSourceEndUnits?.let { end ->
                abs(intervalStartUnits - end) >= format.sampleRate && intervalEndUnits > end
            } == true) {
            presentation.disableDiscardMapping()
            discardCoverage = null
            sourceClock?.let { clock.invalidateAudioDiscardCutoff(it) }
        }
        val coverage = discardCoverage.takeIf {
            recoveryCutoffUs == null || firstPtsUs != null && !preservingRecovery
        }
        coverage?.takeIf { intervalStartUnits >= it.startUnits }?.let {
            val cutoff = it.endUnits / format.sampleRate
            val before = slice
            val delta = (it.endUnits - intervalStartUnits).coerceAtLeast(0)
            val skip = minOf(slice.frames.toLong(), delta / 1_000_000L).toInt()
            slice = TrimmedAudio(slice.skipFrames + skip, slice.frames - skip,
                Math.addExact(slice.audiblePtsUs, skip * 1_000_000L / format.sampleRate))
            if (slice != before) {
                trimReason = 4
                trimCutoff = cutoff
                staleDiscardedSourceFrames = Math.addExact(staleDiscardedSourceFrames,
                    (before.frames - slice.frames).toLong())
                recordTrim(4, before, slice, cutoff, cutoff)
            }
        }
        if (slice.frames == 0) {
            return
        }
        if (firstPtsUs == null) {
            val decoded = DecodedAudio(samples, slice, ptsUs, trimCutoff, trimReason)
            if (recoveryCutoffUs != null) {
                val wasPending = pending != null || recoveryAudio.isNotEmpty()
                retainRecoveryAudio(decoded)
                if (!wasPending) flushPending()
            } else {
                if (pending != null) {
                    causalStartGate.reset()
                }
                pending = decoded
                flushPending()
            }
        } else if (recoveryAudio.isNotEmpty()) {
            retainRecoveryAudio(DecodedAudio(samples, slice, ptsUs, trimCutoff, trimReason))
        } else queueRecoveryPcm(samples, slice, ptsUs)
    }

    private fun retainRecoveryAudio(decoded: DecodedAudio) {
        val bytes = decoded.samples.size * 2
        check(bytes <= decodeReservation) { "Decoded recovery audio exceeded its reservation" }
        retainDecodedInput(bytes)
        decodeReservation -= bytes
        if (firstPtsUs == null && pending == null && recoveryAudio.isEmpty()) pending = decoded
        else recoveryAudio.addLast(decoded)
    }

    private fun clearPending() {
        pending?.let { if (recoveryCutoffUs != null) releaseDecodedInput(it.samples.size * 2) }
        pending = null
        causalStartGate.reset()
    }

    private fun rejectsLateRecoveryPcm() = recoveryCutoffUs != null && !requiresAudioCommit() &&
        format.codec == "pcm" && format.catchUpClock() == AudioCatchUpClock.LEGACY &&
        clock.recoveryRequiresExactCoverage()

    private fun flushPending() {
        if (pending == null && firstPtsUs == null && recoveryAudio.isNotEmpty())
            pending = recoveryAudio.removeFirst()
        var decoded = pending ?: return
        while (running.get()) {
            var gateCutoff = decoded.cutoffUs
            var gateTrimReason = decoded.trimReason
            val slice = run {
                stage = "STARTUP_SYNC"
                val fresh = recoveryCutoffUs?.takeUnless { requiresAudioCommit() }?.let { cutoff ->
                    val position = clock.recoveryTrimPositionUs()
                    val effectiveCutoff = maxOf(cutoff, position ?: cutoff)
                    trimRecoveryAudio(decoded.slice, effectiveCutoff, format.sampleRate).also {
                        if (it != decoded.slice) {
                            gateCutoff = effectiveCutoff
                            gateTrimReason = 2
                        }
                        recordTrim(2, decoded.slice, it, cutoff, position ?: -1)
                    }
                } ?: decoded.slice
                if (fresh.frames == 0) {
                    clearPending()
                    return@run null
                }
                clock.prepareAudio(fresh)
            } ?: return
            val recovering = recoveryCutoffUs != null
            if (recovering && recoveryStartAtNs == null) recoveryStartAtNs = clock.monotonicNs()
            val startResult = run {
                diagnosticCall(DiagnosticPoint.AUDIO_START_WAIT, slice.audiblePtsUs) { operation ->
                    clock.awaitAudioStartObserved(slice.audiblePtsUs, { decision ->
                        run {
                            val evidenceAt = clock.monotonicNs()
                            val omissions = startEvidenceGate.take(diagnosticGeneration, decision, evidenceAt)
                            omissions?.let { omitted ->
                                val snapshot = retentionSnapshot()
                                val observed = decision.copy(retainedDecodedBytes = snapshot.decodedBytes,
                                    retainedDecodedPackets = snapshot.decodedPackets,
                                    encodedQueueBytes = snapshot.encodedBytes, encodedQueuePackets = snapshot.encodedPackets,
                                    queueSampledAtNs = clock.monotonicNs(), omittedRepeats = omitted)
                                TelemetryRegistry.state("receiver", diagnosticSession, 63,
                                    DiagnosticKind.AUDIO_OUTPUT.ordinal + 1, DiagnosticStage.SAMPLE.ordinal,
                                    2, diagnosticGeneration, decision.targetUs, listOf(
                                        DiagnosticPoint.AUDIO_START_WAIT.ordinal.toLong(), operation,
                                        decision.observationAgeUs ?: -1, snapshot.decodedBytes.toLong(),
                                        observed.retainedDecodedPackets.toLong(), snapshot.encodedBytes.toLong(),
                                        observed.encodedQueuePackets.toLong(), decision.sampledAtNs ?: -1,
                                        observed.queueSampledAtNs ?: -1, decision.observationSequence ?: -1,
                                        decision.observationAtNs ?: -1, decision.observationPtsUs ?: -1,
                                        decision.outputSource?.ordinal?.toLong() ?: -1,
                                        decision.nativeTimestampAtNs ?: -1, decision.nativeTimestampFrame ?: -1,
                                        decision.appliedOffsetUs ?: Long.MIN_VALUE, decision.correctionSequence ?: 0))
                            }
                            val timing = cachedOutputTiming
                            TelemetryRegistry.state("receiver", diagnosticSession, 60,
                                DiagnosticKind.AUDIO_OUTPUT.ordinal + 1, DiagnosticStage.SAMPLE.ordinal,
                                2, diagnosticGeneration, decision.targetUs, listOf(
                                    DiagnosticPoint.AUDIO_START_WAIT.ordinal.toLong(), operation,
                                    decision.reason.toLong(), decision.mode.toLong(), decision.positionUs ?: -1,
                                    decision.delayUs ?: Long.MIN_VALUE, decision.firstVideoUs ?: -1,
                                    decision.releasedVideoUs ?: -1, decision.waitedUs, decision.revision, decision.flags,
                                    cachedOutputAtNs, timing?.submittedFrames ?: -1, timing?.consumedFrames ?: -1,
                                    timing?.presentedFrames ?: -1, timing?.timestampAgeUs ?: -1,
                                    timing?.clockSource?.ordinal?.toLong() ?: -1, cachedUnderruns,
                                    lastOutputProgressNs.takeIf { it > 0 } ?: -1, queuedPackets().toLong()))
                            if (TelemetryRegistry.has("receiver", diagnosticSession) &&
                                causalStartGate.take(diagnosticSession, diagnosticGeneration, null, decision)) {
                                TelemetryRegistry.causal(diagnosticSession, CausalEvidence.Stage.START, diagnosticGeneration,
                                    operation, decision.reason.toLong(), decision.mode.toLong(), decision.targetUs,
                                    decision.positionUs ?: -1, decision.delayUs ?: Long.MIN_VALUE, decision.revision,
                                    decision.flags, decision.waitedUs, decision.releasedVideoUs ?: -1,
                                    decoded.rawPtsUs, gateCutoff, gateTrimReason,
                                    atNs = clock.monotonicNs())
                            }
                        }
                    }, waitForFuture = !recovering, startedAtNs = recoveryStartAtNs,
                        enforceRecoveryDeadline = rejectsLateRecoveryPcm()) { running.get() }
                }
            }
            when (startResult) {
                PlaybackClock.AudioStartResult.STOPPED -> return
                PlaybackClock.AudioStartResult.WAITING -> if (recovering) return else continue
                PlaybackClock.AudioStartResult.TOO_LATE -> {
                    if (rejectsLateRecoveryPcm()) {
                        // RAW PCM is independently decodable and bounded to 120 ms, so an entire
                        // packet rejected by the 250 ms startup gate can leave the admission queue.
                        eventHistory?.record(clock.monotonicNs(), "recovery_late_pcm_rejected",
                            decoded.rawPtsUs, slice.frames.toLong())
                        if (!reportedLateRecoveryPcm) {
                            reportedLateRecoveryPcm = true
                            if ((output as? PlatformAudioOutput)?.nativeAndroid == true)
                                android.util.Log.w("ScreenCopyReceiver",
                                    "event=AUDIO_RECOVERY_LATE_PCM_REJECT pts_us=${decoded.rawPtsUs} frames=${slice.frames}")
                        }
                        clearPending()
                        return
                    }
                    if (recovering) return
                    continue
                }
                PlaybackClock.AudioStartResult.READY -> Unit
            }
            run {
                clearPending()
                writePcm(decoded.samples, slice, decoded.rawPtsUs)
            }
            return
        }
    }

    private fun writePcm(samples: ShortArray, slice: TrimmedAudio, rawPtsUs: Long) {
        if (slice.frames == 0) return
        val audiblePtsUs = slice.audiblePtsUs
        val starting = firstPtsUs == null
        if (starting) {
            stage = "OUTPUT_START"
            firstPtsUs = audiblePtsUs
            sourceClock = run {
                clock.anchorObservedAudio(audiblePtsUs, format.sampleRate)
            }
            preservingRecovery = recoveryCutoffUs != null
            if (preservingRecovery) recoveryInputBoundary = inputQueueBoundary()
        }
        stage = "SOURCE_MAP"
        queueResampled(samples, slice, rawPtsUs)
        if (starting) {
            stage = "OUTPUT_START"
            regulator.startAfterPreroll()
            run { output.play() }
            lastOutputProgressNs = clock.monotonicNs()
            val count = observedUnderrunCount()
            cachedUnderruns = count.toLong()
            underruns.start(count)
            serviceDiagnostic.start(lastOutputProgressNs, count)
            eventHistory?.start(count)
        }
    }

    private fun pumpOutput(allowSilence: Boolean = true): Unit = run {
        if (firstPtsUs == null || !running.get()) return@run
        stage = "OUTPUT_CLOCK"
        val timing = readOutputTiming()
        if (timing.submittedFrames != deviceFrames)
            throw AudioClockException(AudioClockDiagnostic(AudioClockFault.SUBMISSION, timing))
        if (timing.submittedFrames - timing.consumedFrames !in 0..timing.bufferFrames.toLong())
            throw AudioClockException(AudioClockDiagnostic(AudioClockFault.CLIENT_BUFFER, timing))
        val now = clock.monotonicNs()
        val playbackActive = run { observePresentation(timing, now) }
        val adaptationActive = !startupCatchup && !preservingRecovery &&
            playbackActive == true
        regulator.observeHead(now, timing, adaptationActive)
        eventHistory?.refill(now, timing.bufferedUs, regulator.bufferedFrames)
        serviceDiagnostic.beforeRefill(now,
            (timing.submittedFrames - timing.consumedFrames) * 1_000_000 / format.sampleRate,
            regulator.bufferedFrames, lastAudioAdmissionNs?.let { (now - it).coerceAtLeast(0) / 1000 })
        regulator.observeRefill(now, timing.submittedFrames - timing.consumedFrames,
            regulator.bufferedFrames, queuedPackets() > 0 || pending != null)
        val statisticsEpoch = statisticsEpoch()
        if (output !is VirtualDiscardAudioOutput && statisticsEpoch != 0L &&
            (statisticsAtEpoch != statisticsEpoch || statisticsAtNs == Long.MIN_VALUE ||
                now - statisticsAtNs >= 100_000_000)) {
            statisticsAtNs = now
            statisticsAtEpoch = statisticsEpoch
            regulator.pcmBufferPeak.record(statisticsEpoch, regulator.bufferedFrames)
            val diagnostic = regulator.diagnostic()
            val rate = format.sampleRate.toDouble()
            val source = if (timing.presentedFrames > 0) clock.cachedPlayedAudioObservation() else null
            val statistics = AudioStatistics(diagnostic.bufferedFrames * 1000.0 / rate,
                diagnostic.targetFrames * 1000.0 / rate, timing.bufferedUs / 1000.0,
                diagnostic.silenceFrames * 1000.0 / rate, diagnostic.droppedFrames * 1000.0 / rate,
                source?.ptsUs, timing.presentedUs / 1000.0, source?.observedAtNs,
                diagnostic.limitFrames * 1000.0 / rate,
                if (diagnostic.arrivalJitterAvailable) diagnostic.arrivalJitterUs / 1000.0 else null,
                diagnostic.adaptiveEnabled, requestedQ5ExtraBasisPoints = catchUp.extraRate)
            audioObservation = AudioObservation(now, statisticsEpoch, statistics)
        }
        if (timing.consumedFrames > lastConsumedFrames) lastOutputProgressNs = now
        lastConsumedFrames = timing.consumedFrames
        var available = (timing.bufferFrames - (timing.submittedFrames - timing.consumedFrames)).toInt()
        var acceptedSource = 0
        var insertedSilence = false
        var settledCatchUpBatch = false
        val pendingOutput = regulator.peek(outputBlockFrames) != null ||
            allowSilence && timing.submittedFrames - timing.consumedFrames < outputBlockFrames
        // Service the writable native capacity, not just one chunk of a larger mixer quantum.
        while (available > 0 && running.get()) {
            val chunk = regulator.peek(outputBlockFrames)
            val needsSilence = allowSilence && chunk == null && timing.bufferFrames - available < outputBlockFrames
            if (chunk == null && (overflowSpans.isNotEmpty() ||
                    needsSilence && (stretcher?.pendingUnits ?: 0) > 0)) {
                // Settle the exhausted batch before transferring another real-PCM owner to Q5.
                if (regulator.hasStagedBatch) {
                    regulator.finishRefill(clock.monotonicNs(), adaptationActive, driftEnabled = false)
                    settledCatchUpBatch = true
                }
                if (overflowSpans.isNotEmpty()) stageCatchUpOverflow()
                else {
                    catchUp.cancel()
                    takeCatchUpTail()?.let(::stageCatchUpBatch)
                }
                continue
            }
            if (chunk == null && !needsSilence) break
            val frames = minOf(available, chunk?.frames ?: outputBlockFrames)
            val stretched = if (chunk != null) regulator.stretchedWrite() else null
            stage = "OUTPUT_WRITE"
            val written = presentation.write(chunk != null, format.channels, frames,
                sourceUnits = { regulator.sourceUnits(it) },
                originalSourceStartUnits = if (chunk != null) regulator.originalSourceStartUnits() else null,
                stretched = stretched, inputRegion = if (chunk != null) regulator.sourceRegion() else sourceRegion) {
                run {
                    diagnosticCall(DiagnosticPoint.WRITE, chunk?.ptsUs ?: -1,
                        requestedSamples = frames.toLong() * format.channels) {
                        output.write(chunk?.samples ?: silence, chunk?.offset ?: 0, frames * format.channels)
                    }
                }
            }
            if (written == 0) {
                serviceDiagnostic.wrote(0, chunk != null)
                break
            }
            val accepted = written / format.channels
            serviceDiagnostic.wrote(accepted, chunk != null)
            if (chunk != null) {
                if (stretched != null && !submittedStretchedAudio) {
                    clock.submittedStretchedAudio(checkNotNull(sourceClock))
                    submittedStretchedAudio = true
                }
                acceptedSource += accepted
                sourcePacket(chunk.ptsUs)
                sourceWrittenUnits = Math.addExact(sourceWrittenUnits, regulator.sourceUnits(accepted))
                regulator.consumed(accepted)
                finishRecoveryPreservation()
                totalFrames += accepted
                clock.audioWritten(sourceWrittenUnits / format.sampleRate)
            } else {
                insertedSilence = true
                lastSilenceEnd = deviceFrames + accepted
                regulator.insertedSilence(accepted, clock.monotonicNs())
            }
            if (chunk == null) eventHistory?.record(clock.monotonicNs(), "silence", accepted.toLong(),
                regulator.bufferedFrames.toLong())
            deviceFrames += accepted
            available -= accepted
            lastOutputProgressNs = clock.monotonicNs()
            if (chunk != null && !submittedReported) {
                submittedReported = true
                if (output is VirtualDiscardAudioOutput)
                    android.util.Log.w("ScreenCopyReceiver", "event=VIRTUAL_AUDIO_FIRST_DISCARD physical_playback=false pts_us=${chunk.ptsUs}")
                else run { onPositiveSourceSubmitted() }
                run { onFirstSubmitted(chunk.ptsUs) }
            }
            // A source gap keeps the existing small silence cushion, never fills the route.
            if (chunk == null) break
        }
        val finished = clock.monotonicNs()
        val beforeDiscarded = regulator.discardedFrames
        val configured = catchUpConfigured
        val eligible = configured && catchUpEligible()
        val managesDrift = eligible || catchUpOwnsRate || deferUnstagedDrift
        val driftDue = managesDrift && (regulator.hasStagedBatch || settledCatchUpBatch || deferUnstagedDrift)
        deferUnstagedDrift = false
        val compensation = regulator.finishRefill(finished, adaptationActive, driftEnabled = !managesDrift)
        if (regulator.discardedFrames != beforeDiscarded) recordRegulatorDiscard(beforeDiscarded)
        releaseCompletedCatchUpCharges()
        compensation?.let(::applyCompensation)
        if (configured) finishCatchUpRefill(timing, finished, adaptationActive, acceptedSource, insertedSilence,
            eligible, driftDue)
        // Admission locking must not precede writable output servicing.
        if (startupCatchup &&
            presentation.presentedUs(timing.presentedFrames) >= regulator.targetFrames * 1_000_000L / format.sampleRate)
            startupCatchup = false
        if (finished - lastOutputProgressNs > 250_000_000L && pendingOutput) {
            stage = "OUTPUT_WRITE"
            throw PlaybackException("Audio output stalled for 250 ms without observed write progress;" +
                " event=WRITE_STALL recent_progress_ms=${(finished - lastOutputProgressNs) / 1_000_000}" +
                " queued_decoded_frames=${regulator.bufferedFrames} source_frames=$totalFrames device_frames=$deviceFrames" +
                " playing_state=${output.playbackActive} ${timing.logMessage()}", "AUDIO_FAILED")
        }
    }

    private fun queueRecoveryPcm(samples: ShortArray, slice: TrimmedAudio, rawPtsUs: Long) {
        if (slice.frames > 0) queueResampled(samples, slice, rawPtsUs)
    }

    private fun originalSourceUnits(ptsUs: Long, skipFrames: Int): Long {
        val coded = codedPcmEvidence?.sourceUnits(ptsUs, skipFrames)
        if (coded != null) return coded
        if (format.windowsEstimatedSourceClock && format.codec != "pcm")
            throw PlaybackException("Missing Windows coded PCM mapping", "AUDIO_FAILED")
        return Math.addExact(Math.multiplyExact(ptsUs, format.sampleRate.toLong()), skipFrames * 1_000_000L)
    }

    private fun queueResampled(samples: ShortArray, slice: TrimmedAudio, rawPtsUs: Long): Unit =
        run {
        stage = "PCM_RESAMPLE"
        if (contiguousSourceStartUs == null) contiguousSourceStartUs = slice.audiblePtsUs
        // A point in a gapped/overlapping FIFO is not proof that every earlier PTS was played.
        val startUnits = originalSourceUnits(rawPtsUs, slice.skipFrames)
        if (contiguousSourceEndUnits?.let { abs(it - startUnits) >= format.sampleRate } == true) {
            sourceRegion++
            resetCatchUpSource()
            if (format.estimatedSourceClock) audioLedPresentation?.invalidate(this)
            presentation.disableDiscardMapping()
            discardCoverage = null
            sourceClock?.let { clock.invalidateAudioDiscardCutoff(it) }
        }
        contiguousSourceEndUnits = Math.addExact(startUnits, slice.frames * 1_000_000L)
        if (catchUpConfigured && !catchUpGuard(catchUpEligible())) catchUp.cancel()
        resampledTimeline.offer(slice.frames, slice.audiblePtsUs, startUnits, sourceRegion)
        val converted = resamplePcm(samples, slice)
        val frames = converted.size / format.channels
        val beforeDiscarded = regulator.discardedFrames
        val spans = resampledTimeline.output(frames, resampler.delayFrames)
        val audibleFrames = spans.sumOf { it.frames }
        val adaptationActive = !startupCatchup && !preservingRecovery
        if (catchUpConfigured) {
            if (spans.any { it.region != sourceRegion }) resetCatchUpSource()
            else if (spans.any { it.originalStartUnits == null }) {
                catchUp.cancel()
                catchUpBoundary = true
            }
        }
        if (stretcher != null && !catchUpGuard(catchUpEligible()))
            catchUp.cancel()
        val tail = if (catchUp.extraRate == 0) takeCatchUpTail() else null
        if (stretcher != null) {
            val batch = checkNotNull(stretcher).convert(AudioPcmBatch(converted, spans), catchUp.extraRate)
            stageCatchUpBatch(batch)
            freshCatchUpOutput = batch.spans.isNotEmpty()
        } else if (tail != null) {
            val offset = tail.samples.size / format.channels
            stageCatchUpBatch(AudioPcmBatch(tail.samples + converted, tail.spans +
                spans.map { it.copy(offsetFrames = it.offsetFrames + offset) }))
            freshCatchUpOutput = audibleFrames > 0
        } else if (adaptationActive && regulator.started && regulator.canStageBatch) {
            regulator.stageBatch(converted, spans, adaptationActive)
            if (catchUpConfigured) freshCatchUpOutput = audibleFrames > 0
        } else {
            regulator.offerBatch(converted, spans, clock.monotonicNs(), adaptationActive, preservingRecovery)
            if (adaptationActive && catchUpConfigured) freshCatchUpOutput = audibleFrames > 0
        }
        processedSourceFrames = Math.addExact(processedSourceFrames, slice.frames.toLong())
        finishRecoveryPreservation()
        recordRegulatorDiscard(beforeDiscarded)
        if (!catchUpOwnsRate) {
            deferUnstagedDrift = !regulator.hasStagedBatch && adaptationActive && catchUpConfigured && catchUpEligible()
            regulator.converted(slice.frames, audibleFrames,
                deferCompensation = regulator.hasStagedBatch || deferUnstagedDrift)
                ?.let(::applyCompensation)
        }
    }

    private fun catchUpEligible(): Boolean {
        if (catchUpRouteInvalid) {
            if (dev.redrain.cast.BuildConfig.DEBUG) catchUpEligibilityReason = "ROUTE_CHANGED"
            return false
        }
        val physical = catchUpPhysicalOutput ?: return false
        val route = physical.catchUpRoute
        if (dev.redrain.cast.BuildConfig.DEBUG) catchUpDebugRoute = route
        if (physical.catchUpRouteInvalidated ||
            route != null && catchUpRoute != null && catchUpRoute != route) {
            catchUpRouteInvalid = true
            if (dev.redrain.cast.BuildConfig.DEBUG) catchUpEligibilityReason = "ROUTE_CHANGED"
            return false
        }
        if (route == null) {
            if (dev.redrain.cast.BuildConfig.DEBUG) catchUpEligibilityReason = "NO_ACTIVE_ROUTE"
            return false
        }
        catchUpRoute = route
        val singlePhysicalSink = route.isSinglePhysicalSink()
        val eligible = singlePhysicalSink && codedPcmEvidence?.valid != false
        if (eligible && (catchUpMode == AudioCatchUpClock.ESTIMATED ||
            catchUpMode == AudioCatchUpClock.WINDOWS_ESTIMATED))
            catchUpDeviceScheduling = true
        if (dev.redrain.cast.BuildConfig.DEBUG) catchUpEligibilityReason = when {
            eligible -> "ELIGIBLE"
            route.deviceCount != 1 -> "MULTIPLE_ACTIVE_ROUTES"
            !singlePhysicalSink -> "NO_PHYSICAL_ROUTE"
            else -> "CODED_SOURCE_MAPPING_UNQUALIFIED"
        }
        return eligible
    }

    private fun catchUpGuard(eligible: Boolean): Boolean {
        if (!eligible) {
            if (dev.redrain.cast.BuildConfig.DEBUG) catchUpGuardReason = catchUpEligibilityReason
            return false
        }
        val admittedAt = lastAudioAdmissionNs
        val now = clock.monotonicNs()
        val padding = catchUpPadding
        val needsSourcePoint = catchUpMode == AudioCatchUpClock.ESTIMATED ||
            catchUpMode == AudioCatchUpClock.WINDOWS_ESTIMATED
        val sourcePointFresh = !needsSourcePoint || padding?.timing?.let {
            it.clockSource == AudioClockSource.TIMESTAMP && it.qualifiedTimestampFrames != null &&
                it.timestampAtNs?.let { stamp -> now - stamp in 0..AudioPosition.TIMESTAMP_VALID_NS } == true
        } == true
        val sourceMapped = !needsSourcePoint || catchUpMappedSource?.let {
            it.inputRegion == sourceRegion && it.freshForCatchUp(now)
        } == true
        val headMargin = regulator.catchUpHeadMarginFrames()
        val qualified = running.get() && !workerRetirementStarted && !startupCatchup && !preservingRecovery &&
            regulator.headProgressIsRecent(now) &&
            admittedAt?.let { now - it in 0..250_000_000 } == true &&
            sourcePointFresh && sourceMapped && headMargin != null && padding?.hasReserve(now, headMargin) == true
        if (dev.redrain.cast.BuildConfig.DEBUG) catchUpGuardReason = when {
            !running.get() || workerRetirementStarted -> "RETIRING"
            startupCatchup -> "STARTUP"
            preservingRecovery -> "RECOVERY"
            !regulator.headProgressIsRecent(now) -> "HEAD_PROGRESS_STALE"
            admittedAt == null -> "NO_SOURCE_ADMISSION"
            now < admittedAt -> "SOURCE_ADMISSION_IN_FUTURE"
            now - admittedAt > 250_000_000 -> "SOURCE_ADMISSION_STALE"
            padding == null -> "PADDING_UNQUALIFIED"
            padding.timing.headObservationAtNs?.let { now - it !in 0..100_000_000 } != false ->
                "PADDING_CLOCK_STALE"
            !sourcePointFresh -> "SOURCE_TIMESTAMP_UNQUALIFIED"
            !sourceMapped -> "SOURCE_MAPPING_UNQUALIFIED"
            padding.timing.consumedFrames < lastSilenceEnd -> "GENERATED_SILENCE_PENDING"
            !qualified -> "NATIVE_RESERVE_LOW"
            else -> "PASS"
        }
        return qualified
    }

    private fun finishCatchUpRefill(timing: AudioOutputTiming, now: Long, normal: Boolean, acceptedSource: Int,
        insertedSilence: Boolean, eligible: Boolean, driftDue: Boolean) {
        catchUpPadding = if (normal && !insertedSilence && !timing.virtualDiscard && timing.playbackSpeed == 1f &&
            timing.clockSource != AudioClockSource.HEAD_INVALID)
            AudioCatchUpPadding(timing, acceptedSource, lastSilenceEnd) else null
        val qualified = !catchUpBoundary && catchUpGuard(eligible)
        val canEnter = !catchUpOwnsRate || stretcher != null
        val freshOutput = freshCatchUpOutput && canEnter && overflowSpans.isEmpty()
        catchUp.observe(now, qualified, regulator.bufferedFrames, regulator.targetFrames,
            freshOutput)
        if (dev.redrain.cast.BuildConfig.DEBUG && catchUpBoundary) catchUpGuardReason = "SOURCE_BOUNDARY"
        freshCatchUpOutput = false
        catchUpBoundary = false

        if (catchUp.extraRate != 0 && !catchUpOwnsRate) {
            if (beginCatchUp()) {
                regulator.rebaseDrift()
                applyCompensation(AudioCompensation(0, 0), observeTiming = false)
            } else {
                catchUp.cancel()
                if (dev.redrain.cast.BuildConfig.DEBUG) catchUpGuardReason = "STORAGE_RESERVATION_REJECTED"
            }
        } else if (catchUpOwnsRate && stretcher == null && overflowSpans.isEmpty()) {
            releaseCatchUpStorage()
            regulator.rebaseDrift()
            catchUp.nominalSettled()
        }
        if (driftDue && !catchUpOwnsRate)
            regulator.compensationIfDue(catchUp.slowdownCap)?.let(::applyCompensation)

        val debugDue = dev.redrain.cast.BuildConfig.DEBUG && onServiceDiagnostic != null &&
            (catchUpDebugAtNs == Long.MIN_VALUE || now - catchUpDebugAtNs >= 1_000_000_000)
        if (catchUpTestCapture || debugDue) {
            val refill = AudioCatchUpRefill(now, regulator.bufferedFrames, regulator.targetFrames,
                eligible, qualified, acceptedSource, catchUp.extraRate, catchUp.slowdownCap,
                stretcher?.pendingUnits ?: 0, regulator.discardedSourceUnits, transitionDiscardedSourceUnits)
            if (catchUpTestCapture) catchUpRefill = refill
            if (debugDue) {
                catchUpDebugAtNs = now
                val decision = when {
                    !refill.eligible -> "INELIGIBLE"
                    !qualified -> "GUARD_BLOCKED"
                    catchUpGuardReason == "STORAGE_RESERVATION_REJECTED" -> "ENTRY_STORAGE_BLOCKED"
                    catchUp.extraRate > 0 -> "ACCELERATING"
                    catchUpOwnsRate -> "SETTLING_REAL_PCM"
                    catchUp.slowdownCap != null -> "EXIT_CAPPED"
                    regulator.bufferedFrames * 1000L < format.sampleRate * 180L -> "BELOW_ENTRY"
                    !freshOutput -> "WAIT_FRESH_OUTPUT"
                    else -> "ENTRY_DWELL"
                }
                val snapshot = AudioCatchUpDebugSnapshot(format.codec, format.catchUpClock(), catchUpDebugRoute,
                    refill, catchUpGuardReason, decision, freshOutput)
                AudioDiagnosticReports.dispatcher.publish(snapshot, checkNotNull(onServiceDiagnostic))
            }
        }
    }

    private fun beginCatchUp(): Boolean {
        val bytes = AudioBacklogStretcher.retainedBytes(format.sampleRate, format.channels)
        // Q5 suffix copies carry separate charges until their last FIFO reference is released.
        val overflowBytes = bytes * 2
        val total = bytes + overflowBytes
        if (!reserveInputBytes(total)) return false
        catchUpStorageBytes = total
        stretcher = AudioBacklogStretcher(format.sampleRate, format.channels)
        catchUpOverflow = ShortArray(overflowBytes / Short.SIZE_BYTES)
        catchUpOwnsRate = true
        return true
    }

    private fun releaseCatchUpStorage() {
        check(stretcher == null && overflowSpans.isEmpty())
        catchUpOverflow = null
        if (catchUpStorageBytes > 0) releaseInputReservation(catchUpStorageBytes)
        catchUpStorageBytes = 0
        catchUpOwnsRate = false
    }

    private fun resetCatchUpSource() {
        if (!catchUpConfigured) return
        catchUp.cancel()
        catchUpBoundary = true
        transitionDiscardedSourceUnits = Math.addExact(transitionDiscardedSourceUnits, stretcher?.pendingUnits ?: 0)
        stretcher = null
    }

    private fun takeCatchUpTail(): AudioPcmBatch? {
        val tail = stretcher?.drain()
        stretcher = null
        return tail?.takeIf { it.spans.isNotEmpty() }
    }

    private fun stageCatchUpBatch(batch: AudioPcmBatch) {
        val bound = maxConvertedPcmFrames(format.sampleRate)
        val split = batch.spans.indexOfFirst { it.offsetFrames + it.frames > bound }
        if (split < 0) {
            regulator.stageBatch(batch.samples, batch.spans, active = true)
            return
        }
        check(overflowSpans.isEmpty())
        val span = batch.spans[split]
        val scratch = checkNotNull(catchUpOverflow)
        val start = if (span.stretched == null) bound else span.offsetFrames
        val end = batch.spans.last().let { it.offsetFrames + it.frames }
        check(overflowCharge == null)
        val suffixBytes = (end - start) * format.channels * Short.SIZE_BYTES
        if (!reserveInputBytes(suffixBytes))
            throw PlaybackException("Audio catch-up suffix exceeded its retained input budget", "CONGESTION")
        overflowCharge = AudioPcmCharge(suffixBytes)
        batch.samples.copyInto(scratch, 0, start * format.channels, end * format.channels)
        val before = batch.spans.take(split).toMutableList()
        val after = batch.spans.drop(split).toMutableList()
        if (start > span.offsetFrames) {
            val first = start - span.offsetFrames
            val units = first * span.sourceUnits / span.frames
            before.add(span.copy(frames = first, sourceUnits = units))
            after[0] = span.copy(offsetFrames = start, frames = span.frames - first,
                ptsUs = span.ptsUs + units / format.sampleRate, sourceUnits = span.sourceUnits - units,
                originalStartUnits = span.originalStartUnits?.plus(units))
        }
        overflowSpans = after.map { it.copy(offsetFrames = it.offsetFrames - start) }
        regulator.stageBatch(batch.samples.copyOf(start * format.channels), before, active = true)
    }

    private fun stageCatchUpOverflow() {
        val end = overflowSpans.last().let { it.offsetFrames + it.frames }
        val charge = checkNotNull(overflowCharge)
        val samples = checkNotNull(catchUpOverflow).copyOf(end * format.channels)
        regulator.stageBatch(samples, overflowSpans, active = true, charge = charge)
        catchUpQ5Charges.addLast(charge)
        overflowCharge = null
        overflowSpans = emptyList()
    }

    private fun releaseCompletedCatchUpCharges() {
        if (catchUpQ5Charges.isEmpty()) return
        var bytes = 0
        val charges = catchUpQ5Charges.iterator()
        while (charges.hasNext()) {
            val charge = charges.next()
            if (!charge.retained) {
                bytes += charge.bytes
                charges.remove()
            }
        }
        if (bytes > 0) releaseInputReservation(bytes)
    }

    private fun applyCompensation(compensation: AudioCompensation) = applyCompensation(compensation, true)

    private fun applyCompensation(compensation: AudioCompensation, observeTiming: Boolean) {
        stage = "PCM_COMPENSATION"
        run {
            diagnosticCall(DiagnosticPoint.COMPENSATE) {
                resampler.compensate(compensation.samples, compensation.distance)
            }
        }
        if (!observeTiming) return
        val observed = readOutputTiming(checkCatchUpEvidence = true)
        if (output !is VirtualDiscardAudioOutput) {
            reportDiagnostic(observed, onOutputTiming)
            reportDiagnostic(regulator.diagnostic(), onRegulation)
        }
    }

    private fun recordRegulatorDiscard(beforeDiscarded: Long) {
        if (regulator.discardedFrames > beforeDiscarded) {
            presentation.disableDiscardMapping()
            discardCoverage = null
            sourceClock?.let { clock.invalidateAudioDiscardCutoff(it) }
        }
    }

    private fun resamplePcm(samples: ShortArray, slice: TrimmedAudio): ShortArray {
        val converted = diagnosticCall(DiagnosticPoint.RESAMPLE, slice.audiblePtsUs) {
            resampler.convert(samples, slice.skipFrames, slice.frames)
        }
        if (converted.size % format.channels != 0)
            throw PlaybackException("Resampler returned unaligned PCM")
        if (converted.size / format.channels > maxConvertedPcmFrames(format.sampleRate))
            throw PlaybackException("Resampler output exceeded its converted-frame bound", "CONGESTION")
        return converted
    }

    private fun sourcePacket(audiblePtsUs: Long) {
        stage = "SOURCE_MAP"
        val correction = clock.audioPacket(sourceWrittenUnits / format.sampleRate, audiblePtsUs)
        if (correction != null) pendingClockCorrection = correction
        pendingClockCorrection?.let {
            val now = clock.monotonicNs()
            if (abs(Math.subtractExact(it.afterOffsetUs, lastLoggedOffsetUs)) >= 1000 &&
                lastClockEventNs?.let { previous -> now - previous >= 1_000_000_000L } != false) {
                if (output !is VirtualDiscardAudioOutput)
                    reportDiagnostic(it, onClockCorrection)
                lastClockEventNs = now
                lastLoggedOffsetUs = it.afterOffsetUs
                pendingClockCorrection = null
            }
        }
    }

    private fun observeUnderruns() {
        if (output is VirtualDiscardAudioOutput) return
        if (firstPtsUs == null || !running.get()) return
        val now = clock.monotonicNs()
        if (lastUnderrunObservationNs?.let { now - it < 20_000_000L } == true) return
        stage = "UNDERRUN_CHECK"
        lastUnderrunObservationNs = now
        val count = observedUnderrunCount()
        if (count.toLong() > cachedUnderruns) regulator.observeUnderrun(now)
        val timing = readOutputTiming(checkCatchUpEvidence = true)
        val queued = queuedPackets()
        TelemetryRegistry.evidence("receiver", diagnosticSession, 2, diagnosticGeneration,
            IncidentEvidence.Stage.AUDIO_STATE, regulator.bufferedFrames.toLong(), count.toLong(),
            timing.submittedFrames, timing.consumedFrames, timing.presentedFrames, timing.timestampAgeUs ?: -1,
            timing.clockSource.ordinal.toLong(), queued.toLong(),
            if (pending != null) 1 else 0, 0, lastOutputProgressNs)
        eventHistory?.record(now, "observe", count.toLong(), queued.toLong())
        eventHistory?.capture(now, count)?.let { report ->
            onServiceDiagnostic?.let { diagnosticReports?.publish(report, it) }
        }
        serviceDiagnostic.observe(count, timing.submittedFrames - timing.consumedFrames,
            regulator.bufferedFrames, queued, pending != null)
        cachedUnderruns = count.toLong()
        TelemetryRegistry.causal(diagnosticSession, CausalEvidence.Stage.SERVICE, diagnosticGeneration,
            *serviceDiagnostic.snapshot(), atNs = clock.monotonicNs())
        underruns.observe(now, count, timing, queued,
            pending != null, output.playbackActive)?.let {
            reportDiagnostic(it, onUnderrunRecovery)
        }
    }

    override fun unblock() { output.pause() }

    override fun describeFailure(error: Exception): String =
        "Audio ${if (output is VirtualDiscardAudioOutput) "mode=VIRTUAL_DISCARD physical_playback=false " else ""}" +
            "stage=$stage exception=${error.javaClass.simpleName}: ${error.message ?: "operation failed"}"

    override fun release() {
        audioLedPresentation?.invalidate(this)
        try {
            sourceClock?.let { source ->
                try {
                    observePresentation(readOutputTiming(), clock.monotonicNs())
                } finally {
                    clock.detachObservedAudio(source)
                }
            }
        } finally {
            try { opus?.close() } finally {
                resetCatchUpSource()
                overflowSpans = emptyList()
                catchUpOverflow = null
                pending = null
                recoveryAudio.clear()
                reportService(final = true)
                regulator.clear()
                overflowCharge = null
                catchUpQ5Charges.clear()
                catchUpStorageBytes = 0
                catchUpOwnsRate = false
                clearInputRetention()
                presentation.clear()
                try { resampler.close() } finally { output.close() }
            }
        }
    }

    private fun observePresentation(timing: AudioOutputTiming, observedAtNs: Long): Boolean? {
        var playbackActive: Boolean? = null
        var playbackStateObserved = false
        val led = audioLedPresentation
        val disablePlayedSource = timing.virtualDiscard || codedPcmEvidence?.valid == false
        val deviceScheduling = catchUpDeviceScheduling
        catchUpMappedSource = null
        if (led != null || deviceScheduling) {
            if (!running.get() || disablePlayedSource ||
                timing.clockSource == AudioClockSource.HEAD_INVALID) {
                led?.invalidate(this)
            } else {
                playbackActive = output.playbackActive
                playbackStateObserved = true
                if (playbackActive != true) led?.invalidate(this)
            }
        }
        val coverage = if ((led != null || deviceScheduling) && playbackActive == true) {
            val observation = presentation.observeSource(timing, observedAtNs, mapDeviceFrames = deviceScheduling)
            val point = observation.point
            if (deviceScheduling) catchUpMappedSource = point?.takeIf { it.freshForCatchUp(observedAtNs) }
            if (deviceScheduling && point == null) revokeCatchUpSource()
            else if (observation.unmapped) led?.invalidate(this)
            else if (point != null) led?.publish(this, point)
            observation.coverage
        } else {
            if (deviceScheduling) revokeCatchUpSource()
            presentation.discardCoverage(timing, disablePlayedSource, resetDeviceBracket = deviceScheduling)
        }
        discardCoverage = coverage?.first
        if (!audibleSourceReported && running.get()) {
            if (!playbackStateObserved) {
                playbackActive = output.playbackActive
                playbackStateObserved = true
            }
            if (playbackActive == true) {
                val proof = presentation.presentedSourceProof(timing, observedAtNs)
                proof?.let {
                    audibleSourceReported = true
                    onAudibleSource(it)
                }
            }
        }
        val discardCutoffUs = coverage?.takeIf { it.second }?.first?.endUnits?.div(format.sampleRate)
        val sampleUs = presentation.presentedUs(timing.presentedFrames)
        presentedSourceUs = sampleUs
        sourceClock?.let {
            if (!playbackStateObserved) playbackActive = output.playbackActive
            clock.observeAudio(it, sampleUs, observedAtNs, timing,
                retainEvidence = false,
                presentedSourceAtFrame =
                    if (playbackActive == true && timing.clockSource == AudioClockSource.TIMESTAMP)
                        presentation.projection() else null,
                presentedSourceCutoffUs = discardCutoffUs,
                playedCoverage = coverage?.first?.let {
                    PlayedAudioCoverage(it.startUnits, it.endUnits, format.sampleRate)
                })
        }
        return playbackActive
    }

    private fun pcm16(bytes: ByteArray): ShortArray {
        validatePcmLength(bytes.size)
        require(bytes.size % (format.channels * 2) == 0) { "PCM s16le data is not frame aligned" }
        return ShortArray(bytes.size / 2).also { ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
    }

    private fun validatePcmLength(bytes: Int) {
        if (bytes > format.sampleRate * format.channels * 2 * 120 / 1000)
            throw PlaybackException("Decoded audio packet exceeds 120 ms budget; sender must use smaller packets", "CONGESTION")
    }

    private data class DecodedAudio(val samples: ShortArray, val slice: TrimmedAudio,
                                   val rawPtsUs: Long, val cutoffUs: Long, val trimReason: Long)

    companion object {
        internal fun trimRecoveryAudio(slice: TrimmedAudio, cutoff: Long, rate: Int): TrimmedAudio {
            val delta = (cutoff - slice.audiblePtsUs).coerceAtLeast(0)
            val duration = (slice.frames * 1_000_000L + rate - 1) / rate
            val skip = if (delta >= duration) slice.frames
                else ((delta * rate + 999_999) / 1_000_000).toInt()
            return TrimmedAudio(slice.skipFrames + skip, slice.frames - skip,
                Math.addExact(slice.audiblePtsUs, skip * 1_000_000L / rate))
        }

    }
}
