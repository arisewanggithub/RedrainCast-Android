package org.screencopy.receiver.media

import java.util.ArrayDeque
import java.util.Locale

data class EncodedQueueStatistics(val entries: Int, val bytes: Int, val spanUs: Long, val oldestAgeMs: Long?,
    val maximumBytes: Int, val maximumEntries: Int = 48, val maximumSpanUs: Long = 250_000,
    val peakEntries: Int = entries, val peakBytes: Int = bytes, val peakSpanUs: Long = spanUs,
    val lastPressure: QueuePressure? = null, val lastRejected: Boolean = false,
    val trackedBytes: Int = bytes, val peakTrackedBytes: Int = maxOf(peakBytes, trackedBytes))

data class VideoStatistics(val decoded: Long, val scheduled: Long, val skipped: Long,
    val rendered: Long?, val renderedPtsUs: Long?, val renderedAtNs: Long? = null)

data class AudioStatistics(val bufferedMs: Double, val targetMs: Double, val paddingMs: Double,
    val silenceMs: Double, val discardedMs: Double, val playedSourcePtsUs: Long?, val devicePlayedMs: Double,
    val playedSourceObservedAtNs: Long? = null, val jitterBufferLimitMs: Double? = null,
    val arrivalJitterMs: Double? = null, val adaptiveJitterEnabled: Boolean = false,
    val bufferedPeakMs: Double = bufferedMs, val requestedQ5ExtraBasisPoints: Int = 0)

data class AudioRecoveryStatistics(val origin: String, val cause: String)

data class SourceTimestampObservation(val ptsUs: Long, val observedAtNs: Long)

enum class VideoClockStatus(val label: String) {
    FOLLOWING_AUDIO("Following audio"), WAITING_FOR_AUDIO("Waiting for audio"),
    AUDIO_TIMING_UNAVAILABLE("Audio timing unavailable — video paused"),
    AUDIO_LOST("Audio lost — video paused"), FALLBACK("Independent (fallback)"), INDEPENDENT("Independent")
}

data class PlaybackStatisticsInput(
    val session: Long, val generation: Long, val audioEpoch: Long, val state: String,
    val videoCodec: String, val audioCodec: String?, val encodedWidth: Int?, val encodedHeight: Int?,
    val requestedFps: Int, val configuredVideoBps: Int, val configuredAudioBps: Int?,
    val rotation: Int?, val orientation: String, val receivedVideo: Long, val receivedAudio: Long,
    val videoBytes: Long, val audioBytes: Long, val video: VideoStatistics?, val audio: AudioStatistics?,
    val videoQueue: EncodedQueueStatistics?, val audioQueue: EncodedQueueStatistics?,
    val rttMs: Long?, val controlAgeMs: Long,
    val videoLastPacketAgeMs: Long? = null, val audioLastPacketAgeMs: Long? = null,
    val playbackEpoch: Long? = null, val occluded: Boolean? = null,
    val decodedVideo: DecodedVideoStatistics? = null,
    val presentation: VideoPresentationStatistics? = null,
    val videoEnabled: Boolean = true,
    val audioRecovery: AudioRecoveryStatistics? = null,
    val videoClock: VideoClockStatus? = null
)

data class PlaybackStatisticsSnapshot(val input: PlaybackStatisticsInput, val rxFps: Double?,
    val decodedFps: Double?, val presentedFps: Double?, val videoMbps: Double?, val audioMbps: Double?,
    val recentSkippedPercent: Double?, val recentSilenceMs: Double?, val recentDiscardedMs: Double?,
    val sampledAtMs: Long? = null, val arrivalJitterMaxMs: Double? = null,
    val submittedFps: Double? = null, val recentRendererDiscardPercent: Double? = null) {
    fun forDisplay(nowMs: Long): PlaybackStatisticsSnapshot {
        val sampled = sampledAtMs ?: return this
        val age = (nowMs - sampled).coerceAtLeast(0)
        if (age <= 2500) return this
        return copy(input = input.copy(state = "Statistics stale (${age} ms)",
            audio = null, videoQueue = null, audioQueue = null, rttMs = null, videoClock = null,
            controlAgeMs = input.controlAgeMs + age,
            videoLastPacketAgeMs = input.videoLastPacketAgeMs?.plus(age),
            audioLastPacketAgeMs = input.audioLastPacketAgeMs?.plus(age)),
            rxFps = null, decodedFps = null, presentedFps = null, videoMbps = null, audioMbps = null,
            recentSkippedPercent = null, recentSilenceMs = null, recentDiscardedMs = null,
            sampledAtMs = sampled, submittedFps = null, recentRendererDiscardPercent = null)
    }
}

