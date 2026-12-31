package dev.screencopy.sender

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import dev.redrain.cast.diagnostics.*
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import dev.redrain.cast.MediaThreadDiagnostic
import dev.redrain.cast.MediaThreadRole
import dev.redrain.cast.BuildConfig
import dev.redrain.cast.capture.GeometryTrace
import org.json.JSONObject
import org.screencopy.receiver.protocol.Configuration
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Semaphore
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor

internal object NativeCaptureSlots {
    private class Slot(val owner: Any) { val quarantined = AtomicBoolean() }
    private val slots = Array(3) { AtomicReference<Slot?>() }
    fun occupied(track: Int): Boolean = slots[track].get() != null
    fun quarantined(track: Int): Boolean = slots[track].get()?.quarantined?.get() == true
    internal fun claim(track: Int, owner: Any): Boolean = slots[track].compareAndSet(null, Slot(owner))
    internal fun quarantine(track: Int, owner: Any) {
        slots[track].get()?.takeIf { it.owner === owner }?.quarantined?.set(true)
    }
    internal fun release(track: Int, owner: Any) {
        val slot = slots[track].get()
        if (slot?.owner === owner) slots[track].compareAndSet(slot, null)
    }
}

internal class CaptureRetirement {
    var safe = true
        private set
    var failure: Exception? = null
        private set

    fun warning(action: () -> Unit) {
        try { action() } catch (error: Exception) { record(error) }
    }

    fun required(action: () -> Unit): Boolean {
        return try { action(); true } catch (error: Exception) {
            safe = false
            record(error)
            false
        }
    }

    private fun record(error: Exception) {
        if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
    }
}

