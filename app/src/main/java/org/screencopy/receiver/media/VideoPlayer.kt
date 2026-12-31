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
    private fun diagnosticVideo(stage: DiagnosticVideoStage, pts: Long, bytes: Long = -1) {
        if (!running.get()) return
        PassiveObservations.video("receiver", diagnosticSession, diagnosticGeneration,
            stage, pts, bytes)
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
    private fun releaseWithoutRender(index: Int) = decoder.releaseOutput(index, null)

    internal fun protectRecoveryPicture(ptsUs: Long): Boolean {
        if (decodedOutputPtsUs != ptsUs || decodedOutputIndex < 0) return false
        protectedRecoveryPictureIndex = decodedOutputIndex
        return true
    }
    private fun schedulingClock(ptsUs: Long): VideoSchedulingClock = videoTimeline.schedule(ptsUs)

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
            }
            diagnosticVideo(DiagnosticVideoStage.RENDERED, pts)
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
        if (!running.get()) return
        applyDueRotation(clock.monotonicNs())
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
                        diagnosticVideo(DiagnosticVideoStage.SKIPPED, heldPtsUs)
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
                diagnosticVideo(DiagnosticVideoStage.SKIPPED, heldPtsUs)
                decodedSkipped++
                hold(newer)
                heldForAudio = decision?.mode == AudioLedPresentation.Mode.AUDIO
                heldForFuture = wasHeldForFuture
            }
            if (!running.get()) return
            stage = VideoStage.CLOCK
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
                    decoder.releaseOutput(heldOutput, admittedAtNs)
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
                    diagnosticVideo(DiagnosticVideoStage.RELEASED, heldPtsUs)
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
            waiting = next()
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
                diagnosticVideo(DiagnosticVideoStage.DECODER_INPUT, packet.ptsUs, packet.bytes.size.toLong())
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
            stage = VideoStage.OUTPUT_VALIDATE
            outputBytes = output.size
            outputFlags = output.flags
            if (output.size < 0 || output.index < 0 || output.index == heldOutput) {
                fail(VideoFault.OUTPUT_METADATA)
            }
            if (output.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                fail(VideoFault.END_OF_STREAM)
            }
            if (output.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 || output.size == 0) {
                stage = VideoStage.OUTPUT_RELEASE
                releaseWithoutRender(output.index)
            } else {
                diagnosticVideo(DiagnosticVideoStage.DECODED, output.ptsUs, output.size.toLong())
                if (discardOutputBeforePts?.let { output.ptsUs < it } == true) {
                    if (output.ptsUs >= 0 && lastOutputPtsUs?.let { output.ptsUs < it } != true) {
                        decodedFrames++
                    }
                    releaseWithoutRender(output.index)
                    diagnosticVideo(DiagnosticVideoStage.SKIPPED, output.ptsUs)
                    decodedSkipped++
                    return null
                }
                stage = VideoStage.CLOCK
                val schedulingClock = if (output.ptsUs >= 0) schedulingClock(output.ptsUs) else null
                delayUs = schedulingClock?.delayUs
                stage = VideoStage.OUTPUT_VALIDATE
                if (output.ptsUs < 0 || lastOutputPtsUs?.let { output.ptsUs < it } == true) {
                    fail(VideoFault.OUTPUT_PTS)
                }
                lastOutputPtsUs = output.ptsUs
                val statisticsEpoch = statisticsEpoch()
                if (statisticsEpoch != 0L) pathStatistics.decoded(output.path, statisticsEpoch)
                decodedFrames++
                decodedOutputIndex = output.index
                decodedOutputPtsUs = output.ptsUs
                onDecoded(output.ptsUs)
                // A codec may omit an earlier picture; latest output PTS, not 1:1 counts, proves progress.
                pendingOutputAtNs = if (lastInputPtsUs?.let { output.ptsUs >= it } != false) null else clock.monotonicNs()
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
        if (audioLed?.estimated == true) {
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
        if (error is AudioClockException) return super.describeFailure(error)
        val admissionError = (error as? PlaybackException)?.cause as? org.screencopy.receiver.protocol.ProtocolException
        val reason = admissionError?.message?.let { ": $it" } ?: ""
        return "Video stage=${diagnostic.stage} exception=${diagnostic.exceptionType}$reason: Video failure: ${diagnostic.logMessage()}"
    }

    override fun release() {
        PassiveObservations.observe("receiver", diagnosticSession, DiagnosticKind.VIDEO_PROGRESS,
            DiagnosticStage.RESET, 1, diagnosticGeneration, pts = lastOutputPtsUs ?: -1, reason = DiagnosticReason.STOPPED)
        stage = VideoStage.CLOSE
        pathStatistics.close()
        try { decoder.close() } catch (e: Exception) {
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