/** One consumer samples typed counters at 1 Hz; native output is never queried by the UI. */
class PlaybackStatisticsSampler {
    private data class Baseline(val atMs: Long, val input: PlaybackStatisticsInput, val owner: Any? = null)
    private var session: Long? = null
    private var videoTransport: Baseline? = null
    private var videoOutput: Baseline? = null
    private var audioTransport: Baseline? = null
    private var audioOutput: Baseline? = null
    // The increase history can survive an absent observation, but never a new owner or counter lifetime.
    private data class AudioIncreases(val epoch: Long, val codec: String?, val owner: Any?,
        val silence: Double? = null, val discarded: Double? = null)
    private var audioIncreases: AudioIncreases? = null
    private data class JitterSample(val atMs: Long, val value: Double)
    private data class JitterOwner(val epoch: Long, val codec: String?, val owner: Any?)
    // Keep only candidates that can still become the maximum as older samples expire.
    private val jitterMaxima = ArrayDeque<JitterSample>()
    private var jitterOwner: JitterOwner? = null
    private var jitterSampledAtMs: Long? = null
    @Synchronized fun reset() {
        session = null
        videoTransport = null
        videoOutput = null
        audioTransport = null
        audioOutput = null
        audioIncreases = null
        jitterMaxima.clear()
        jitterOwner = null
        jitterSampledAtMs = null
    }