/** Each track owns native startup, draining and release; cancellation never waits for startup. */
internal class ProjectionCapture(
    private val context: Context, private val owner: ProjectionOwner,
    private val fail: (Exception) -> Unit,
    private val frameTrace: VideoFrameTrace? = null,
    private val audioStartForTests: ((Settings, Long, ScrcpyAdapter.Sink) -> Unit)? = null,
    private val videoStartForTests: ((Settings, Long, ScrcpyAdapter.Sink) -> Unit)? = null,
    private val closeTimeoutMillis: Long = 2000,
    private val trackStarting: ((Int, Long) -> Unit)? = null,
    private val trackStarted: ((Int, Long) -> Unit)? = null,
    private val trackFailed: ((Int, Long, Exception) -> Unit)? = null,
    private val captureLeaseForTests: ((Int) -> AutoCloseable)? = null,
    private val nativeStartupTimeoutMillis: Long = 10_000,
    private val nativeProgressTimeoutMillis: Long = 10_000,
    private val retryMinMillis: Long = 100,
    private val retryMaxMillis: Long = 2000,
    private val cleanupForTests: ((Int) -> CaptureRetirement)? = null,
    private val clockNanosForTests: (() -> Long)? = null,
    private val scheduleDeadlinesForTests: Boolean = true,
    private val sourceReadForTests: (() -> CaptureDisplay)? = null,
    private val sourceSchedulerForTests: SourceRotationReconciler.Scheduler? = null
) : Closeable {
    private class Attempt(val capture: ProjectionCapture, val track: Int, val epoch: Long) {
        val cancelled = AtomicBoolean()
        val reported = AtomicBoolean()
        val started = AtomicBoolean()
        val createdAt = capture.clockNanos()
        val progress = AtomicLong(createdAt)
        val error = AtomicReference<Exception?>()
        val resize = AtomicReference<ProjectionResize?>()
        var pendingSource: CaptureDisplay? = null
        val sourceChecks = if (track == 1) SourceRotationReconciler(
            current = { capture.isCurrent(this) },
            read = { capture.sourceReadForTests?.invoke() ?: ProjectionInventory.displays(capture.context).displays.single() },
            published = { source, width, height -> capture.logSourceSnapshot(this, source, width, height) },
            failed = { capture.reportAttempt(this, IOException("CAPTURE_FAILED: capture content size update failed", it)) },
            timedOut = {
                android.util.Log.w("ScreenCopySender", "event=PROJECTION_ROTATION_RECONCILE_TIMEOUT epoch=$epoch limit_ms=10000")
            },
            clockNanos = capture::clockNanos,
            scheduler = capture.sourceSchedulerForTests
        ) else null
        var lease: AutoCloseable? = null
        var slot = false
    }
    private class Track(track: Int) {
        val epoch = AtomicLong()
        val attempt = AtomicReference<Attempt?>()
        val wake = Semaphore(0)
        val finished = AtomicBoolean()
        val terminal = AtomicBoolean()
        val muteReleaseStarted = AtomicBoolean()
        val settled = AtomicBoolean(true)
        val executor = AtomicReference<ThreadPoolExecutor?>()
        val timer = ScheduledThreadPoolExecutor(1) { action ->
            Thread(action, "capture-deadline-$track").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
    private val tracks = Array(3) { Track(it) }
    private val currentAttempt = ThreadLocal<Attempt?>()
    private val closed = AtomicBoolean()
    private val started = AtomicBoolean()
    private val closeStarted = AtomicBoolean()
    private val cleanupFailure = AtomicReference<Exception?>()
    private val workers = mutableListOf<Thread>()
    private var muteReleaseWorker: Thread? = null
    private val workerGate = Any()
    private var video: MediaCodec? = null
    private var audio: MediaCodec? = null
    private var recorder: AudioRecord? = null
    private var input: Surface? = null
    private var renderer: ProjectionRenderer? = null
    private var videoStarted = false
    private var audioStarted = false
    private var videoSource: CaptureDisplay? = null
    private var videoGeometry: VideoGeometry? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private val rotations = VideoRotationTimeline()
    private val keyFrameRequested = AtomicBoolean()
    init {
        require(closeTimeoutMillis > 0 && nativeStartupTimeoutMillis > 0 && nativeProgressTimeoutMillis > 0)
        require(retryMinMillis > 0 && retryMaxMillis >= retryMinMillis)
    }

    fun validate(settings: Settings) = ProjectionInventory.validate(context, settings)

    fun requestKeyFrame() {
        if (closed.get()) throw IOException("CAPTURE_FAILED: video encoder is not running")
        keyFrameRequested.set(true)
    }

    fun start(settings: Settings, session: Long, sink: ScrcpyAdapter.Sink) =
        start(settings, session, sink, estimatedAudioLed = false)

    fun start(settings: Settings, session: Long, sink: ScrcpyAdapter.Sink, estimatedAudioLed: Boolean) {
        if (closed.get()) throw SessionCancelledException()
        check(started.compareAndSet(false, true)) { "Capture already started" }
        val videoOutput = if (settings.video) EncodedOutput(1, settings.videoCodec, session, sink,
            rotations::at, frameTrace, ::checkOpen, ::progress, trackFailed != null) else null
        val audioOutput = if (settings.audio) EncodedOutput(2, settings.audioCodec, session, sink,
            active = ::checkOpen, progress = ::progress, estimatedAudioLed = estimatedAudioLed) else null
        if (settings.video) worker("projection-video", MediaThreadRole.VIDEO, ::closeVideo) {
            val testStarter = videoStartForTests
            if (testStarter != null) {
                testStarter(settings, session, sink)
                return@worker
            }
            configureVideo(settings, ProjectionInventory.displays(context).displays.single())
            checkOpen()
            val output = checkNotNull(videoOutput)
            val attempt = checkNotNull(currentAttempt.get())
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) reportAttempt(attempt, IOException("CAPTURE_FAILED: capture display was removed"))
                }
                override fun onDisplayChanged(displayId: Int) {
                    if (BuildConfig.DEBUG) GeometryTrace.event(this@ProjectionCapture, "sender.display.callback", displayId)
                    if (displayId == Display.DEFAULT_DISPLAY) refreshSource(attempt)
                }
            }
            context.getSystemService(DisplayManager::class.java).registerDisplayListener(listener, Handler(Looper.getMainLooper()))
            displayListener = listener
            checkOpen()
            attachVideo()
            markStarted(1)
            while (!closed.get()) {
                checkOpen()
                updatePendingVideo(settings, sink, output, attempt)
                checkOpen()
                if (!closed.get()) {
                    if (keyFrameRequested.getAndSet(false))
                        checkNotNull(video).setParameters(android.os.Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        })
                    output.drain(checkNotNull(video), 10_000)
                }
            }
        }
        if (settings.audio) worker("projection-audio", MediaThreadRole.AUDIO, ::closeAudio) {
            startAudioTrack(settings, session, sink, checkNotNull(audioOutput))
        }
    }

    private fun checkOpen() {
        if (closed.get()) throw SessionCancelledException()
        if (owner.retired) throw IOException("CAPTURE_FAILED: projection ownership has ended")
        currentAttempt.get()?.let {
            if (tracks[it.track].terminal.get()) throw SessionCancelledException()
            if (it.cancelled.get()) throw it.error.get() ?: SessionCancelledException()
        }
    }

    internal fun stopAudio() {
        val state = tracks[2]
        if (!state.terminal.compareAndSet(false, true)) return
        state.attempt.get()?.let {
            it.cancelled.set(true)
            if (it.slot) NativeCaptureSlots.quarantine(2, it)
        }
        state.wake.release()
        if (state.finished.get()) releaseTerminalMuteAsync(state)
    }

    private fun releaseTerminalMuteAsync(state: Track) {
        if (!state.terminal.get() || !state.settled.get()) return
        var failure: Exception? = null
        try {
            synchronized(workerGate) {
                if (closed.get() || closeStarted.get() || !state.muteReleaseStarted.compareAndSet(false, true)) return
                val thread = Thread({ releaseTerminalMute() }, "capture-audio-mute-release").apply { isDaemon = true }
                muteReleaseWorker = thread
                try { thread.start() } catch (error: Exception) {
                    muteReleaseWorker = null
                    recordCleanupFailure(error)
                    failure = error
                }
            }
        } catch (error: Exception) {
            recordCleanupFailure(error)
            failure = error
        }
        failure?.let { report(IOException("AUDIO_FAILED: local audio restoration could not be scheduled", it)) }
    }

    private fun releaseTerminalMute() {
        try { owner.releasePlaybackMute(this) } catch (error: Exception) {
            recordCleanupFailure(error)
            report(IOException("AUDIO_FAILED: local audio restoration failed", error))
        }
    }

    internal fun cancel() {
        closed.set(true)
        for (track in 1..2) {
            tracks[track].attempt.get()?.let {
                it.cancelled.set(true)
                it.resize.get()?.close()
                it.sourceChecks?.close()
                if (it.slot) NativeCaptureSlots.quarantine(track, it)
            }
            tracks[track].wake.release()
            tracks[track].executor.get()?.shutdown()
        }
    }

    private fun clockNanos() = clockNanosForTests?.invoke() ?: System.nanoTime()
    internal fun progress() { currentAttempt.get()?.progress?.set(clockNanos()) }
    internal fun markStarted(track: Int) {
        checkOpen()
        val attempt = checkNotNull(currentAttempt.get())
        check(attempt.track == track)
        if (attempt.started.compareAndSet(false, true)) {
            progress()
            trackStarted?.invoke(track, attempt.epoch)
        }
    }

    private fun startAudioTrack(settings: Settings, session: Long, sink: ScrcpyAdapter.Sink, output: EncodedOutput) {
        output.restart()
        val testStarter = audioStartForTests
        if (testStarter == null) startAudio(settings, session, output)
        else testStarter(settings, session, sink)
    }

    private fun configureVideo(settings: Settings, source: CaptureDisplay) {
        val geometry = VideoEncoderPreflight.validate(settings, DisplayInventory(listOf(source)))
        val encoder = MediaCodec.createByCodecName(settings.videoEncoder).also { video = it }
        checkOpen()
        val format = videoEncoderFormat(settings, geometry.output)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        checkOpen()
        val surface = encoder.createInputSurface().also { input = it }
        checkOpen()
        encoder.start(); videoStarted = true
        checkOpen()
        videoSource = source
        videoGeometry = geometry
        android.util.Log.i("ScreenCopySender", "event=PROJECTION_VIDEO_GEOMETRY source_width=${source.width} source_height=${source.height}" +
            " source_rotation=${source.rotation} width=${geometry.output.width} height=${geometry.output.height}")
        val attempt = checkNotNull(currentAttempt.get())
        renderer = ProjectionRenderer(context, surface, geometry.output, settings, source,
            onFrame = rotations::offer, frameTrace = frameTrace, fail = { reportAttempt(attempt, it) })
        val boundRenderer = checkNotNull(renderer)
        bindVideoResize(attempt, source, boundRenderer)
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.renderer.bind", source.width, source.height,
            source.rotation ?: -1, related = renderer)
    }

    private fun bindVideoResize(attempt: Attempt, source: CaptureDisplay, boundRenderer: ProjectionRenderer) {
        attempt.resize.getAndSet(ProjectionResize(source,
            current = { isCurrent(attempt) },
            post = boundRenderer::postResize,
            resizeBuffer = boundRenderer::resizeOnGl,
            resizeDisplay = { updated ->
                if (BuildConfig.DEBUG) GeometryTrace.event(boundRenderer, "sender.buffer.resize.ack",
                    updated.width, updated.height, updated.rotation ?: -1, related = attempt)
                owner.resize(updated.width, updated.height)
            },
            applied = { updated ->
                videoSource = updated
                if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.source.commit",
                    updated.width, updated.height, updated.rotation ?: -1, related = boundRenderer)
            },
            failed = { error -> reportAttempt(attempt, if (SessionOutcome.errorCode(error) == "TIMEOUT") error
                else IOException("CAPTURE_FAILED: capture resize failed", error)) },
            clockNanos = ::clockNanos,
            timeoutNanos = TimeUnit.MILLISECONDS.toNanos(nativeProgressTimeoutMillis),
            postDisplay = owner::postVideo
        ))?.close()
    }

    private fun attachVideo() {
        val source = checkNotNull(videoSource)
        val attempt = checkNotNull(currentAttempt.get())
        val resize: (Int, Int) -> Unit = { width, height -> refreshSource(attempt, width, height) }
        val captureSurface = checkNotNull(renderer).start()
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.owner.bind", source.width, source.height, related = owner)
        checkOpen()
        owner.attach(captureSurface, source.width, source.height, resize)
    }

    private fun refreshSource(attempt: Attempt, width: Int? = null, height: Int? = null) {
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.source.request", width ?: -1, height ?: -1, related = attempt)
        if (!isCurrent(attempt)) return
        attempt.sourceChecks?.event(width, height)
    }

    private fun logSourceSnapshot(attempt: Attempt, metadata: CaptureDisplay, width: Int?, height: Int?) {
        if (!isCurrent(attempt)) return
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.source.observed", metadata.width, metadata.height,
            metadata.rotation ?: -1, related = attempt)
        if (width != null && (metadata.width != width || metadata.height != height))
            android.util.Log.i("ScreenCopySender", "event=PROJECTION_RESIZE_SUPERSEDED callback_width=$width callback_height=$height" +
                " source_width=${metadata.width} source_height=${metadata.height} source_rotation=${metadata.rotation}")
    }

    private fun updatePendingVideo(settings: Settings, sink: ScrcpyAdapter.Sink, output: EncodedOutput, attempt: Attempt) {
        val checks = attempt.sourceChecks ?: return
        checks.claim()?.let { attempt.pendingSource = it }
        val source = attempt.pendingSource
        val rasterChange = source != null &&
            ScrcpyVideoSizing.calculate(settings, DisplayInventory(listOf(source))).output != videoGeometry?.output
        if (source != null && !rasterChange) {
            attempt.pendingSource = null
            updateVideo(settings, source, output)
        }
        val resize = attempt.resize.get()
        resize?.drain(advance = !rasterChange)
        if (rasterChange && resize?.pending != true && isCurrent(attempt)) {
            attempt.pendingSource = null
            val latest = run {
                sink.awaitVideoDrain()
                checks.claim() ?: checkNotNull(source)
            }
            if (isCurrent(attempt)) updateVideo(settings, latest, output)
        }
    }

    private fun updateVideo(settings: Settings, source: CaptureDisplay, output: EncodedOutput) {
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.owner.bind", related = owner)
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.source.offer", source.width, source.height,
            source.rotation ?: -1, if (source == videoSource) 1 else 0, related = renderer)
        // Rotation keeps the validated encoder raster; native codec queries must not pause draining.
        val geometry = ScrcpyVideoSizing.calculate(settings, DisplayInventory(listOf(source)))
        if (geometry.output == videoGeometry?.output) {
            checkNotNull(currentAttempt.get()).resize.get()?.offer(source)
            return
        }
        currentAttempt.get()?.resize?.getAndSet(null)?.close()
        owner.detach()
        renderer?.close(); renderer = null
        checkOpen()
        video?.stop(); videoStarted = false
        video?.release(); video = null
        input?.release(); input = null
        checkOpen()
        output.restart()
        configureVideo(settings, source)
        attachVideo()
    }

    @SuppressLint("MissingPermission")
    private fun startAudio(settings: Settings, session: Long, output: EncodedOutput) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            throw IOException("AUDIO_FAILED: Allow audio recording or explicitly disable audio in Settings.")
        val audioFormat = AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val minimum = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) throw IOException("AUDIO_FAILED: stereo 48 kHz PCM capture is unavailable")
        val builder = AudioRecord.Builder().setAudioFormat(audioFormat).setBufferSizeInBytes(maxOf(minimum, 3840 * 8))
        if (settings.audioSource == "mic") builder.setAudioSource(MediaRecorder.AudioSource.MIC)
        else builder.setAudioPlaybackCaptureConfig(AudioPlaybackCaptureConfiguration.Builder(owner.projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build())
        val record = builder.build().also { recorder = it }
        checkOpen()
        if (record.state != AudioRecord.STATE_INITIALIZED) throw IOException("AUDIO_FAILED: audio capture initialization failed")
        val codec = if (settings.audioCodec == "raw") null else {
            MediaCodec.createByCodecName(settings.audioEncoder).also { encoder ->
                audio = encoder
                checkOpen()
                val format = audioEncoderFormat(settings)
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                checkOpen()
                encoder.start(); audioStarted = true
                checkOpen()
            }
        }
        record.startRecording()
        checkOpen()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("AUDIO_FAILED: audio recording did not start")
        owner.mutePlayback(settings, this)
        markStarted(2)
        if (codec == null) output.configure(byteArrayOf())
        val start = System.nanoTime() / 1000
        run {
            var frames = 0L
            var origin: Long? = null
            var rawPackets: RawPcmPackets? = null
            var diagnosticTimestampAt = 0L
            var diagnosticCaptureId: String? = null
            val bytes = ByteArray(3840)
            while (!closed.get()) {
                val operation = RemoteDiagnostics.recorder.operation("sender", session, DiagnosticKind.AUDIO_CAPTURE)
                RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.AUDIO_CAPTURE,
                    DiagnosticStage.BEGIN, 2, output.generation, operation = operation, count = frames, point = DiagnosticPoint.READ)
                val count = record.read(bytes, 0, bytes.size, AudioRecord.READ_NON_BLOCKING)
                RemoteDiagnostics.recorder.senderAudioRead(session, count)
                checkOpen()
                RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.AUDIO_CAPTURE,
                    if (count < 0) DiagnosticStage.FAILED else DiagnosticStage.COMPLETE,
                    2, output.generation, operation = operation, pts = origin?.let { it + frames * 1_000_000L / 48000 } ?: -1,
                    count = if (count >= 0) count.toLong() / 4 else -1, bytes = count.toLong(), point = DiagnosticPoint.READ)
                if (RemoteDiagnostics.recorder.enabled("sender", session, DiagnosticKind.AUDIO_CAPTURE)) {
                    if (diagnosticCaptureId != RemoteDiagnostics.recorder.captureIdentity) {
                        diagnosticCaptureId = RemoteDiagnostics.recorder.captureIdentity
                        diagnosticTimestampAt = 0
                    }
                    val diagnosticNow = System.nanoTime()
                    if (diagnosticNow >= diagnosticTimestampAt) {
                        diagnosticTimestampAt = diagnosticNow + RemoteDiagnostics.recorder.samplePeriodNs
                        val time = AudioTimestamp()
                        val available = try {
                            record.getTimestamp(time, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                        } catch (_: IllegalStateException) { false }
                        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.AUDIO_CAPTURE,
                            DiagnosticStage.SAMPLE, 2, output.generation,
                            metadata = DiagnosticCaptureTimestamp(available, time.framePosition, time.nanoTime))
                    }
                }
                if (count < 0) throw IOException("AUDIO_FAILED: AudioRecord read failed ($count)")
                if (count == 0) {
                    if (codec != null) output.drain(codec, 0)
                    Thread.sleep(2); continue
                }
                if (count % 4 != 0) throw IOException("AUDIO_FAILED: unaligned stereo PCM")
                if (origin == null) {
                    val stamp = AudioTimestamp()
                    val available = record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                    origin = if (available)
                        stamp.nanoTime / 1000 - stamp.framePosition * 1_000_000L / 48000 else start
                    output.captureOriginUs = origin
                    if (RemoteDiagnostics.recorder.enabled("sender", session, DiagnosticKind.AUDIO_CAPTURE))
                        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.AUDIO_CAPTURE,
                            DiagnosticStage.CONFIG, 2, pts = checkNotNull(origin),
                            metadata = DiagnosticCaptureTimestamp(available, stamp.framePosition, stamp.nanoTime))
                }
                if (codec == null) {
                    if (rawPackets == null) rawPackets = RawPcmPackets(checkNotNull(origin)) { data, pts -> output.packet(data, pts, false) }
                    checkNotNull(rawPackets).append(bytes, count)
                } else {
                    var offset = 0
                    while (offset < count && !closed.get()) {
                        checkOpen()
                        val slot = codec.dequeueInputBuffer(10_000)
                        if (slot >= 0) {
                            val buffer = checkNotNull(codec.getInputBuffer(slot)).apply { clear() }
                            val length = minOf(count - offset, buffer.remaining()) / 4 * 4
                            if (length == 0) throw IOException("AUDIO_FAILED: encoder PCM buffer is too small")
                            buffer.put(bytes, offset, length)
                            codec.queueInputBuffer(slot, 0, length,
                                checkNotNull(origin) + (frames + offset / 4) * 1_000_000 / 48000, 0)
                            offset += length
                            if (output.estimatedAudioLed) output.submittedAudioFrames = frames + offset / 4
                        }
                        output.drain(codec, 0)
                    }
                }
                frames += count / 4
            }
        }
    }

    companion object {
        internal fun audioEncoderFormat(settings: Settings): MediaFormat =
            MediaFormat.createAudioFormat(checkNotNull(HardwareEncoderPolicy.mimeTypes[settings.audioCodec]), 48000, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, settings.audioBitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 3840)
                if (settings.audioCodec == "aac") setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                ProjectionPackets.options(this, settings.audioOptions)
            }

        internal fun videoEncoderFormat(settings: Settings, size: VideoSize): MediaFormat {
            val mime = checkNotNull(HardwareEncoderPolicy.mimeTypes[settings.videoCodec])
            return MediaFormat.createVideoFormat(mime, size.width, size.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, settings.videoBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, EncoderFrameRate.effective(settings.maxFps))
                if (settings.maxFps > 0) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, settings.maxFps.toFloat())
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                ProjectionPackets.options(this, settings.videoOptions)
            }
        }

    }

    private fun worker(name: String, role: MediaThreadRole, cleanup: () -> CaptureRetirement, action: () -> Unit) {
        val track = if (role == MediaThreadRole.VIDEO) 1 else 2
        val state = tracks[track]
        val testTrack = if (track == 1) videoStartForTests != null else audioStartForTests != null
        val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1), { action ->
            synchronized(workerGate) {
                checkOpen()
                Thread(action, name).also { workers += it }
            }
        })
        val retry = AtomicReference<Attempt?>()
        var backoff = retryMinMillis
        fun finish() {
            if (track == 2 && state.settled.get() && state.terminal.get() &&
                state.muteReleaseStarted.compareAndSet(false, true))
                releaseTerminalMute()
            state.finished.set(true)
            if (track == 2) releaseTerminalMuteAsync(state)
            state.timer.shutdownNow()
            executor.shutdown()
        }
        lateinit var task: Runnable
        task = Runnable {
            var deferred = false
            try {
                if (closed.get() || owner.retired || state.finished.get() || state.terminal.get()) return@Runnable
                if (!testTrack) MediaThreadDiagnostic.report(role)
                retry.getAndSet(null)?.let {
                    if (it.started.get()) backoff = retryMinMillis
                    waitRetry(state, backoff)
                    backoff = nextBackoff(backoff)
                }
                while (!closed.get() && !owner.retired && !state.finished.get() && !state.terminal.get()) {
                    val attempt = Attempt(this, track, state.epoch.get() + 1)
                    val claim = !testTrack || trackFailed != null || captureLeaseForTests != null
                    if (claim && !NativeCaptureSlots.claim(track, attempt)) {
                        val status = if (NativeCaptureSlots.quarantined(track)) "quarantined" else "active or retiring"
                        val error = IOException("${if (track == 2) "AUDIO_FAILED" else "CAPTURE_FAILED"}: previous native track is $status")
                        if (trackFailed == null || owner.retired) { report(error); break }
                        trackFailed.invoke(track, state.epoch.get(), error)
                        waitRetry(state, backoff)
                        backoff = nextBackoff(backoff)
                        continue
                    }
                    attempt.slot = claim
                    if (track == 2) state.settled.set(false)
                    state.epoch.incrementAndGet()
                    state.attempt.set(attempt)
                    currentAttempt.set(attempt)
                    var failure: Exception? = null
                    var released = false
                    try {
                        attempt.lease = captureLeaseForTests?.invoke(track)
                            ?: if (!testTrack) owner.acquireCaptureLease(track) else null
                        checkOpen()
                        trackStarting?.invoke(track, attempt.epoch)
                        checkOpen()
                        action()
                        if (!closed.get() && trackFailed != null)
                            throw IOException("CAPTURE_FAILED: native track ended unexpectedly")
                    } catch (error: Exception) {
                        if (error is InterruptedException) Thread.currentThread().interrupt()
                        failure = if (SessionOutcome.errorCode(error) != "INTERNAL" ||
                            error is SessionCancelledException || error is SenderProtocolException) error
                        else IOException("${if (track == 2) "AUDIO_FAILED" else "CAPTURE_FAILED"}: Android capture worker failed", error)
                        retireAttempt(attempt, failure)
                    } finally {
                        val resize = attempt.resize.getAndSet(null)
                        resize?.close()
                        attempt.sourceChecks?.close()
                        val interrupted = Thread.interrupted()
                        try {
                            if (resize?.nativeInFlight == true) {
                                if (attempt.slot) NativeCaptureSlots.quarantine(track, attempt)
                                // The same bounded native worker owns completion and subsequent
                                // detach/release. Never enter videoLock from the encoder here.
                                val completed = AtomicBoolean()
                                deferred = true
                                if (!owner.postVideo {
                                    if (completed.compareAndSet(false, true)) {
                                        var resumed = false
                                        if (cleanupAttempt(attempt, cleanup) && failure != null && trackFailed != null) {
                                            try {
                                                synchronized(workerGate) {
                                                    if (!closed.get() && !owner.retired && !state.finished.get()) {
                                                        retry.set(attempt)
                                                        // The bounded capture executor runs this only after
                                                        // the retiring task exits, even if cleanup wins the race.
                                                        executor.execute(task)
                                                        resumed = true
                                                    }
                                                }
                                            } catch (error: Exception) {
                                                if (!closed.get() && !owner.retired)
                                                    report(IOException("CAPTURE_FAILED: capture retry could not be scheduled", error))
                                            }
                                        }
                                        if (!resumed) finish()
                                    }
                                })
                                    throw IOException("Capture native cleanup could not be scheduled; resources remain quarantined")
                            } else {
                                released = cleanupAttempt(attempt, cleanup)
                            }
                        } catch (error: Exception) {
                            deferred = false
                            if (error is InterruptedException) Thread.currentThread().interrupt()
                            recordCleanupFailure(error)
                            android.util.Log.e("ScreenCopySender", "Capture track $track epoch ${attempt.epoch} cleanup failed", error)
                            if (attempt.slot) NativeCaptureSlots.quarantine(track, attempt)
                            retireAttempt(attempt, IOException("Capture cleanup remains quarantined", error))
                        } finally {
                            state.attempt.compareAndSet(attempt, null)
                            currentAttempt.remove()
                            if (interrupted) Thread.currentThread().interrupt()
                        }
                    }
                    if (!released || failure == null || closed.get() || state.terminal.get() || trackFailed == null || owner.retired) break
                    if (attempt.started.get()) backoff = retryMinMillis
                    waitRetry(state, backoff)
                    backoff = nextBackoff(backoff)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                if (!deferred) finish()
            }
        }
        synchronized(workerGate) {
            checkOpen()
            state.executor.set(executor)
            executor.execute(task)
        }
        val period = minOf(500L, maxOf(10L, minOf(nativeStartupTimeoutMillis, nativeProgressTimeoutMillis) / 4))
        if (scheduleDeadlinesForTests) {
            try {
                state.timer.scheduleWithFixedDelay({ nativeDeadline(state) }, period, period, TimeUnit.MILLISECONDS)
            } catch (error: java.util.concurrent.RejectedExecutionException) {
                if (!closed.get() && !state.finished.get()) throw error
            }
        }
    }

    private fun cleanupAttempt(attempt: Attempt, cleanup: () -> CaptureRetirement): Boolean {
        return try {
            val result = cleanupForTests?.invoke(attempt.track) ?: cleanup()
            result.failure?.let {
                recordCleanupFailure(it)
                android.util.Log.e("ScreenCopySender", "Capture track ${attempt.track} epoch ${attempt.epoch} cleanup failed", it)
            }
            if (result.safe) {
                attempt.lease?.close()
                if (attempt.slot) NativeCaptureSlots.release(attempt.track, attempt)
                if (attempt.track == 2) tracks[2].settled.set(true)
                true
            } else {
                if (attempt.slot) NativeCaptureSlots.quarantine(attempt.track, attempt)
                retireAttempt(attempt, IOException("Capture cleanup remains quarantined", result.failure))
                false
            }
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            recordCleanupFailure(error)
            android.util.Log.e("ScreenCopySender", "Capture track ${attempt.track} epoch ${attempt.epoch} cleanup failed", error)
            if (attempt.slot) NativeCaptureSlots.quarantine(attempt.track, attempt)
            retireAttempt(attempt, IOException("Capture cleanup remains quarantined", error))
            false
        }
    }

    private fun nextBackoff(value: Long) =
        if (value >= retryMaxMillis / 2) retryMaxMillis else value * 2

    private fun recordCleanupFailure(error: Exception) {
        synchronized(cleanupFailure) {
            val previous = cleanupFailure.get()
            if (previous == null) cleanupFailure.set(error) else if (previous !== error) previous.addSuppressed(error)
        }
    }

    private fun waitRetry(state: Track, delay: Long) {
        if (closed.get()) return
        val ready = try { state.timer.schedule({ state.wake.release() }, delay, TimeUnit.MILLISECONDS) }
        catch (error: java.util.concurrent.RejectedExecutionException) {
            if (closed.get()) return else throw error
        }
        try { state.wake.acquire() } finally { ready.cancel(false) }
    }

    private fun nativeDeadline(state: Track) {
        if (closed.get()) return
        val attempt = state.attempt.get() ?: return
        val limit = if (attempt.started.get()) nativeProgressTimeoutMillis else nativeStartupTimeoutMillis
        if (clockNanos() - attempt.progress.get() >= limit * 1_000_000) {
            if (!attempt.cancelled.compareAndSet(false, true)) return
            val error = IOException("TIMEOUT: native track ${attempt.track} epoch ${attempt.epoch} did not progress")
            attempt.error.set(error)
            if (attempt.slot) NativeCaptureSlots.quarantine(attempt.track, attempt)
            retireAttempt(attempt, error)
        }
    }

    internal fun checkNativeDeadlineForTests(track: Int) = nativeDeadline(tracks[track])

    private fun retireAttempt(attempt: Attempt, error: Exception) {
        attempt.cancelled.set(true)
        attempt.resize.get()?.close()
        attempt.sourceChecks?.close()
        if (!closed.get() && !tracks[attempt.track].terminal.get() && attempt.reported.compareAndSet(false, true)) {
            if (trackFailed != null && !owner.retired) trackFailed.invoke(attempt.track, attempt.epoch, error)
            else { cancel(); fail(error) }
        }
    }
    private fun isCurrent(attempt: Attempt) =
        !closed.get() && !attempt.cancelled.get() && tracks[attempt.track].attempt.get() === attempt

    private fun reportAttempt(attempt: Attempt, error: Exception) {
        if (isCurrent(attempt)) retireAttempt(attempt, error)
    }
    private fun report(error: Exception) { if (!closed.get()) fail(error) }

    override fun close() {
        cancel()
        for (track in 1..2) tracks[track].timer.shutdownNow()
        var interrupt = false
        val (threads, muteRelease) = synchronized(workerGate) {
            interrupt = closeStarted.compareAndSet(false, true)
            workers.toList() to muteReleaseWorker
        }
        if (interrupt) threads.forEach(Thread::interrupt)
        val deadline = System.nanoTime() + closeTimeoutMillis * 1_000_000
        var failure: Exception? = null
        for (thread in threads + listOfNotNull(muteRelease)) if (thread !== Thread.currentThread()) {
            try {
                val remaining = deadline - System.nanoTime()
                if (remaining > 0) thread.join(maxOf(1, remaining / 1_000_000))
                if (thread.isAlive) {
                    for (track in 1..2) tracks[track].attempt.get()?.let {
                        if (it.slot) NativeCaptureSlots.quarantine(track, it)
                    }
                    throw IOException(if (thread === muteRelease) "Audio mute restoration is still pending"
                        else "Capture worker did not stop; resources remain with its owner")
                }
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        val cleanup = cleanupFailure.get()
        if (failure != null && cleanup != null && failure !== cleanup) failure.addSuppressed(cleanup)
        (failure ?: cleanup)?.let { throw IOException("Capture cleanup failed", it) }
    }

    private fun closeVideo(): CaptureRetirement {
        currentAttempt.get()?.resize?.getAndSet(null)?.close()
        val result = CaptureRetirement()
        result.warning { displayListener?.let { context.getSystemService(DisplayManager::class.java).unregisterDisplayListener(it) } }
        displayListener = null
        if (!result.required { if (video != null || renderer != null) owner.detach() }) return result
        if (!result.required { renderer?.close(); renderer = null }) return result
        result.warning { video?.let { if (videoStarted) it.stop() } }
        if (!result.required { video?.release(); video = null; videoStarted = false }) return result
        result.required { input?.release(); input = null }
        if (result.safe) {
            videoSource = null; videoGeometry = null
        }
        return result
    }

    private fun closeAudio(): CaptureRetirement {
        val result = CaptureRetirement()
        result.warning { recorder?.let { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() } }
        result.required { recorder?.release(); recorder = null }
        result.warning { audio?.let { if (audioStarted) it.stop() } }
        result.required { audio?.release(); audio = null; audioStarted = false }
        return result
    }
}

internal class EncodedOutput(
    val track: Int, private val codec: String, private val session: Long, private val sink: ScrcpyAdapter.Sink,
    private val rotation: (Long) -> Int = { 0 },
    private val frameTrace: VideoFrameTrace? = null,
    private val active: () -> Unit = {},
    private val progress: () -> Unit = {},
    private val preserveConfiguration: Boolean = false,
    val estimatedAudioLed: Boolean = false
) {
    private var previous: ByteArray? = null
    private var videoFrameProduced = false
    private var audioFirstPacket = true
    var captureOriginUs: Long? = null
    var submittedAudioFrames = 0L
    private var pendingCodedConfig: ByteArray? = null
    private var codedTiming: EstimatedCodedTiming? = null
    private var aacPrimingFrames = 0
    var generation = 0
        private set
    fun restart() {
        if (!preserveConfiguration) previous = null
        videoFrameProduced = false
        audioFirstPacket = true
        captureOriginUs = null
        submittedAudioFrames = 0
        pendingCodedConfig = null
        codedTiming = null
        aacPrimingFrames = 0
    }
    fun drain(encoder: MediaCodec, timeout: Long) {
        val info = MediaCodec.BufferInfo()
        val index = encoder.dequeueOutputBuffer(info, timeout)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val format = encoder.outputFormat
            if (estimatedAudioLed && codec == "aac") {
                val delay = if (format.containsKey(MediaFormat.KEY_ENCODER_DELAY))
                    format.getInteger(MediaFormat.KEY_ENCODER_DELAY) else 0
                if (delay != aacPrimingFrames && codedTiming != null) previous = null
                aacPrimingFrames = delay
            }
            val keys = if (track == 1) listOf("csd-0", "csd-1") else listOf("csd-0")
            val bytes = keys.fold(byteArrayOf()) { data, key ->
                val buffer = format.getByteBuffer(key)?.duplicate()
                data + if (buffer == null) byteArrayOf() else ByteArray(buffer.remaining()).also(buffer::get)
            }
            configure(bytes)
        } else if (index >= 0) {
            try {
                if (info.size > 0) {
                    val buffer = checkNotNull(encoder.getOutputBuffer(index)).duplicate()
                    buffer.position(info.offset); buffer.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size).also(buffer::get)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        configure(bytes)
                    } else {
                        packet(bytes, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                    }
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                    throw IOException("CAPTURE_FAILED: Android encoder ended unexpectedly")
            } finally { encoder.releaseOutputBuffer(index, false) }
        }
        // Once video is initialized, a completed drain is worker progress even when the
        // source is static. A blocked dequeue or release never reaches this point.
        if (track == 1 && videoFrameProduced) { active(); progress() }
    }
    fun configure(raw: ByteArray) {
        active()
        val bytes = if (codec == "opus") ProjectionPackets.opusHead(raw) else raw
        if (previous?.contentEquals(bytes) == true) { progress(); return }
        if (estimatedAudioLed && codec != "raw") {
            pendingCodedConfig = bytes
            progress()
            return
        }
        val configuration = if (track == 1) CodecConfig.video(codec, bytes) else CodecConfig.audio(codec, bytes)
        publishConfiguration(configuration, bytes)
    }

    private fun publishConfiguration(configuration: JSONObject, bytes: ByteArray) {
        if (generation == Int.MAX_VALUE) throw IOException("CAPTURE_FAILED: source generation exhausted")
        val next = generation + 1
        sink.config(track, next, configuration)
        generation = next
        previous = bytes.copyOf()
        progress()
    }
    fun packet(bytes: ByteArray, encoderPts: Long, key: Boolean) {
        active()
        var pts = encoderPts
        val pending = pendingCodedConfig
        if (pending != null) {
            val config = CodecConfig.audio(codec, pending)
            val origin = captureOriginUs
            val priming = if (codec == "opus") Configuration.opusHead(pending, config.getInt("channels")).first
                else aacPrimingFrames
            codedTiming = if (audioFirstPacket && origin != null && priming in 0..8192)
                EstimatedCodedTiming(codec, origin, config, priming) else null
            val mappedPts = codedTiming?.packet(config, bytes, encoderPts, submittedAudioFrames)
            if (mappedPts == null) codedTiming = null else pts = mappedPts
            publishConfiguration(config, pending)
            pendingCodedConfig = null
        } else if (codedTiming != null) {
            val mappedPts = checkNotNull(codedTiming).packet(null, bytes, encoderPts, submittedAudioFrames)
            if (mappedPts == null) {
                // Retire the timed generation before sending any AU without a usable PCM mapping.
                codedTiming = null
                val config = checkNotNull(previous)
                publishConfiguration(CodecConfig.audio(codec, config), config)
            } else pts = mappedPts
        }
        if (track == 1) frameTrace?.record(VideoFrameStage.ENCODED, pts, generation)
        if (generation == 0) throw IOException("CAPTURE_FAILED: encoder output preceded initialization")
        if (pts < 0 || bytes.isEmpty() || bytes.size > if (track == 1) Wire.MAX_VIDEO else Wire.MAX_AUDIO)
            throw IOException("CAPTURE_FAILED: invalid encoded packet")
        if (track == 1 && codec == "av1") Av1Configuration.obus(bytes)
        if (track == 1 && codec != "av1" && (bytes.size < 4 || bytes[0] != 0.toByte() || bytes[1] != 0.toByte() ||
                !(bytes[2] == 1.toByte() || bytes[2] == 0.toByte() && bytes[3] == 1.toByte())))
            throw IOException("CAPTURE_FAILED: encoder did not produce Annex B access units")
        if (codec == "raw" && bytes.size % 4 != 0) throw IOException("AUDIO_FAILED: unaligned PCM packet")
        if (codec == "aac") AacConfiguration.accessUnit(bytes)
        val degrees = if (track == 1) rotation(pts) else 0
        if (degrees !in listOf(0, 90, 180, 270)) throw IOException("CAPTURE_FAILED: invalid video rotation")
        val flags = (if (track == 1 && key) 1 else 0) or (degrees / 90 shl 1)
        if (track == 1) RemoteDiagnostics.recorder.video("sender", session, generation,
            DiagnosticVideoStage.ENCODED, pts, bytes.size.toLong(), keyFrame = key)
        sink.packet(Wire.Message(if (track == 1) Wire.VIDEO_FRAME else Wire.AUDIO_PACKET,
            flags, session, track, generation, pts, bytes, encoderStart = track == 2 && audioFirstPacket))
        if (track == 2) audioFirstPacket = false
        if (track == 1) videoFrameProduced = true
        progress()
    }
}
