package org.screencopy.receiver.media

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import dev.redrain.cast.diagnostics.*
import dev.redrain.cast.MediaThreadDiagnostic
import dev.redrain.cast.MediaThreadRole
import dev.redrain.cast.BuildConfig
import dev.redrain.cast.capture.GeometryTrace
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** Presentation diagnostics may be dropped or outlive this player; callbacks must use process-lifetime resources. */
class VideoPlayer private constructor(
    internal val format: VideoFormat,
    private val clock: PlaybackClock,
    report: (String) -> Unit,
    failure: (String, String) -> Unit,
    onPresented: () -> Unit,
    factory: (VideoFormat, () -> Unit) -> VideoDecoder,
    internal val generation: Long,
    private val onPresentation: (VideoDiagnostic) -> Unit,
    private val onRotation: (Int) -> Unit,
    private val outputAvailable: () -> Boolean = { true },
    prepareThread: () -> Unit = {},
    private val videoTimeline: VideoSchedulingTimeline = VideoSchedulingTimeline(clock::monotonicNs),
    videoQueueSpanUs: Long = 250_000
) : TrackWorker("ScreenCopy-video", 64 * 1024 * 1024, failure, track = 1, prepareThread = prepareThread,
    maxPackets = 512, maxSpanUs = videoQueueSpanUs) {
    constructor(format: VideoFormat, surface: Surface, clock: PlaybackClock, report: (String) -> Unit,
        failure: (String, String) -> Unit, onPresented: () -> Unit = {}, generation: Long = 1,
        onRotation: (Int) -> Unit = {}, outputAvailable: () -> Boolean = { true },
        videoQueueSpanUs: Long = 250_000) :
        this(format, clock, report, failure, onPresented, { selected, presented -> AndroidVideoDecoder(selected, surface, presented) },
            generation, { android.util.Log.i("ScreenCopyReceiver", "event=VIDEO_PRESENTATION ${it.logMessage()}") }, onRotation,
            outputAvailable, { MediaThreadDiagnostic.report(MediaThreadRole.VIDEO) },
            videoQueueSpanUs = videoQueueSpanUs)

    internal constructor(format: VideoFormat, clock: PlaybackClock, failure: (String, String) -> Unit, decoder: VideoDecoder,
        generation: Long = 1, onPresentation: (VideoDiagnostic) -> Unit = {}, onRotation: (Int) -> Unit = {},
        outputAvailable: () -> Boolean = { true },
        videoTimeline: VideoSchedulingTimeline = VideoSchedulingTimeline(clock::monotonicNs),
        videoQueueSpanUs: Long = 250_000) :
        this(format, clock, {}, failure, {}, { _, _ -> decoder }, generation, onPresentation, onRotation, outputAvailable,
            videoTimeline = videoTimeline, videoQueueSpanUs = videoQueueSpanUs)

    internal constructor(format: VideoFormat, clock: PlaybackClock, failure: (String, String) -> Unit,
        factory: (VideoFormat, () -> Unit) -> VideoDecoder, generation: Long = 1) :
        this(format, clock, {}, failure, {}, factory, generation, {}, {})

    private val decoder: VideoDecoder
    private val supportsRenderedStatistics: Boolean
    internal fun supportsRenderedProof(): Boolean = supportsRenderedStatistics
    private val hdrAdmission = format.videoColor?.let { HdrBitstream.Admission(format) }
    private val windowsAv1Admission = if (format.windowsAv1Sdr) WindowsAv1Video.Admission(format) else null
    private var waiting: AccessUnit? = null
    private var firstKeyFrame = false
    private var heldOutput = -1
    private var heldForAudio = false
    private var heldForFuture = false
    private var catchupSuccessor: VideoOutput? = null
    internal var audioLedPresentation: AudioLedPresentation? = null
    internal var presentationOwnerCurrent: () -> Boolean = { true }
    internal var onPresentationBasis: (AudioLedPresentation.Mode) -> Unit = {}
    private var lastPresentationMode: AudioLedPresentation.Mode? = null
    private var lastPresentationModeLogAtNs: Long? = null
    private var presentationModeReportPending = false
    private val manualAudioAdmission = ManualAudioAdmission()
    internal var manualAudioHold: AudioLedPresentation.Mode?
        get() = manualAudioAdmission.mode
        private set(value) { manualAudioAdmission.publish(value) }
    @Volatile private var followingAudio = false

    internal fun offerWithManualAudioHold(packet: AccessUnit, durationUs: Long): QueuePressure? =
        try {
            tryOfferWaitingOnPressure(packet, durationUs, manualAudioAdmission::holdAtPressure)
        } finally {
            manualAudioAdmission.finish()
        }

    internal fun followingAudio(): Boolean =
        followingAudio && audioLedPresentation?.sourceAvailable(this, clock.monotonicNs()) == true
    private var heldPtsUs = 0L
    private var heldRotation = 0
    private var heldPath = VideoPathStatistics(null, null)
    private var heldBytes = 0
    private var heldFlags = 0
    private val pathStatistics = VideoPathStatisticsCache(
        if (format.videoColor != null) DecodedVideoStatistics(VideoStreamFormat.Hdr10, null, null, null) else null)
    internal fun videoPathStatistics(): VideoPathStatistics =
        if (running.get()) pathStatistics.snapshot(statisticsEpoch()) else VideoPathStatistics(null, null)
    private var presentedRotation = -1
    private var pendingRotation: Pair<Long, Int>? = null
    private var lastSubmittedAtNs = 0L
    private val rotations = VideoRotationTimeline()
    private var heldAtNs = 0L
    private var waitingAtNs = 0L
    private var inputStallPaused = false
    private var stage = VideoStage.SELECT
    private var delayUs: Long? = null
    private var inputBytes = 0
    private var inputCapacity = 0
    private var inputKeyFrame = false
    private var outputBytes = 0
    private var outputFlags = 0
    private var lastInputPtsUs: Long? = null
    private var lastOutputPtsUs: Long? = null
    private var queuedFrames = 0L
    @Volatile private var decodedFrames = 0L
    @Volatile private var renderSubmitted = 0L
    @Volatile private var decodedSkipped = 0L
    private val renderedFrames = java.util.concurrent.atomic.AtomicLong()
    private var diagnosticConfigurationCapture: String? = null
    private fun diagnosticVideo(stage: DiagnosticVideoStage, pts: Long, bytes: Long = -1,
                                reason: DiagnosticReason = DiagnosticReason.NONE, sourceAtNs: Long? = null,
                                keyFrame: Boolean? = null, delayUs: Long? = null,
                                heldNs: Long? = null, releaseCallNs: Long? = null) {
        if (!running.get()) return
        RemoteDiagnostics.recorder.video("receiver", diagnosticSession, diagnosticGeneration,
            stage, pts, bytes, keyFrame = keyFrame, reason = reason, sourceAtNs = sourceAtNs, delayUs = delayUs,
            heldNs = heldNs, releaseCallNs = releaseCallNs)
    }
    @Volatile private var renderedObservation: Pair<Long, SourceTimestampObservation>? = null
    internal fun videoStatistics(): VideoStatistics {
        val observed = renderedObservation?.takeIf { it.first == statisticsEpoch() }?.second
        return VideoStatistics(decodedFrames, renderSubmitted, decodedSkipped,
            if (supportsRenderedStatistics) renderedFrames.get() else null, observed?.ptsUs, observed?.observedAtNs)
    }
    private var lateRendered = 0L
    private var pendingOutputAtNs: Long? = null
    private var lastPresentationEventNs: Long? = null
    private var lastReportedSkipped = 0L
    private var lastReportedLate = 0L
    private var staleSinceNs: Long? = null
    private var lastStalePtsUs: Long? = null
    private var stalePictures = 0
    private var presentLateOutput = false
    internal var onDecoded: (Long) -> Unit = {}
    @Volatile internal var onRendered: (Long) -> Unit = {}
    internal var onPlaybackStep: () -> Unit = {}
    @Volatile internal var discardOutputBeforePts: Long? = null
    @Volatile internal var dropStaleOutput = false
    @Volatile private var decodedOutputIndex = -1
    @Volatile private var decodedOutputPtsUs = -1L
    @Volatile private var protectedRecoveryPictureIndex = -1
    internal enum class IsolationMode { NORMAL, RECEIVE_DROP, QUEUE_DROP, DECODE_DROP }
    internal fun predecodeIsolation(): Boolean =
        isolationMode == IsolationMode.RECEIVE_DROP || isolationMode == IsolationMode.QUEUE_DROP
    internal fun receiveIsolationCurrent(ingress: VideoIsolationIngress): Boolean =
        running.get() && !workerRetirementStarted && isolationMode == IsolationMode.RECEIVE_DROP &&
            isolationIngress === ingress
    private var isolationValidatedKey = false
    private var isolationValidatedPtsUs = -1L
    private fun validatePredecodePacket(packet: AccessUnit) {
        stage = VideoStage.INPUT_KEYFRAME
        if (!isolationValidatedKey && !packet.keyFrame) fail(VideoFault.FIRST_KEYFRAME)
        if (packet.ptsUs < 0 || packet.ptsUs < isolationValidatedPtsUs) fail(VideoFault.INPUT_PTS)
        requireSupportedRotation(format.videoColor != null, packet.rotation)
        hdrAdmission?.validate(packet.bytes)
        windowsAv1Admission?.validate(packet)
        isolationValidatedKey = true
        isolationValidatedPtsUs = packet.ptsUs
    }
    internal data class IsolationSnapshot(
        val mode: IsolationMode,
        val epoch: Long,
        val capturedAtNs: Long,
        val inputBuffers: Long,
        val inputBytes: Long,
        val maxInputBytes: Int,
        val inputKeyFrames: Long,
        val firstInputPtsUs: Long?,
        val lastInputPtsUs: Long?,
        val maxInputPtsGapUs: Long,
        val lastInputProgressAtNs: Long?,
        val maxInputProgressGapNs: Long,
        val outputBuffers: Long,
        val pictures: Long,
        val discardedPictures: Long,
        val outputBytes: Long,
        val maxOutputBytes: Int,
        val firstPtsUs: Long?,
        val lastPtsUs: Long?,
        val maxPtsGapUs: Long,
        val configBuffers: Long,
        val emptyBuffers: Long,
        val invalidOutputs: Long,
        val staleOutputs: Long,
        val lastProgressAtNs: Long?,
        val maxOutputProgressGapNs: Long,
        val nonRenderReleaseAttempts: Long,
        val nonRenderReleaseSuccesses: Long,
        val releaseFailures: Long,
        val boundaryHeldPictures: Long,
        val dequeuedUnits: Long,
        val dequeuedBytes: Long,
        val predecodeDiscards: Long,
        val boundaryWaitingDiscards: Long,
        val boundaryQueuedUnits: Int,
        val firstDequeuedPtsUs: Long?,
        val lastDequeuedPtsUs: Long?,
        val maxDequeuedPtsGapUs: Long,
        val lastDequeuedAtNs: Long?,
        val maxDequeueGapNs: Long,
        val pendingQueueUnits: Int,
        val waitingAccessUnits: Int
    )
    private data class IsolationRequest(
        val mode: IsolationMode,
        val order: Long,
        val current: () -> Boolean,
        val stillCurrent: () -> Boolean,
        val retireForRecovery: Boolean,
        val fenceBeforeCut: Boolean,
        val requestKeyFrame: (() -> Boolean) -> Boolean,
        val applied: (Boolean) -> Unit
    )
    private val isolationRequest = AtomicReference<IsolationRequest?>()
    @Volatile private var isolationCallbackFence: AtomicBoolean? = null
    @Volatile private var isolationFenceInProgress = false
    private var isolationAwaitingKey = false
    private var isolationActivation: IsolationRequest? = null
    @Volatile private var isolationMode = IsolationMode.NORMAL
    @Volatile internal var isolationIngress: VideoIsolationIngress? = null
        private set
    @Volatile internal var isolationWorkerFaulted = false
        private set
    @Volatile private var isolationSnapshotRequested = false
    @Volatile private var isolationPublished: IsolationSnapshot? = null
    private var isolationLastSnapshotAtNs = 0L
    private var isolationHasSnapshot = false
    private var isolationEpoch = 0L
    private var isolationInputBuffers = 0L
    private var isolationInputBytes = 0L
    private var isolationMaxInputBytes = 0
    private var isolationInputKeyFrames = 0L
    private var isolationFirstInputPtsUs = -1L
    private var isolationLastInputPtsUs = -1L
    private var isolationMaxInputPtsGapUs = 0L
    private var isolationLastInputProgressAtNs = 0L
    private var isolationHasInputProgress = false
    private var isolationMaxInputProgressGapNs = 0L
    private var isolationOutputBuffers = 0L
    private var isolationPictures = 0L
    private var isolationDiscardedPictures = 0L
    private var isolationOutputBytes = 0L
    private var isolationMaxOutputBytes = 0
    private var isolationFirstPtsUs = -1L
    private var isolationLastPtsUs = -1L
    private var isolationMaxPtsGapUs = 0L
    private var isolationConfigBuffers = 0L
    private var isolationEmptyBuffers = 0L
    private var isolationInvalidOutputs = 0L
    private var isolationStaleOutputs = 0L
    private var isolationLastProgressAtNs = 0L
    private var isolationHasOutputProgress = false
    private var isolationMaxOutputProgressGapNs = 0L
    private var isolationReleaseFailures = 0L
    private var isolationReleaseAttempts = 0L
    private var isolationReleaseSuccesses = 0L
    private var isolationBoundaryHeldPictures = 0L
    private var isolationDequeuedUnits = 0L
    private var isolationDequeuedBytes = 0L
    private var isolationPredecodeDiscards = 0L
    private var isolationBoundaryWaitingDiscards = 0L
    private var isolationBoundaryQueuedUnits = 0
    private var isolationFirstDequeuedPtsUs = -1L
    private var isolationLastDequeuedPtsUs = -1L
    private var isolationMaxDequeuedPtsGapUs = 0L
    private var isolationLastDequeuedAtNs = 0L
    private var isolationMaxDequeueGapNs = 0L

    private fun nextVideoPacket(): AccessUnit? {
        val packet = next() ?: return null
        if (isolationMode != IsolationMode.NORMAL) {
            val now = clock.monotonicNs()
            if (isolationDequeuedUnits > 0) {
                isolationMaxDequeuedPtsGapUs = maxOf(isolationMaxDequeuedPtsGapUs,
                    packet.ptsUs - isolationLastDequeuedPtsUs)
                isolationMaxDequeueGapNs = maxOf(isolationMaxDequeueGapNs,
                    (now - isolationLastDequeuedAtNs).coerceAtLeast(0))
            } else isolationFirstDequeuedPtsUs = packet.ptsUs
            isolationLastDequeuedPtsUs = packet.ptsUs
            isolationLastDequeuedAtNs = now
            isolationDequeuedUnits++
            isolationDequeuedBytes += packet.bytes.size
        }
        return packet
    }

    internal fun requestIsolationMode(mode: IsolationMode, current: () -> Boolean,
                                      replacePending: Boolean = false,
                                      order: Long = 0,
                                      stillCurrent: () -> Boolean = { true },
                                      retireForRecovery: Boolean = false,
                                      fenceBeforeCut: Boolean = false,
                                      requestKeyFrame: (() -> Boolean) -> Boolean = { true },
                                      applied: (Boolean) -> Unit): Boolean {
        if (!running.get()) return false
        val request = IsolationRequest(mode, order, current, stillCurrent, retireForRecovery, fenceBeforeCut,
            requestKeyFrame, applied)
        if (replacePending) {
            while (true) {
                val old = isolationRequest.get()
                if (old != null && old.order > order) return false
                if (isolationRequest.compareAndSet(old, request)) {
                    old?.applied?.invoke(false)
                    return true
                }
            }
        }
        return isolationRequest.compareAndSet(null, request)
    }

    internal fun isolationSnapshot(): IsolationSnapshot? {
        isolationSnapshotRequested = true
        return isolationPublished
    }

    private fun publishIsolationSnapshot(now: Long = clock.monotonicNs()) {
        isolationSnapshotRequested = false
        isolationLastSnapshotAtNs = now
        isolationHasSnapshot = true
        isolationPublished = IsolationSnapshot(isolationMode, isolationEpoch, now,
            isolationInputBuffers, isolationInputBytes, isolationMaxInputBytes, isolationInputKeyFrames,
            isolationFirstInputPtsUs.takeIf { it >= 0 }, isolationLastInputPtsUs.takeIf { it >= 0 },
            isolationMaxInputPtsGapUs, if (isolationHasInputProgress) isolationLastInputProgressAtNs else null,
            isolationMaxInputProgressGapNs,
            isolationOutputBuffers, isolationPictures, isolationDiscardedPictures, isolationOutputBytes,
            isolationMaxOutputBytes, isolationFirstPtsUs.takeIf { it >= 0 }, isolationLastPtsUs.takeIf { it >= 0 },
            isolationMaxPtsGapUs, isolationConfigBuffers, isolationEmptyBuffers, isolationInvalidOutputs,
            isolationStaleOutputs, if (isolationHasOutputProgress) isolationLastProgressAtNs else null,
            isolationMaxOutputProgressGapNs, isolationReleaseAttempts, isolationReleaseSuccesses,
            isolationReleaseFailures,
            isolationBoundaryHeldPictures, isolationDequeuedUnits, isolationDequeuedBytes,
            isolationPredecodeDiscards, isolationBoundaryWaitingDiscards, isolationBoundaryQueuedUnits,
            isolationFirstDequeuedPtsUs.takeIf { it >= 0 }, isolationLastDequeuedPtsUs.takeIf { it >= 0 },
            isolationMaxDequeuedPtsGapUs, isolationLastDequeuedAtNs.takeIf { isolationDequeuedUnits > 0 },
            isolationMaxDequeueGapNs, queuedPackets(), if (waiting == null) 0 else 1)
    }

    private fun publishRequestedIsolationSnapshot() {
        if (isolationMode == IsolationMode.NORMAL || !isolationSnapshotRequested) return
        val now = clock.monotonicNs()
        if (!isolationHasSnapshot || now >= isolationLastSnapshotAtNs &&
            saturatedGap(now, isolationLastSnapshotAtNs) >= 1_000_000_000L)
            publishIsolationSnapshot(now)
    }

    private fun applyIsolationAtBoundary() {
        val request = isolationRequest.get() ?: return
        // Seed the receive-lane validator only after the worker accepts the startup key.
        if (request.mode == IsolationMode.RECEIVE_DROP &&
            isolationMode == IsolationMode.NORMAL && !firstKeyFrame) return
        if (!isolationRequest.compareAndSet(request, null)) return
        val applied = running.get() && try { request.current() } catch (_: Exception) { false }
        if (applied) {
            val validatedKey = firstKeyFrame
            if (request.mode != IsolationMode.NORMAL && request.fenceBeforeCut) {
                check(BuildConfig.DEBUG)
                isolationFenceInProgress = true
                val drained = AtomicBoolean()
                isolationCallbackFence = drained
                decoder.fenceRenderedCallbacks { drained.set(true); wakeWorker() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!drained.get()) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0 || !running.get())
                        throw PlaybackException("Rendered callback fence did not settle", "TIMEOUT")
                    LockSupport.parkNanos(remaining)
                    if (Thread.interrupted() && !running.get())
                        throw PlaybackException("Rendered callback fence interrupted", "TIMEOUT")
                }
                if (!request.stillCurrent()) {
                    isolationFenceInProgress = false
                    retireAtWorkerBoundary()
                    request.applied(false)
                    return
                }
                if (heldOutput >= 0) {
                    decoder.releaseOutput(heldOutput, null)
                    heldOutput = -1
                    protectedRecoveryPictureIndex = -1
                }
                decoder.flushForIsolation()
                catchupSuccessor = null
                isolationCallbackFence = null
                decodedOutputIndex = -1
                decodedOutputPtsUs = -1
                protectedRecoveryPictureIndex = -1
                if (!request.stillCurrent()) {
                    isolationFenceInProgress = false
                    retireAtWorkerBoundary()
                    request.applied(false)
                    return
                }
                pendingOutputAtNs = null
                firstKeyFrame = false
                isolationAwaitingKey = request.mode == IsolationMode.DECODE_DROP
                if (isolationAwaitingKey && !request.requestKeyFrame(request.stillCurrent))
                    throw PlaybackException("Isolation keyframe request unavailable", "TIMEOUT")
                isolationFenceInProgress = false
            }
            if (request.mode != IsolationMode.NORMAL && isolationMode == IsolationMode.NORMAL) {
                isolationWorkerFaulted = false
                isolationEpoch = request.order
                isolationValidatedKey = validatedKey
                isolationValidatedPtsUs = lastInputPtsUs ?: -1
                isolationIngress = VideoIsolationIngress(request.order, request.mode, format,
                    validatedKey, lastInputPtsUs ?: -1)
                isolationInputBuffers = 0
                isolationInputBytes = 0
                isolationMaxInputBytes = 0
                isolationInputKeyFrames = 0
                isolationFirstInputPtsUs = -1
                isolationLastInputPtsUs = -1
                isolationMaxInputPtsGapUs = 0
                isolationHasInputProgress = false
                isolationMaxInputProgressGapNs = 0
                isolationOutputBuffers = 0
                isolationPictures = 0
                isolationDiscardedPictures = 0
                isolationOutputBytes = 0
                isolationMaxOutputBytes = 0
                isolationFirstPtsUs = -1
                isolationLastPtsUs = -1
                isolationMaxPtsGapUs = 0
                isolationConfigBuffers = 0
                isolationEmptyBuffers = 0
                isolationInvalidOutputs = 0
                isolationStaleOutputs = 0
                isolationHasOutputProgress = false
                isolationMaxOutputProgressGapNs = 0
                isolationReleaseFailures = 0
                isolationReleaseAttempts = 0
                isolationReleaseSuccesses = 0
                isolationBoundaryHeldPictures = 0
                isolationDequeuedUnits = 0
                isolationDequeuedBytes = 0
                isolationPredecodeDiscards = 0
                isolationBoundaryWaitingDiscards = 0
                isolationBoundaryQueuedUnits = queuedPackets()
                isolationFirstDequeuedPtsUs = -1
                isolationLastDequeuedPtsUs = -1
                isolationMaxDequeuedPtsGapUs = 0
                isolationMaxDequeueGapNs = 0
                isolationHasSnapshot = false
                isolationSnapshotRequested = true
            }
            if (request.mode == IsolationMode.NORMAL && isolationMode != IsolationMode.NORMAL)
                publishIsolationSnapshot()
            if (request.mode == IsolationMode.NORMAL && isolationMode != IsolationMode.NORMAL &&
                (predecodeIsolation() || request.retireForRecovery)) {
                isolationActivation?.applied?.invoke(false)
                isolationActivation = null
                // Native retirement is owned by this worker, never close/join from SET_MODE.
                retireAtWorkerBoundary()
                request.applied(true)
                return
            }
            isolationMode = request.mode
            if (request.mode == IsolationMode.NORMAL) isolationIngress = null
            while (request.mode != IsolationMode.NORMAL && heldOutput >= 0) {
                val held = VideoOutput(heldOutput, heldPtsUs, heldBytes, heldFlags, heldPath)
                observeIsolationBuffer(held)
                observeIsolationPicture(held)
                isolationBoundaryHeldPictures++
                val index = heldOutput
                heldOutput = -1
                stage = VideoStage.OUTPUT_RELEASE
                try {
                    releaseWithoutRender(index)
                } catch (error: Exception) {
                    isolationWorkerFaulted = true
                    publishIsolationSnapshot()
                    isolationMode = IsolationMode.NORMAL
                    request.applied(false)
                    throw error
                }
                isolationDiscardedPictures++
                decodedSkipped++
                if (protectedRecoveryPictureIndex == index) protectedRecoveryPictureIndex = -1
                promoteCatchupSuccessor()
            }
        }
        if (applied && request.mode == IsolationMode.DECODE_DROP && request.fenceBeforeCut)
            isolationActivation = request
        else request.applied(applied)
    }

    private fun releaseWithoutRender(index: Int) {
        val observing = isolationMode != IsolationMode.NORMAL
        if (observing) isolationReleaseAttempts++
        try {
            decoder.releaseOutput(index, null)
            if (observing) isolationReleaseSuccesses++
        } catch (error: Exception) {
            if (observing) isolationReleaseFailures++
            throw error
        }
    }

    private fun observeIsolationBuffer(output: VideoOutput) {
        if (isolationMode == IsolationMode.NORMAL) return
        isolationOutputBuffers++
        val bytes = output.size.coerceAtLeast(0).toLong()
        isolationOutputBytes = if (Long.MAX_VALUE - isolationOutputBytes < bytes)
            Long.MAX_VALUE else isolationOutputBytes + bytes
        isolationMaxOutputBytes = maxOf(isolationMaxOutputBytes, output.size.coerceAtLeast(0))
        if (output.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) isolationConfigBuffers++
        if (output.size == 0) isolationEmptyBuffers++
        val now = clock.monotonicNs()
        if (isolationHasOutputProgress && now >= isolationLastProgressAtNs)
            isolationMaxOutputProgressGapNs = maxOf(isolationMaxOutputProgressGapNs,
                saturatedGap(now, isolationLastProgressAtNs))
        isolationLastProgressAtNs = now
        isolationHasOutputProgress = true
    }

    private fun observeIsolationPicture(output: VideoOutput) {
        if (isolationMode == IsolationMode.NORMAL) return
        isolationPictures++
        val previous = isolationLastPtsUs
        if (previous >= 0 && output.ptsUs >= previous)
            isolationMaxPtsGapUs = maxOf(isolationMaxPtsGapUs, output.ptsUs - previous)
        if (isolationFirstPtsUs < 0) isolationFirstPtsUs = output.ptsUs
        isolationLastPtsUs = output.ptsUs
    }

    private fun observeIsolationInput(packet: AccessUnit) {
        if (isolationMode == IsolationMode.NORMAL) return
        isolationInputBuffers++
        val bytes = packet.bytes.size.toLong()
        isolationInputBytes = if (Long.MAX_VALUE - isolationInputBytes < bytes)
            Long.MAX_VALUE else isolationInputBytes + bytes
        isolationMaxInputBytes = maxOf(isolationMaxInputBytes, packet.bytes.size)
        if (packet.keyFrame) isolationInputKeyFrames++
        if (isolationLastInputPtsUs >= 0)
            isolationMaxInputPtsGapUs = maxOf(isolationMaxInputPtsGapUs, packet.ptsUs - isolationLastInputPtsUs)
        if (isolationFirstInputPtsUs < 0) isolationFirstInputPtsUs = packet.ptsUs
        isolationLastInputPtsUs = packet.ptsUs
        val now = clock.monotonicNs()
        if (isolationHasInputProgress && now >= isolationLastInputProgressAtNs)
            isolationMaxInputProgressGapNs = maxOf(isolationMaxInputProgressGapNs,
                saturatedGap(now, isolationLastInputProgressAtNs))
        isolationLastInputProgressAtNs = now
        isolationHasInputProgress = true
    }

    private fun saturatedGap(end: Long, start: Long): Long {
        val gap = end - start
        return if (gap < 0) Long.MAX_VALUE else gap
    }

    private fun invalidIsolationOutput() {
        if (isolationMode != IsolationMode.NORMAL) isolationInvalidOutputs++
    }

    private fun staleIsolationOutput() {
        if (isolationMode != IsolationMode.NORMAL) isolationStaleOutputs++
    }

    internal fun protectRecoveryPicture(ptsUs: Long): Boolean {
        if (decodedOutputPtsUs != ptsUs || decodedOutputIndex < 0) return false
        protectedRecoveryPictureIndex = decodedOutputIndex
        return true
    }
    private fun schedulingClock(ptsUs: Long): VideoSchedulingClock = videoTimeline.schedule(ptsUs)
    private fun mappingRevision(): Long = videoTimeline.revision()

    private fun reportPresentationBasis(mode: AudioLedPresentation.Mode, nowNs: Long) {
        if (mode == AudioLedPresentation.Mode.RECOVERY) return
        if (lastPresentationMode != mode) {
            lastPresentationMode = mode
            presentationModeReportPending = true
        }
        if (!presentationModeReportPending ||
            lastPresentationModeLogAtNs?.let { nowNs - it < 1_000_000_000L } == true) return
        presentationModeReportPending = false
        lastPresentationModeLogAtNs = nowNs
        onPresentationBasis(mode)
    }

    init {
        require(format.width in 1..8192 && format.height in 1..8192 && format.frameRate in 0..240 &&
            format.rotation in listOf(0, 90, 180, 270) && generation > 0) { "Invalid video output format" }
        decoder = try {
            requireSupportedRotation(format.videoColor != null, format.rotation)
            factory(format) { if (running.get()) onPresented() }
        } catch (e: Exception) { throw failure(e) }
        supportsRenderedStatistics = decoder.supportsRenderedStatistics
        decoder.statisticsDemand { statisticsEpoch() != 0L }
        decoder.renderedStatistics { pts, atNs ->
            if (running.get()) {
                onRendered(pts)
                RemoteDiagnostics.recorder.videoTiming(diagnosticSession, diagnosticGeneration)?.let {
                    it.callback(pts, atNs, clock.monotonicNs(), mappingRevision())
                }
            }
            diagnosticVideo(DiagnosticVideoStage.RENDERED, pts, sourceAtNs = atNs)
            val epoch = statisticsEpoch()
            if (running.get() && epoch != 0L) {
                pathStatistics.rendered(pts, atNs, epoch)
                renderedObservation = epoch to SourceTimestampObservation(pts, atNs)
                renderedFrames.incrementAndGet()
            }
        }
        stage = VideoStage.START
        try {
            report(decoder.description)
            publishPresentation()
        } catch (e: Exception) {
            try { decoder.close() } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            throw failure(e)
        }
    }

    override fun step() {
        try {
            stepVideo()
        } catch (error: Exception) {
            if (isolationMode != IsolationMode.NORMAL || isolationFenceInProgress) {
                isolationWorkerFaulted = true
                publishIsolationSnapshot()
            }
            throw error
        } finally {
            publishRequestedIsolationSnapshot()
        }
    }

    private fun stepVideo() {
        applyIsolationAtBoundary()
        if (!running.get()) return
        val activation = isolationActivation
        if (activation != null && !activation.stillCurrent()) {
            isolationActivation = null
            retireAtWorkerBoundary()
            activation.applied(false)
            return
        }
        if (isolationAwaitingKey) {
            manualAudioHold = null
            val packet = waiting ?: nextVideoPacket()
            waiting = null
            if (packet == null) return
            validatePredecodePacket(packet)
            if (!packet.keyFrame) {
                isolationBoundaryWaitingDiscards++
                return
            }
            val codec = when (format.mime) {
                "video/avc" -> "h264"
                "video/hevc" -> "h265"
                "video/av01" -> "av1"
                else -> throw PlaybackException("Unsupported isolation recovery codec", "UNSUPPORTED_CONFIG")
            }
            org.screencopy.receiver.protocol.RandomAccessPoint.verify(codec, packet.bytes, format.configuration)
            isolationAwaitingKey = false
            waiting = packet
            waitingAtNs = clock.monotonicNs()
        }
        if (predecodeIsolation()) {
            manualAudioHold = null
            onPlaybackStep()
            val boundaryWaiting = waiting != null
            val packet = waiting ?: nextVideoPacket()
            waiting = null
            if (packet != null) {
                validatePredecodePacket(packet)
                if (boundaryWaiting) isolationBoundaryWaitingDiscards++
                else isolationPredecodeDiscards++
            }
            return
        }
        applyDueRotation(clock.monotonicNs())
        val diagnostics = RemoteDiagnostics.recorder
        if (diagnostics.enabled("receiver", diagnosticSession, DiagnosticKind.VIDEO_PROGRESS) &&
            diagnosticConfigurationCapture != diagnostics.captureIdentity) {
            diagnosticConfigurationCapture = diagnostics.captureIdentity
            diagnostics.videoConfigured("receiver", diagnosticSession, diagnosticGeneration, DiagnosticVideoConfiguration(
                    DiagnosticCodec.from(format.mime), format.width, format.height, format.frameRate, supportsRenderedStatistics))
        }
        onPlaybackStep()
        var holdingFutureOutput = false
        if (heldOutput >= 0) {
            val audioLed = audioLedPresentation
            val firstPicture = renderSubmitted == 0L
            stage = VideoStage.CLOCK
            // Only decoded pictures are replaceable; keep admitting every compressed dependency.
            for (index in 0 until 8) {
                if (!running.get()) return
                stage = VideoStage.CLOCK
                val independent = schedulingClock(heldPtsUs)
                delayUs = independent.delayUs
                if (protectedRecoveryPictureIndex == heldOutput) {
                    if (manualAudioHold != null) manualAudioHold = null
                    break
                }
                val decision = audioLed?.schedule(heldPtsUs, independent, recovery = false, first = firstPicture)
                val hold = decision?.mode.takeIf { audioLed?.estimated == true && decision?.due == false }
                    ?: successorAudioHold(audioLed, independent, firstPicture)
                if (manualAudioHold != hold) manualAudioHold = hold
                if (audioLed?.estimated == true && decision?.due == false) {
                    if (!presentationOwnerCurrent()) break
                    // Park one successor without draining early pictures. Let codec backpressure bound the rest.
                    val newer = catchupSuccessor ?: dequeuePicture()
                    if (!running.get()) {
                        manualAudioHold = null
                        return
                    }
                    if (newer == null) break
                    catchupSuccessor = newer
                    if (protectedRecoveryPictureIndex == newer.index) {
                        manualAudioHold = null
                        stage = VideoStage.OUTPUT_RELEASE
                        releaseWithoutRender(heldOutput)
                        diagnosticVideo(DiagnosticVideoStage.SKIPPED, heldPtsUs, reason = DiagnosticReason.REPLACED)
                        decodedSkipped++
                        promoteCatchupSuccessor()
                    }
                    break
                }
                if ((decision?.delayUs ?: delayUs)?.let { it < 0 } != true ||
                    heldForAudio && decision?.mode != AudioLedPresentation.Mode.AUDIO) break
                if (audioLed != null && !presentationOwnerCurrent()) break
                val newer = catchupSuccessor ?: dequeuePicture() ?: break
                if (!running.get()) return
                if (audioLed != null) {
                    // Keep the due picture if replacement would defer this submission. The single
                    // successor is promoted after submission, not accumulated in a decoded FIFO.
                    if (protectedRecoveryPictureIndex == newer.index ||
                        !audioLed.admitCatchup(this, heldPtsUs, newer.ptsUs, independent,
                            checkNotNull(decision).mode, firstPicture,
                            { running.get() && presentationOwnerCurrent() }, clock::monotonicNs)) {
                        catchupSuccessor = newer
                        break
                    }
                }
                val wasHeldForFuture = heldForFuture
                catchupSuccessor = null
                stage = VideoStage.OUTPUT_RELEASE
                releaseWithoutRender(heldOutput)
                diagnosticVideo(DiagnosticVideoStage.SKIPPED, heldPtsUs, reason = DiagnosticReason.REPLACED)
                decodedSkipped++
                hold(newer)
                heldForAudio = decision?.mode == AudioLedPresentation.Mode.AUDIO
                heldForFuture = wasHeldForFuture
            }
            if (!running.get()) return
            stage = VideoStage.CLOCK
            val timing = diagnostics.videoTiming(diagnosticSession, diagnosticGeneration)
            val schedulingClock = schedulingClock(heldPtsUs)
            val recoveryPicture = protectedRecoveryPictureIndex == heldOutput
            val presentation = audioLed?.schedule(heldPtsUs, schedulingClock, recoveryPicture, firstPicture)
            holdingFutureOutput = presentation?.due == false
            val hold = presentation?.mode.takeIf { audioLed?.estimated == true && holdingFutureOutput }
                ?: successorAudioHold(audioLed, schedulingClock, firstPicture || recoveryPicture)
            if (manualAudioHold != hold) manualAudioHold = hold
            if (holdingFutureOutput) heldForFuture = true
            if (presentation?.mode == AudioLedPresentation.Mode.AUDIO) heldForAudio = true
            if (presentation?.mode == AudioLedPresentation.Mode.WAIT_AUDIO) {
                if (followingAudio) followingAudio = false
                reportPresentationBasis(presentation.mode, schedulingClock.readAtNs)
            }
            if (presentation != null && audioLed?.estimated != true)
                reportPresentationBasis(presentation.mode, schedulingClock.readAtNs)
            // Sustained lateness permits immediate output, not a shifted timeline that retains delay.
            val stalePolicy = dropStaleOutput && !recoveryPicture && !heldForAudio && catchupSuccessor == null &&
                (presentation == null || presentation.mode == AudioLedPresentation.Mode.INDEPENDENT)
            if (stalePolicy && schedulingClock.delayUs?.let { it < -250_000 } == true) {
                if (staleSinceNs == null) staleSinceNs = schedulingClock.readAtNs
                if (lastStalePtsUs?.let { heldPtsUs > it } != false) {
                    stalePictures = (stalePictures + 1).coerceAtMost(3)
                    lastStalePtsUs = heldPtsUs
                }
                if ((stalePictures >= 3 &&
                    elapsedNs(schedulingClock.readAtNs, checkNotNull(staleSinceNs))?.let { it >= 500_000_000L } == true) ||
                    elapsedNs(schedulingClock.readAtNs, heldAtNs)?.let { it >= 500_000_000L } == true) {
                    presentLateOutput = true
                }
            } else {
                resetStaleRun()
                presentLateOutput = false
            }
            val mappingBefore = schedulingClock.mappingRevision
            delayUs = presentation?.delayUs ?: schedulingClock.delayUs
            // Retain a possibly final static-screen update, but keep admitting codec dependencies.
            val waitingForLatest = presentation?.due == false ||
                stalePolicy && delayUs?.let { it < -250_000 } == true && !presentLateOutput
            val scheduleNowNs = schedulingClock.readAtNs
            applyDueRotation(scheduleNowNs)
            // Waiting for this picture's own deadline lets catch-up replace it forever with future output.
            val rotationReady = presentedRotation == -1 || heldRotation == presentedRotation ||
                scheduleNowNs >= lastSubmittedAtNs
            if (!waitingForLatest && rotationReady) {
                stage = VideoStage.OUTPUT_RELEASE
                requireSupportedRotation(format.videoColor != null, heldRotation)
                if (presentedRotation == -1 && heldRotation == 0) {
                    if (BuildConfig.DEBUG) GeometryTrace.event(this, "receiver.rotation.callback", 0, related = format)
                    onRotation(0)
                    presentedRotation = 0
                }
                if (!running.get()) return
                if (format.videoColor != null && !outputAvailable())
                    throw PlaybackException("HDR output became unavailable; restart casting with SDR", "UNSUPPORTED_CONFIG")
                val renderDelayUs = delayUs?.coerceAtLeast(0) ?: 0
                val scheduleAtNs = scheduleNowNs
                val requestedNs = Math.addExact(scheduleAtNs, Math.multiplyExact(renderDelayUs, 1_000L))
                val renderAtNs = if (audioLed == null)
                    maxOf(requestedNs, lastSubmittedAtNs, videoTimeline.schedule(heldPtsUs).readAtNs) else scheduleNowNs
                val mappingAfter = if (timing != null) mappingRevision() else 0L
                val independentDeadline = presentation == null || presentation.mode == AudioLedPresentation.Mode.INDEPENDENT
                val intendedNs = if (timing != null && independentDeadline) delayUs?.let {
                    try { Math.addExact(scheduleAtNs, Math.multiplyExact(it, 1_000L)) }
                    catch (_: ArithmeticException) { null }
                } else null
                val timingEnabled = diagnostics.enabled("receiver", diagnosticSession, DiagnosticKind.VIDEO_PROGRESS)
                val callAtNs = if (timingEnabled) clock.monotonicNs() else null
                val admittedAtNs = if (audioLed == null) renderAtNs else
                    audioLed.admit(this, heldPtsUs, checkNotNull(presentation).mode, recoveryPicture, firstPicture,
                        schedulingClock, { running.get() && presentationOwnerCurrent() }, clock::monotonicNs)
                if (admittedAtNs != null) {
                    if (audioLed != null) {
                        val follows = presentation?.mode == AudioLedPresentation.Mode.AUDIO
                        if (followingAudio != follows) followingAudio = follows
                    }
                    if (audioLed?.estimated == true && !audioLed.androidEstimated)
                        reportPresentationBasis(checkNotNull(presentation).mode, admittedAtNs)
                    val statisticsEpoch = statisticsEpoch()
                    if (statisticsEpoch != 0L) pathStatistics.scheduled(heldPtsUs, heldPath, statisticsEpoch)
                    val token = timing?.begin(heldPtsUs, intendedNs, admittedAtNs, mappingAfter,
                        mappingBefore == mappingAfter, schedulingClock.takeIf { independentDeadline }, scheduleAtNs,
                        independent = independentDeadline)
                    var releaseSucceeded = false
                    try {
                        decoder.releaseOutput(heldOutput, admittedAtNs)
                        releaseSucceeded = true
                        if (delayUs?.let { it < -250_000 } == true) lateRendered++
                        if (BuildConfig.DEBUG) GeometryTrace.event(this, "receiver.release", heldRotation,
                            format.width, format.height, ptsUs = heldPtsUs, related = format, timeNs = admittedAtNs)
                        lastSubmittedAtNs = admittedAtNs
                        if (presentedRotation != heldRotation) {
                            presentedRotation = heldRotation
                            pendingRotation = admittedAtNs to heldRotation
                            applyDueRotation(clock.monotonicNs())
                        }
                        if (protectedRecoveryPictureIndex == heldOutput) protectedRecoveryPictureIndex = -1
                    } finally {
                        timing?.finish(token, releaseSucceeded)
                    }
                    val returnedAtNs = if (timingEnabled) clock.monotonicNs() else null
                    diagnosticVideo(DiagnosticVideoStage.RELEASED, heldPtsUs, sourceAtNs = admittedAtNs,
                        delayUs = schedulingClock.delayUs,
                        heldNs = callAtNs?.let { elapsedNs(it, heldAtNs) },
                        releaseCallNs = if (returnedAtNs != null && callAtNs != null) elapsedNs(returnedAtNs, callAtNs) else null)
                    renderSubmitted++
                    if (heldForFuture && pendingOutputAtNs != null)
                        pendingOutputAtNs = clock.monotonicNs()
                    heldOutput = -1
                        if (audioLed?.androidEstimated == true)
                            reportPresentationBasis(checkNotNull(presentation).mode, admittedAtNs)
                    reportPresentation()
                    promoteCatchupSuccessor()
                }
            }
        } else if (manualAudioHold != null) manualAudioHold = null

        if (waiting == null) {
            waiting = nextVideoPacket()
            waitingAtNs = clock.monotonicNs()
            inputStallPaused = false
        }
        val packet = waiting
        if (packet != null) {
            inputBytes = packet.bytes.size
            inputKeyFrame = packet.keyFrame
            inputCapacity = 0
            stage = VideoStage.CLOCK
            delayUs = if (packet.ptsUs >= 0) videoTimeline.schedule(packet.ptsUs).delayUs else null
            stage = VideoStage.INPUT_KEYFRAME
            if (!firstKeyFrame && !packet.keyFrame) fail(VideoFault.FIRST_KEYFRAME)
            if (packet.ptsUs < 0 || lastInputPtsUs?.let { packet.ptsUs < it } == true) fail(VideoFault.INPUT_PTS)
            requireSupportedRotation(format.videoColor != null, packet.rotation)
            stage = VideoStage.INPUT_DEQUEUE
            val index = decoder.dequeueInput()
            if (index >= 0) {
                stage = VideoStage.INPUT_BUFFER
                try {
                    hdrAdmission?.validate(packet.bytes)
                    windowsAv1Admission?.validate(packet)
                }
                catch (error: org.screencopy.receiver.protocol.ProtocolException) {
                    throw PlaybackException(checkNotNull(error.message), error.code).apply { initCause(error) }
                }
                val input = decoder.input(index) ?: fail(VideoFault.INPUT_BUFFER)
                inputCapacity = input.capacity()
                if (inputCapacity < packet.bytes.size) fail(VideoFault.INPUT_CAPACITY)
                input.clear()
                input.put(packet.bytes)
                videoTimeline.anchorVideo(packet.ptsUs)
                stage = VideoStage.INPUT_QUEUE
                decoder.queueInput(index, packet.bytes.size, packet.ptsUs, packet.keyFrame)
                observeIsolationInput(packet)
                diagnosticVideo(DiagnosticVideoStage.DECODER_INPUT, packet.ptsUs, packet.bytes.size.toLong(),
                    keyFrame = packet.keyFrame)
                rotations.offer(packet.ptsUs, packet.rotation)
                lastInputPtsUs = packet.ptsUs
                queuedFrames++
                if (pendingOutputAtNs == null && lastOutputPtsUs?.let { packet.ptsUs > it } != false)
                    pendingOutputAtNs = clock.monotonicNs()
                firstKeyFrame = true
                waiting = null
            } else if (holdingFutureOutput) {
                inputStallPaused = true
                LockSupport.parkNanos(2_000_000L)
                if (Thread.interrupted()) throw InterruptedException()
            } else if (inputStallPaused) {
                // Codec backpressure during an intentional output hold is not an input stall.
                waitingAtNs = clock.monotonicNs()
                inputStallPaused = false
            } else if (clock.monotonicNs() - waitingAtNs > 3_000_000_000L) fail(VideoFault.INPUT_STALL)
        }
        if (heldOutput < 0) dequeuePicture()?.let(::hold)
        // Future pictures are not stale. Retain the held picture and at most one
        // successor; bounded codec buffers backpressure further admission.
        if (heldOutput < 0 && pendingOutputAtNs?.let { clock.monotonicNs() - it > 3_000_000_000L } == true)
            fail(VideoFault.OUTPUT_STALL)
    }

    private fun applyDueRotation(nowNs: Long) {
        val pending = pendingRotation ?: return
        if (nowNs < pending.first || !running.get()) return
        pendingRotation = null
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "receiver.rotation.callback", pending.second, related = format)
        onRotation(pending.second)
    }

    private fun elapsedNs(end: Long, start: Long): Long? {
        if (end < start) return null
        return try { Math.subtractExact(end, start) } catch (_: ArithmeticException) { Long.MAX_VALUE }
    }

    private fun resetStaleRun() {
        staleSinceNs = null
        lastStalePtsUs = null
        stalePictures = 0
    }

    private fun dequeuePicture(): VideoOutput? {
        stage = VideoStage.OUTPUT_DEQUEUE
        val output = decoder.dequeueOutput()
        if (output != null) {
            observeIsolationBuffer(output)
            stage = VideoStage.OUTPUT_VALIDATE
            outputBytes = output.size
            outputFlags = output.flags
            if (output.size < 0 || output.index < 0 || output.index == heldOutput) {
                invalidIsolationOutput()
                if (isolationMode == IsolationMode.DECODE_DROP && output.index >= 0 && output.index != heldOutput)
                    releaseWithoutRender(output.index)
                fail(VideoFault.OUTPUT_METADATA)
            }
            if (output.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                if (isolationMode == IsolationMode.DECODE_DROP && output.index >= 0)
                    releaseWithoutRender(output.index)
                fail(VideoFault.END_OF_STREAM)
            }
            if (output.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 || output.size == 0) {
                stage = VideoStage.OUTPUT_RELEASE
                releaseWithoutRender(output.index)
            } else {
                diagnosticVideo(DiagnosticVideoStage.DECODED, output.ptsUs, output.size.toLong())
                if (discardOutputBeforePts?.let { output.ptsUs < it } == true) {
                    staleIsolationOutput()
                    if (output.ptsUs >= 0 && lastOutputPtsUs?.let { output.ptsUs < it } != true) {
                        decodedFrames++
                        RemoteDiagnostics.recorder.videoTiming(diagnosticSession, diagnosticGeneration)
                            ?.decoded(output.ptsUs, null, hasAvailability = false)
                    }
                    releaseWithoutRender(output.index)
                    diagnosticVideo(DiagnosticVideoStage.SKIPPED, output.ptsUs, reason = DiagnosticReason.STALE)
                    decodedSkipped++
                    return null
                }
                stage = VideoStage.CLOCK
                val timing = RemoteDiagnostics.recorder.videoTiming(diagnosticSession, diagnosticGeneration)
                val schedulingClock = if (output.ptsUs >= 0) schedulingClock(output.ptsUs) else null
                val mappingBefore = schedulingClock?.mappingRevision ?: 0L
                delayUs = schedulingClock?.delayUs
                stage = VideoStage.OUTPUT_VALIDATE
                if (output.ptsUs < 0 || lastOutputPtsUs?.let { output.ptsUs < it } == true) {
                    invalidIsolationOutput()
                    if (isolationMode == IsolationMode.DECODE_DROP && output.index >= 0)
                        releaseWithoutRender(output.index)
                    fail(VideoFault.OUTPUT_PTS)
                }
                observeIsolationPicture(output)
                timing?.decoded(output.ptsUs, delayUs, mappingBefore == mappingRevision(), mapping = mappingBefore)
                lastOutputPtsUs = output.ptsUs
                val statisticsEpoch = statisticsEpoch()
                if (statisticsEpoch != 0L) pathStatistics.decoded(output.path, statisticsEpoch)
                decodedFrames++
                decodedOutputIndex = output.index
                decodedOutputPtsUs = output.ptsUs
                onDecoded(output.ptsUs)
                // A codec may omit an earlier picture; latest output PTS, not 1:1 counts, proves progress.
                pendingOutputAtNs = if (lastInputPtsUs?.let { output.ptsUs >= it } != false) null else clock.monotonicNs()
                if (isolationMode == IsolationMode.DECODE_DROP) {
                    stage = VideoStage.OUTPUT_RELEASE
                    releaseWithoutRender(output.index)
                    if (protectedRecoveryPictureIndex == output.index) protectedRecoveryPictureIndex = -1
                    isolationDiscardedPictures++
                    isolationActivation?.let {
                        isolationActivation = null
                        it.applied(true)
                    }
                    decodedSkipped++
                    return null
                }
                return output
            }
        }
        return null
    }

    private fun hold(output: VideoOutput) {
        val rotation = rotations.at(output.ptsUs)
        heldOutput = output.index
        heldForAudio = false
        heldForFuture = false
        heldPtsUs = output.ptsUs
        heldPath = output.path
        heldBytes = output.size
        heldFlags = output.flags
        heldRotation = rotation
        heldAtNs = clock.monotonicNs()
        outputBytes = output.size
        outputFlags = output.flags
        val audioLed = audioLedPresentation
        if (audioLed?.estimated == true && isolationMode == IsolationMode.NORMAL) {
            val presentation = audioLed.schedule(heldPtsUs, schedulingClock(heldPtsUs),
                recovery = protectedRecoveryPictureIndex == heldOutput, first = renderSubmitted == 0L)
            val hold = presentation.mode.takeUnless { presentation.due }
            if (manualAudioHold != hold) manualAudioHold = hold
        }
    }

    private fun promoteCatchupSuccessor() {
        val successor = catchupSuccessor ?: return
        catchupSuccessor = null
        hold(successor)
    }

    private fun successorAudioHold(audioLed: AudioLedPresentation?, clock: VideoSchedulingClock,
                                   recovery: Boolean): AudioLedPresentation.Mode? {
        if (audioLed?.estimated != true || recovery) return null
        val successor = catchupSuccessor ?: return null
        // Keep the hold visible while releasing a due predecessor of an early successor.
        val presentation = audioLed.schedule(successor.ptsUs, clock,
            recovery = protectedRecoveryPictureIndex == successor.index, first = false)
        return presentation.mode.takeUnless { presentation.due }
    }

    private fun reportPresentation() {
        if (decodedSkipped == lastReportedSkipped && lateRendered == lastReportedLate) return
        val now = clock.monotonicNs()
        if (lastPresentationEventNs?.let { now - it < 1_000_000_000L } == true) return
        publishPresentation()
        lastPresentationEventNs = now
        lastReportedSkipped = decodedSkipped
        lastReportedLate = lateRendered
    }

    private fun publishPresentation() {
        val diagnostic = snapshot()
        val callback = onPresentation
        AudioDiagnosticReports.dispatcher.publishAction { callback(diagnostic) }
    }

    private fun snapshot(fault: VideoFault = VideoFault.NONE, exception: String = "None", codec: VideoCodecFailure? = null) =
        VideoDiagnostic(stage, fault, exception, generation, format.width, format.height, format.rotation, format.frameRate,
            delayUs, if (heldOutput >= 0) (clock.monotonicNs() - heldAtNs).coerceAtLeast(0) / 1000 else 0,
            inputBytes, inputCapacity, inputKeyFrame, outputBytes, outputFlags, queuedFrames, decodedFrames,
            renderSubmitted, decodedSkipped, lateRendered, codec?.errorCode, codec?.recoverable ?: false, codec?.transient ?: false,
            when (format.mime) { "video/avc" -> "H264"; "video/hevc" -> "H265"; "video/av01" -> "AV1"; else -> "UNKNOWN" },
            if (waiting != null) (clock.monotonicNs() - waitingAtNs).coerceAtLeast(0) / 1000 else 0,
            pendingOutputAtNs?.let { (clock.monotonicNs() - it).coerceAtLeast(0) / 1000 } ?: 0)

    private fun fail(fault: VideoFault): Nothing = throw VideoPlaybackException(snapshot(fault, "VideoPlaybackException"))

    private fun failure(error: Exception): VideoPlaybackException {
        if (error is VideoPlaybackException) return error
        val original = if (error is VideoInitializationFailure) error.failure else error
        if (error is VideoInitializationFailure) stage = error.stage
        val codec = original as? VideoCodecFailure
        val fault = when {
            original is PlaybackException && original.code == "UNSUPPORTED_CONFIG" -> VideoFault.UNSUPPORTED
            codec?.errorCode == 1100 -> VideoFault.CODEC_RESOURCE
            codec?.errorCode == 1101 -> VideoFault.CODEC_RECLAIMED
            stage == VideoStage.CLOCK -> VideoFault.CLOCK_FAILURE
            else -> VideoFault.CODEC_API
        }
        val exception = if (codec != null) "CodecException" else
            original.javaClass.simpleName.takeIf { it.matches(Regex("[A-Za-z0-9_$]{1,64}")) } ?: "Exception"
        return VideoPlaybackException(snapshot(fault, exception, codec), error)
    }

    override fun describeFailure(error: Exception): String {
        val diagnostic = failure(error).diagnostic
        if (RemoteDiagnostics.recorder.enabled("receiver", diagnosticSession, DiagnosticKind.VIDEO_PROGRESS))
            RemoteDiagnostics.recorder.observe("receiver", diagnosticSession, DiagnosticKind.VIDEO_PROGRESS,
                DiagnosticStage.FAILED, 1, diagnosticGeneration, pts = waiting?.ptsUs ?: lastInputPtsUs ?: -1,
                reason = DiagnosticReason.FAILURE, metadata = DiagnosticVideoFailure(diagnostic.stage, diagnostic.fault))
        if (error is AudioClockException) return super.describeFailure(error)
        val admissionError = (error as? PlaybackException)?.cause as? org.screencopy.receiver.protocol.ProtocolException
        val reason = admissionError?.message?.let { ": $it" } ?: ""
        return "Video stage=${diagnostic.stage} exception=${diagnostic.exceptionType}$reason: Video failure: ${diagnostic.logMessage()}"
    }

    override fun release() {
        check(isolationCallbackFence?.get() != false) { "Rendered callback fence did not settle" }
        RemoteDiagnostics.recorder.observe("receiver", diagnosticSession, DiagnosticKind.VIDEO_PROGRESS,
            DiagnosticStage.RESET, 1, diagnosticGeneration, pts = lastOutputPtsUs ?: -1, reason = DiagnosticReason.STOPPED)
        stage = VideoStage.CLOSE
        pathStatistics.close()
        try { decoder.close() } catch (e: Exception) {
            if (isolationMode != IsolationMode.NORMAL) {
                isolationWorkerFaulted = true
                publishIsolationSnapshot()
            }
            throw failure(e)
        }
    }

    companion object {
        internal fun requireSupportedRotation(hdr: Boolean, rotation: Int) {
            require(rotation in listOf(0, 90, 180, 270))
            if (hdr && rotation != 0) {
                android.util.Log.e("ScreenCopyReceiver", "event=UNSUPPORTED_HDR_ROTATION rotation=$rotation")
                throw PlaybackException("HDR picture rotation is unsupported by direct SurfaceView output", "UNSUPPORTED_CONFIG")
            }
        }

        fun mediaFormat(format: VideoFormat): MediaFormat {
            require(format.width in 1..8192 && format.height in 1..8192) { "Unsupported video dimensions" }
            require(format.frameRate in 0..240) { "Unsupported video frame rate" }
            require(format.rotation in listOf(0, 90, 180, 270)) { "Invalid video rotation" }
            return MediaFormat.createVideoFormat(format.mime, format.width, format.height).apply {
                if (format.frameRate > 0) setInteger(MediaFormat.KEY_FRAME_RATE, format.frameRate)
                setInteger(MediaFormat.KEY_ROTATION, 0)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8 * 1024 * 1024)
                if (format.windowsAv1Sdr)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8)
                format.videoColor?.let { color ->
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    color.staticMetadata?.let { setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, it.descriptor()) }
                    if (format.toneMapToSdr) {
                        require(android.os.Build.VERSION.SDK_INT >= 31) { "Decoder HDR-to-SDR requires Android 12 or newer" }
                        setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    }
                }
                format.configuration.forEachIndexed { index, bytes ->
                    setByteBuffer("csd-$index", ByteBuffer.wrap(bytes))
                }
            }
        }
    }
}

internal fun findPreferredDecoder(format: MediaFormat,
    candidates: List<MediaCodecInfo>? = null): String? {
    if (format.containsKey(MediaFormat.KEY_PROFILE) &&
        format.getInteger(MediaFormat.KEY_PROFILE) == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) {
        val selected = if (candidates == null) HdrDecoderCapabilities.find(format) else HdrDecoderCapabilities.find(format, candidates)
        return selected ?: throw PlaybackException(HdrDecoderCapabilities.rejection(format,
            candidates ?: MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()), "UNSUPPORTED_CONFIG")
    }
    val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
    val available = candidates ?: MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
    return available.asSequence()
        .filter { !it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, true) } }
        .sortedBy { isSoftwareDecoder(it) }
        .firstOrNull { it.getCapabilitiesForType(mime).isFormatSupported(format) }?.name
        ?: throw PlaybackException(HdrDecoderCapabilities.rejection(format, available), "UNSUPPORTED_CONFIG")
}

internal fun isSoftwareDecoder(info: MediaCodecInfo): Boolean =
    if (android.os.Build.VERSION.SDK_INT >= 29) !info.isHardwareAccelerated
    else info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android.")