    @Synchronized fun sample(nowMs: Long, input: PlaybackStatisticsInput,
        videoOwner: Any? = null, audioOwner: Any? = null): PlaybackStatisticsSnapshot {
        if (session != input.session) reset()
        session = input.session
        val previousJitterOwner = jitterOwner
        if (previousJitterOwner == null || previousJitterOwner.epoch != input.audioEpoch ||
            previousJitterOwner.codec != input.audioCodec || previousJitterOwner.owner !== audioOwner ||
            jitterSampledAtMs?.let { nowMs < it } == true) {
            jitterMaxima.clear()
        }
        jitterOwner = JitterOwner(input.audioEpoch, input.audioCodec, audioOwner)
        jitterSampledAtMs = nowMs
        while (jitterMaxima.isNotEmpty() && nowMs - jitterMaxima.first.atMs >= 30_000)
            jitterMaxima.removeFirst()
        input.audio?.arrivalJitterMs?.takeIf { it.isFinite() && it >= 0 }?.let { jitter ->
            while (jitterMaxima.isNotEmpty() && jitterMaxima.last.value <= jitter) jitterMaxima.removeLast()
            jitterMaxima.addLast(JitterSample(nowMs, jitter))
        }
        fun videoTransportValid(old: PlaybackStatisticsInput): Boolean =
            old.generation == input.generation && old.videoEnabled == input.videoEnabled &&
                input.receivedVideo >= old.receivedVideo && input.videoBytes >= old.videoBytes
        fun videoOutputValid(old: PlaybackStatisticsInput): Boolean {
            val current = input.video ?: return false
            val previous = old.video ?: return false
            return old.generation == input.generation && old.videoEnabled == input.videoEnabled &&
                current.decoded >= previous.decoded &&
                current.scheduled >= previous.scheduled && current.skipped >= previous.skipped
        }
        fun audioTransportValid(old: PlaybackStatisticsInput): Boolean =
            old.audioEpoch == input.audioEpoch && old.audioCodec == input.audioCodec &&
                input.receivedAudio >= old.receivedAudio && input.audioBytes >= old.audioBytes
        fun audioOutputValid(old: PlaybackStatisticsInput): Boolean {
            val current = input.audio ?: return false
            val previous = old.audio ?: return false
            return old.audioEpoch == input.audioEpoch && old.audioCodec == input.audioCodec &&
                current.silenceMs >= previous.silenceMs && current.discardedMs >= previous.discardedMs &&
                current.devicePlayedMs >= previous.devicePlayedMs
        }
        fun seconds(old: Baseline?) = old?.takeIf { nowMs > it.atMs }?.let { (nowMs - it.atMs) / 1000.0 }
        fun rate(value: Long, before: Long?, elapsed: Double?): Double? =
            if (elapsed != null && before != null && value >= before) (value - before) / elapsed else null

        val priorVideoTransport = videoTransport?.takeIf { videoTransportValid(it.input) }
        val priorVideoOutput = videoOutput?.takeIf { it.owner === videoOwner && videoOutputValid(it.input) }
        val priorAudioTransport = audioTransport?.takeIf { audioTransportValid(it.input) }
        val priorAudioOutput = audioOutput?.takeIf { it.owner === audioOwner && audioOutputValid(it.input) }
        val priorAudioIncreases = audioIncreases?.takeIf {
            it.epoch == input.audioEpoch && it.codec == input.audioCodec && it.owner === audioOwner &&
                (audioOutput == null || priorAudioOutput != null || input.audio == null)
        }
        fun increase(current: Double?, previous: Double?, last: Double?): Double? =
            if (current == null || previous == null) last else (current - previous).takeIf { it > 0 } ?: last
        val silenceIncrease = increase(input.audio?.silenceMs, priorAudioOutput?.input?.audio?.silenceMs,
            priorAudioIncreases?.silence)
        val discardIncrease = increase(input.audio?.discardedMs, priorAudioOutput?.input?.audio?.discardedMs,
            priorAudioIncreases?.discarded)
        if (input.audio != null) {
            audioIncreases = AudioIncreases(input.audioEpoch, input.audioCodec, audioOwner,
                silenceIncrease, discardIncrease)
        } else if (priorAudioIncreases == null) {
            audioIncreases = AudioIncreases(input.audioEpoch, input.audioCodec, audioOwner)
        }
        val videoTransportSeconds = seconds(priorVideoTransport)
        val videoOutputSeconds = seconds(priorVideoOutput)
        val priorVideo = priorVideoOutput?.input?.video
        val audioTransportSeconds = seconds(priorAudioTransport)
        videoTransport = input.takeIf { it.videoEnabled }?.let { Baseline(nowMs, it) }
        if (input.video != null) videoOutput = Baseline(nowMs, input, videoOwner)
        else if (videoOutput?.input?.generation != input.generation ||
            videoOutput?.input?.videoEnabled != input.videoEnabled) videoOutput = null
        audioTransport = input.takeIf { it.audioCodec != null }?.let { Baseline(nowMs, it) }
        if (input.audio != null) audioOutput = Baseline(nowMs, input, audioOwner)
        else if (audioOutput?.input?.audioEpoch != input.audioEpoch ||
            audioOutput?.input?.audioCodec != input.audioCodec || audioOutput?.owner !== audioOwner) audioOutput = null
        return PlaybackStatisticsSnapshot(input,
            if (input.videoEnabled) rate(input.receivedVideo, priorVideoTransport?.input?.receivedVideo,
                videoTransportSeconds) else null,
            if (input.videoEnabled) input.video?.let {
                rate(it.decoded, priorVideoOutput?.input?.video?.decoded, videoOutputSeconds)
            } else null,
            if (input.videoEnabled) input.video?.rendered?.let {
                rate(it, priorVideoOutput?.input?.video?.rendered, videoOutputSeconds)
            } else null,
            if (input.videoEnabled) rate(input.videoBytes, priorVideoTransport?.input?.videoBytes, videoTransportSeconds)
                ?.times(8.0 / 1_000_000) else null,
            if (input.audioCodec == null) null else rate(input.audioBytes,
                priorAudioTransport?.input?.audioBytes, audioTransportSeconds)?.times(8.0 / 1_000_000),
            input.video?.let { current -> priorVideoOutput?.input?.video?.let { before ->
                val rendered = current.rendered
                val previousRendered = before.rendered
                val discarded = current.skipped - before.skipped
                val total = if (rendered != null && previousRendered != null && rendered >= previousRendered)
                    rendered - previousRendered + discarded else 0
                if (total > 0) discarded * 100.0 / total else null
            } },
            input.audio?.let { silenceIncrease }, input.audio?.let { discardIncrease }, nowMs,
            jitterMaxima.peekFirst()?.value,
            submittedFps = input.video?.takeIf { input.videoEnabled }?.let {
                rate(it.scheduled, priorVideo?.scheduled, videoOutputSeconds)
            },
            recentRendererDiscardPercent = input.video?.takeIf { input.videoEnabled && videoOutputSeconds != null }
                ?.let { current -> priorVideo?.let { before ->
                    val discarded = current.skipped - before.skipped
                    val resolved = (current.scheduled - before.scheduled).toDouble() + discarded
                    if (resolved > 0) discarded * 100.0 / resolved else null
                } })
    }
}

data class StatisticsField(val id: String, val label: String, val value: String, val tooltip: String? = null)
data class StatisticsConnection(val id: String, val channel: String, val queued: String,
    val span: String, val limits: String, val lastActivity: String, val rtt: String, val pressure: String = "—") {
    fun columns(rttVisible: Boolean): List<String> =
        listOf(channel, queued, span, limits, lastActivity) + if (rttVisible) listOf(rtt) else emptyList()
}
data class PixelDimensions(val width: Int, val height: Int) {
    init { require(width > 0 && height > 0) }
    fun format() = "$width × $height px"
}
data class PlaybackDisplayMeasurements(
    val renderTarget: PixelDimensions? = null,
    val displayOutput: PixelDimensions? = null,
    val displayRefreshHz: Float? = null
)
data class PlaybackStatisticsDisplay(
    val header: String, val kpis: List<StatisticsField>, val totals: List<StatisticsField>,
    val video: List<StatisticsField>, val audio: List<StatisticsField>,
    val connections: List<StatisticsConnection>, val footer: List<StatisticsField>,
    val diagnostics: List<StatisticsField> = emptyList(), val rttVisible: Boolean = true
) {
    val connectionTitle = "CONNECTIONS & QUEUES — current (peak) / ceiling"
    val connectionHeaders = listOf("Channel", "Packets", "Span", "Size", "Last activity") +
        if (rttVisible) listOf("RTT") else emptyList()
    val notes = listOf("Silence/discard: total (last positive increase)", "Queue span is packet-start PTS range")
    val queueCaption = "Packets/Span: waiting encoded packets · Size: queued + retained input"
    val totalsCaption = "Current generation totals · renderer skips, not network loss"
}

object PlaybackStatisticsText {
    fun streamRange(video: DecodedVideoStatistics?): String {
        val range = when (video?.streamFormat) {
            VideoStreamFormat.Hdr10 -> "HDR10"
            VideoStreamFormat.Sdr -> "SDR"
            null -> return "N/A"
        }
        val transfer = when (video.transfer) {
            VideoTransfer.Pq -> "PQ"
            VideoTransfer.Bt709 -> "BT.709"
            null -> return range
        }
        return "$range · $transfer"
    }

    fun decodeFormat(video: DecodedVideoStatistics?, bitText: (Int) -> String = { "$it-bit" }): String =
        if (video?.codecProfile == null && video?.bitDepth == null) "N/A"
        else "${video?.codecProfile ?: "N/A"} · ${video?.bitDepth?.let(bitText) ?: "N/A"}"

    fun presentationOutput(presentation: VideoPresentationStatistics?): String = when (presentation?.output) {
        VideoPresentationOutput.Hdr -> "HDR output"
        VideoPresentationOutput.Sdr -> "SDR output"
        VideoPresentationOutput.SdrToneMapped -> "SDR (tone-mapped)"
        null -> "N/A"
    }

    internal fun requestedQ5Speed(extraBasisPoints: Int, locale: Locale = Locale.ROOT,
        catchingUp: (String) -> String): String {
        val format = if (extraBasisPoints in 1..49) "%.4f×" else "%.2f×"
        val speed = String.format(locale, format, 1.0 + extraBasisPoints / 10_000.0)
        return if (extraBasisPoints > 0) catchingUp(speed) else speed
    }

    private fun number(value: Double?, suffix: String = "") =
        value?.let { String.format(Locale.ROOT, "%.1f%s", it, suffix) } ?: "N/A"
    private fun age(value: Long?) = value?.let { "$it ms" } ?: "N/A"
    private fun codec(value: String?) = when (value) {
        "h264" -> "H.264"
        "h265" -> "H.265 (HEVC)"
        "av1" -> "AV1"
        "raw", "pcm" -> "PCM"
        "opus" -> "Opus"
        null -> "Off"
        else -> value
    }

    fun display(snapshot: PlaybackStatisticsSnapshot, canvasWidth: Int, canvasHeight: Int,
        measurements: PlaybackDisplayMeasurements = PlaybackDisplayMeasurements()): PlaybackStatisticsDisplay {
        val s = snapshot.input
        val video = s.video
        val audio = s.audio
        fun field(id: String, label: String, value: String, tooltip: String? = null) =
            StatisticsField(id, label, value, tooltip)
        fun total(value: Long?) = value?.toString() ?: "N/A"
        fun change(value: Double?, recent: Double?): String {
            if (value == null) return "N/A"
            val increase = if (recent == null || recent <= 0) "N/A" else if (recent < 0.05) "+<0.1" else "+${number(recent)}"
            return "${number(value)} (last $increase) ms"
        }
        fun byteNumber(value: Int): String =
            if (value > 0 && value < 102.4) "<0.1" else number(value / 1024.0)
        fun peak(current: Int, peak: Int) = "$current ($peak)"
        fun peakBytes(current: Int, peak: Int) = "${byteNumber(current)} (${byteNumber(peak)})"
        fun peakSpan(current: Long, peak: Long) = "${number(current / 1000.0)} (${number(peak / 1000.0)})"
        fun connection(id: String, label: String, queue: EncodedQueueStatistics?, activity: Long?) =
            StatisticsConnection(id, label,
                queue?.let { "${peak(it.entries, it.peakEntries)} / ${it.maximumEntries}" } ?: "N/A",
                queue?.let { "${peakSpan(it.spanUs, it.peakSpanUs)} / ${number(it.maximumSpanUs / 1000.0)} ms" } ?: "N/A",
                queue?.let { "${peakBytes(it.trackedBytes, it.peakTrackedBytes)} / ${byteNumber(it.maximumBytes)} KiB" } ?: "N/A",
                age(activity), "—", queue?.lastPressure?.let {
                    "${if (queue.lastRejected) "Rejected" else "Pressure"}: ${it.limit} · queued ${it.queuedPackets} · incoming ${it.incomingPtsUs} us"
                } ?: "—")
        val orientation = s.orientation.replaceFirstChar { it.uppercase() }
        fun videoValue(value: String) = if (s.videoEnabled) value else "N/A"
        return PlaybackStatisticsDisplay("Playback statistics",
            listOf(
                field("receivedFps", "Received FPS", videoValue(number(snapshot.rxFps))),
                field("decodedFps", "Decoded FPS", videoValue(number(snapshot.decodedFps)),
                    "Decoded pictures per second."),
                field("submittedFps", "Submitted FPS", videoValue(number(snapshot.submittedFps)),
                    "Pictures submitted to MediaCodec for rendering per second."),
                field("presentedFps", "Render callback FPS", videoValue(number(snapshot.presentedFps)),
                    "MediaCodec frame-rendered callbacks per second; not a measurement of display refresh or drops."),
                field("recentRendererDiscardPercent", "Renderer discard %", videoValue(number(snapshot.recentRendererDiscardPercent, "%")),
                    "Recent explicit renderer discards divided by submissions plus explicit discards. Excludes network loss.")),
            listOf(field("decoded", "Decoded", videoValue(total(video?.decoded))),
                field("presented", "Render callbacks", videoValue(total(video?.rendered))),
                field("skipped", "Renderer discards", videoValue(total(video?.skipped)))),
            listOfNotNull(
                field("videoCodec", "Codec", if (s.videoEnabled) codec(s.videoCodec) else "N/A"),
                s.videoClock?.let { field("videoClock", "Video clock", it.label) },
                field("videoDynamicRange", "Stream range", if (s.videoEnabled) streamRange(s.decodedVideo) else "N/A"),
                field("videoDecodeFormat", "Profile / depth", if (s.videoEnabled) decodeFormat(s.decodedVideo) else "N/A"),
                field("presentationOutput", "Output", if (s.videoEnabled) presentationOutput(s.presentation) else "N/A"),
                field("encodedSize", "Encoded size", if (!s.videoEnabled) "N/A" else if (s.encodedWidth != null && s.encodedHeight != null)
                    "${s.encodedWidth} × ${s.encodedHeight}" else "N/A"),
                field("captureLimit", "Capture limit", if (!s.videoEnabled) "N/A" else if (s.requestedFps == 0) "Uncapped" else "${s.requestedFps} FPS"),
                field("displayOutput", "Display mode", measurements.displayOutput?.format() ?: "N/A"),
                field("displayRefreshHz", "Display refresh", measurements.displayRefreshHz
                    ?.takeIf { it.isFinite() && it > 0f }
                    ?.let { String.format(Locale.ROOT, "%.2f Hz", it) } ?: "N/A"),
                field("rotation", "Rotation", if (s.videoEnabled)
                    s.rotation?.let { "$it° · $orientation" } ?: "N/A" else "N/A"),
                field("videoBitrate", "Video bitrate", videoValue(number(snapshot.videoMbps, " Mbps"))),
                field("configuredBitrate", "Configured bitrate",
                    videoValue(number(s.configuredVideoBps.takeIf { it > 0 }?.div(1_000_000.0), " Mbps"))),
                field("generation", "Video generation", s.generation.toString()),
                field("scheduledFrames", "Scheduled frames", total(video?.scheduled))),
            listOf(
                field("audioFormat", "Audio format", codec(s.audioCodec)),
                field("audioBitrate", "Audio bitrate", number(snapshot.audioMbps?.times(1000), " kbps")))
                + listOfNotNull(s.audioRecovery?.let { recovery ->
                    field("audioRecovery", "Last recovery",
                        "${recovery.origin.replaceFirstChar { char -> char.uppercase() }} · " +
                            recovery.cause.replace('_', ' '))
                })
                + listOf(
                field("pcmBufferTarget", "PCM buffer / target", if (audio == null) "N/A"
                    else "${number(audio.bufferedMs)} (${number(audio.bufferedPeakMs)}) / ${number(audio.targetMs)} ms"),
                field("devicePadding", "Device padding", number(audio?.paddingMs, " ms")),
                field("arrivalJitterMs", "Arrival jitter",
                    audio?.arrivalJitterMs?.takeIf { it.isFinite() && it >= 0 }?.let {
                        "${number(it)} (${number(snapshot.arrivalJitterMaxMs)}) ms"
                    } ?: "N/A"),
                field("insertedSilence", "Inserted silence", change(audio?.silenceMs, snapshot.recentSilenceMs)),
                field("discardedPcm", "Discarded PCM", change(audio?.discardedMs, snapshot.recentDiscardedMs)),
                field("requestedQ5Speed", "Requested Q5 speed", audio?.let {
                    requestedQ5Speed(it.requestedQ5ExtraBasisPoints) { speed -> "$speed · Catching up" }
                } ?: "N/A"),
                field("audioEpoch", "Audio instance", s.audioEpoch.takeIf { it > 0 }?.toString() ?: "N/A"),
                field("devicePlayed", "Device played", number(audio?.devicePlayedMs?.div(1000.0), " s"))),
            listOf(connection("video", "Video", s.videoQueue, s.videoLastPacketAgeMs),
                connection("audio", "Audio", s.audioQueue, s.audioLastPacketAgeMs),
                StatisticsConnection("control", "Control", "—", "—", "—", age(s.controlAgeMs), age(s.rttMs))),
            listOf(field("state", "State", s.state)),
            listOf(
                field("receiverCanvas", "App view size", if (canvasWidth > 0 && canvasHeight > 0)
                    "$canvasWidth × $canvasHeight px" else "N/A"),
                field("renderTarget", "Render target", measurements.renderTarget?.format() ?: "N/A"),
                field("renderTargetMeasurement", "Render target measurement",
                    if (measurements.renderTarget == null) "Unavailable; view size is not a buffer measurement" else "Measured compositor target"),
                field("displayOutputMeasurement", "Display mode source",
                    if (measurements.displayOutput == null) "Unavailable" else "Android active display mode; not scanout proof")),
            rttVisible = s.rttMs != null)
    }

    fun format(snapshot: PlaybackStatisticsSnapshot, canvasWidth: Int, canvasHeight: Int,
        measurements: PlaybackDisplayMeasurements = PlaybackDisplayMeasurements()): String {
        val model = display(snapshot, canvasWidth, canvasHeight, measurements)
        fun fields(values: List<StatisticsField>) = values.joinToString("\n") { "${it.label}: ${it.value}" }
        return listOf(model.header, fields(model.kpis), model.totalsCaption, fields(model.totals),
            "VIDEO STREAM", fields(model.video), "AUDIO", fields(model.audio),
            model.notes.joinToString("\n"), model.connectionTitle,
            model.connectionHeaders.joinToString(" | "), model.connections.joinToString("\n") {
                it.columns(model.rttVisible).joinToString(" | ")
            } + model.connections.filter { it.pressure != "—" }.joinToString("") {
                "\n${it.channel}: ${it.pressure}"
            }, model.queueCaption, fields(model.footer),
            "Display diagnostics", fields(model.diagnostics)).joinToString("\n")
    }
}
