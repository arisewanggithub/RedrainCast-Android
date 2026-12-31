package org.screencopy.receiver.protocol

import org.json.JSONObject
import org.screencopy.receiver.media.AudioFormat
import org.screencopy.receiver.media.VideoFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

data class Request(val videoCodec: String, val audioCodec: String?, val fps: Int, val summary: String,
    val receiverOrientation: ReceiverOrientation = ReceiverOrientation.AUTO,
    val receiverOptions: ReceiverOptions = ReceiverOptions(),
    val videoBitrate: Int = 0, val audioBitrate: Int? = null,
    val videoColor: HdrVideoColor? = null, val diagnosticRequested: Boolean = false,
    val videoEnabled: Boolean = true, val audioLedPresentation: Boolean = false,
    val estimatedAudioLed: Boolean = false, val windowsEstimatedAudioLed: Boolean = false) {
    val tracks: List<Int> get() = listOfNotNull(1.takeIf { videoEnabled }, 2.takeIf { audioCodec != null })

    companion object {
        fun parse(json: JSONObject, negotiated: ReceiverOptionCapabilities = ReceiverOptionCapabilities(),
            hdrNegotiated: Boolean = false, receiveCapabilities: ReceiveCapabilities = ReceiveCapabilities(),
            audioOnlyNegotiated: Boolean = false, videoClockNegotiated: Boolean = false,
            audioLedNegotiated: Boolean = false, compressedAudioLedNegotiated: Boolean = false,
            estimatedAudioLedNegotiated: Boolean = false, windowsEstimatedAudioLedNegotiated: Boolean = false,
            windowsVideoCombinations: Set<String> = emptySet()): Request {
            val diagnosticRequested = DiagnosticDelegation.requested(json)
            protocolRequire(!json.has("mediaTransport"),
                "Only custom TCP media is supported; omit mediaTransport", "UNSUPPORTED_CONFIG")
            val receiverOrientation = if (json.has("receiverOrientation")) ReceiverOrientation.parse(json.opt("receiverOrientation"))
                else ReceiverOrientation.AUTO
            val video = json.obj("video")
            val videoEnabled = if (video.has("enabled")) video.boolean("enabled") else true
            protocolRequire(videoEnabled || audioOnlyNegotiated,
                "This receiver does not support audio-only casting. Update the receiver or enable video.", "UNSUPPORTED_CONFIG")
            val codec = video.string("codec")
            protocolRequire(codec in listOf("h264", "h265", "av1"), "Unsupported video codec", "UNSUPPORTED_CONFIG")
            val color = if (json.has("videoColor")) HdrVideoColor.parse(json.obj("videoColor")) else null
            protocolRequire(color == null || hdrNegotiated && receiveCapabilities.acceptsHdr && codec == "h265",
                "HDR video was not negotiated or the output is unavailable", "UNSUPPORTED_CONFIG")
            color?.staticMetadata?.descriptor()
            video.string("encoder", 256)
            protocolRequire(video.integer("bitrate") > 0, "Invalid video bitrate")
            protocolRequire(video.integer("maxSize") in 0..16384, "Invalid maxSize")
            val fps = video.integer("maxFps")
            protocolRequire(fps in 0..240, "Invalid maxFps")
            protocolRequire(video.integer("displayId") >= 0, "Invalid displayId")
            protocolRequire(video.string("orientation") in listOf("0", "90", "180", "270", "@0", "@90", "@180", "@270"), "Invalid orientation")
            val videoOptions = video.string("codecOptions", 8192)
            protocolRequire(video.has("crop"), "Missing crop")
            if (!video.isNull("crop")) {
                val crop = video.obj("crop")
                protocolRequire(crop.integer("width") > 0 && crop.integer("height") > 0 &&
                    crop.integer("x") >= 0 && crop.integer("y") >= 0, "Invalid crop")
            }
            val audio = json.obj("audio")
            val enabled = audio.boolean("enabled")
            protocolRequire(videoEnabled || enabled, "Enable audio or video; a cast cannot send no tracks")
            val options = ReceiverOptionProtocol.selection(json, negotiated, videoEnabled, enabled)
            val audioCodec = audio.string("codec")
            protocolRequire(audioCodec in listOf("opus", "aac", "raw"), "Unsupported audio codec", "UNSUPPORTED_CONFIG")
            val audioEncoder = audio.string("encoder", 256)
            protocolRequire(audio.integer("bitrate") > 0, "Invalid audio bitrate")
            val audioSource = audio.string("source", 80)
            val audioOptions = audio.string("codecOptions", 8192)
            val audioLed = VideoClockProtocol.selection(json, videoClockNegotiated, videoEnabled, enabled,
                audioLedNegotiated, audioCodec, audioSource, compressedAudioLedNegotiated, audioEncoder, audioOptions,
                estimatedAudioLedNegotiated, windowsEstimatedAudioLedNegotiated)
            val windowsEstimated = audioLed && VideoClockProtocol.windowsEstimatedAudioLedSelected(json)
            protocolRequire(!windowsEstimated || videoOptions.isEmpty(),
                "Windows estimated audio-led presentation v1 requires empty video codecOptions", "UNSUPPORTED_CONFIG")
            if (windowsEstimated) VideoClockProtocol.windowsCombination(codec, color)?.let {
                protocolRequire(it in windowsVideoCombinations,
                    "Windows codec/color combination was not negotiated or is unavailable: $it", "UNSUPPORTED_CONFIG")
                protocolRequire(it != VideoClockProtocol.WINDOWS_HEVC_HDR10 ||
                    receiveCapabilities.hdr10 && receiveCapabilities.nativeHdrAvailable == true,
                    "Windows HDR10 requires native HDR output; no SDR fallback is permitted", "UNSUPPORTED_CONFIG")
            }
            protocolRequire(!audio.has("audioOrigin"), "Retired audio origin profile", "UNSUPPORTED_CONFIG")
            return Request(codec, if (enabled) audioCodec else null, fps,
                (if (videoEnabled) "Requested $codec ${video.integer("bitrate")} bps, max ${video.integer("maxSize")} px, " +
                    (if (fps == 0) "uncapped capture FPS; " else "$fps fps max; ") else "Video disabled; ") +
                    (if (enabled) "audio $audioCodec ${audio.integer("bitrate")} bps" else "audio disabled"),
                receiverOrientation, options, video.integer("bitrate"),
                if (enabled && audioCodec != "raw") audio.integer("bitrate") else null, color, diagnosticRequested,
                videoEnabled, audioLed,
                windowsEstimated || audioLed && VideoClockProtocol.estimatedAudioLedSelected(json), windowsEstimated)
        }
    }
}

object Configuration {
    fun video(json: JSONObject, requested: Request): VideoFormat {
        protocolRequire(requested.videoEnabled, "Video configuration was sent for a disabled track")
        val codec = json.string("codec")
        protocolRequire(codec == requested.videoCodec, "Actual video codec differs from accepted settings", "UNSUPPORTED_CONFIG")
        val color = if (json.has("videoColor")) HdrVideoColor.parse(json.obj("videoColor")) else null
        protocolRequire(color == requested.videoColor, "Actual videoColor differs from accepted settings", "UNSUPPORTED_CONFIG")
        val width = json.integer("width")
        val height = json.integer("height")
        protocolRequire(width in 1..16384 && height in 1..16384, "Invalid actual video dimensions")
        val csd = csd(json)
        protocolRequire(csd.isNotEmpty() && csd.all { it.isNotEmpty() }, "Missing video codec configuration")
        if (codec != "av1") protocolRequire(csd.all { annexB(it) }, "Video codec configuration must be Annex B")
        val format = VideoFormat(mime(codec), width, height, csd, requested.fps, videoColor = color,
            windowsAv1Sdr = requested.windowsEstimatedAudioLed && codec == "av1")
        if (color != null) org.screencopy.receiver.media.HdrBitstream.validateConfiguration(format)
        if (format.windowsAv1Sdr) org.screencopy.receiver.media.WindowsAv1Video.validateConfiguration(format)
        return format
    }

    fun audio(json: JSONObject, requested: Request): AudioFormat {
        protocolRequire(requested.audioCodec != null, "Audio configuration was sent for a disabled track")
        val codec = json.string("codec")
        protocolRequire(codec == requested.audioCodec, "Actual audio codec differs from accepted settings", "UNSUPPORTED_CONFIG")
        protocolRequire(!json.has("audioOrigin") && !json.has("audioOriginEpoch"),
            "Retired audio origin profile", "UNSUPPORTED_CONFIG")
        val windows = requested.windowsEstimatedAudioLed
        val sourceClockQualified = json.has("sourceClockQualified")
        protocolRequire(!sourceClockQualified || requested.audioLedPresentation && !requested.estimatedAudioLed && !windows &&
            json.opt("sourceClockQualified") == true, "Unsupported audio source clock", "UNSUPPORTED_CONFIG")
        val estimated = windows || if (codec == "raw") requested.estimatedAudioLed else json.has("estimatedSourcePcmOriginUs")
        protocolRequire(!json.has("estimatedSourcePcmOriginUs") || (requested.estimatedAudioLed || windows) && codec != "raw",
            "Unexpected estimated PCM origin", "UNSUPPORTED_CONFIG")
        val originField = if (estimated && codec != "raw") "estimatedSourcePcmOriginUs" else "sourcePcmOriginUs"
        protocolRequire(!json.has("sourcePcmOriginUs") || sourceClockQualified && codec in setOf("aac", "opus"),
            "Unexpected coded PCM origin", "UNSUPPORTED_CONFIG")
        val sourcePcmOriginUs = if (json.has(originField)) {
            StreamRecoveryProtocol.timestamp(json, originField).also {
                protocolRequire(it in 1..Long.MAX_VALUE / 48000, "Invalid coded PCM origin")
            }
        } else null
        if (windows && codec != "raw") {
            protocolRequire(sourcePcmOriginUs != null, "Windows coded timing requires an estimated PCM origin",
                "UNSUPPORTED_CONFIG")
            protocolRequire(AudioRecoveryCommit.deferred(json), "Windows coded timing requires deferred-v1",
                "UNSUPPORTED_CONFIG")
        }
        protocolRequire(!sourceClockQualified || codec == "raw" || sourcePcmOriginUs != null,
            "Missing coded PCM origin", "UNSUPPORTED_CONFIG")
        val aacPriming = if (json.has("sourcePrimingFrames")) {
            protocolRequire(codec == "aac" && sourcePcmOriginUs != null, "Unexpected coded PCM priming")
            json.integer("sourcePrimingFrames").also {
                protocolRequire(it in 1..8192, "Unsupported AAC priming", "UNSUPPORTED_CONFIG")
            }
        } else null
        protocolRequire(codec != "aac" || !(sourceClockQualified || windows) || aacPriming != null,
            "AAC source clock requires explicit priming", "UNSUPPORTED_CONFIG")
        val rate = json.integer("sampleRate")
        val channels = json.integer("channels")
        protocolRequire(rate == 48000 && channels in 1..2 && (!windows || channels == 2),
            "Unsupported audio rate or channels", "UNSUPPORTED_CONFIG")
        val csd = csd(json)
        return when (codec) {
            "opus" -> {
                protocolRequire(csd.size == 1, "Opus requires exactly one OpusHead")
                val header = opusHead(csd[0], channels)
                protocolRequire(!windows || header.first in 0..9600, "Unsupported Windows Opus pre-skip",
                    "UNSUPPORTED_CONFIG")
                protocolRequire(json.integer("codecDelayNs").toLong() == header.first * 1_000_000_000L / 48000, "Opus delay does not match pre-skip")
                protocolRequire(json.integer("seekPrerollNs") == 80_000_000, "Invalid Opus seek preroll")
                AudioFormat(codec, rate, channels, csd[0], header.first, header.second,
                    sourceClockQualified, sourcePcmOriginUs, estimated, windows)
            }
            "aac" -> {
                protocolRequire(channels == 2 && csd.size == 1 && csd[0].isNotEmpty(), "AAC requires stereo and AudioSpecificConfig", "UNSUPPORTED_CONFIG")
                val actual = AacSpecificConfig.parse(csd[0])
                protocolRequire(actual.sampleRate == rate && actual.channels == channels, "AAC ASC differs from actual metadata", "UNSUPPORTED_CONFIG")
                protocolRequire(!windows || actual.samplesPerFrame == WindowsCodedAudioTiming.AAC_FRAMES,
                    "Windows AAC requires 1024-frame access units", "UNSUPPORTED_CONFIG")
                AudioFormat(codec, rate, channels, csd[0], preSkip = aacPriming ?: 0, sourceClockQualified = sourceClockQualified,
                    sourcePcmOriginUs = sourcePcmOriginUs, estimatedSourceClock = estimated, windowsEstimatedSourceClock = windows)
            }
            "raw" -> {
                protocolRequire(channels == 2 && csd.isEmpty() && json.string("sampleFormat") == "s16le", "Raw audio requires stereo s16le", "UNSUPPORTED_CONFIG")
                AudioFormat("pcm", rate, channels, ByteArray(0), sourceClockQualified = sourceClockQualified,
                    estimatedSourceClock = estimated, windowsEstimatedSourceClock = windows)
            }
            else -> throw ProtocolException("UNSUPPORTED_CONFIG", "Unsupported audio codec")
        }.also { format ->
            if (windows && codec != "raw") {
                protocolRequire(WindowsCodedAudioTiming(format).supportsInitialMapping(),
                    "Windows coded PCM origin and priming exceed the supported timestamp range", "UNSUPPORTED_CONFIG")
            }
        }
    }

    fun opusHead(bytes: ByteArray, channels: Int): Pair<Int, Int> {
        protocolRequire(bytes.size == 19 && bytes.copyOfRange(0, 8).contentEquals("OpusHead".toByteArray(Charsets.US_ASCII)), "Expected canonical 19-byte OpusHead")
        protocolRequire(bytes[8].toInt() == 1 && bytes[9].toInt() == channels && bytes[18].toInt() == 0, "Unsupported Opus version/channels/mapping")
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return (buffer.getShort(10).toInt() and 0xffff) to buffer.getShort(16).toInt()
    }

    fun mime(codec: String) = when (codec) {
        "h264" -> "video/avc"
        "h265" -> "video/hevc"
        "av1" -> "video/av01"
        else -> throw ProtocolException("UNSUPPORTED_CONFIG", "Unsupported video codec")
    }

    fun annexB(bytes: ByteArray) = bytes.size >= 4 &&
        bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
        (bytes[2] == 1.toByte() || bytes[2] == 0.toByte() && bytes[3] == 1.toByte())

    private fun csd(json: JSONObject): List<ByteArray> {
        val array = json.array("csd")
        protocolRequire(array.length() <= 8, "Too many codec configuration buffers")
        return (0 until array.length()).map {
            val value = array.opt(it)
            protocolRequire(value is String, "Codec configuration must be Base64 strings")
            base64(value as String)
        }
    }

    private fun base64(value: String): ByteArray {
        protocolRequire(value.length % 4 == 0 && value.matches(Regex("[A-Za-z0-9+/]*={0,2}")), "Invalid canonical Base64")
        val result = try { Base64.getDecoder().decode(value) } catch (_: IllegalArgumentException) {
            throw ProtocolException("PROTOCOL", "Invalid Base64")
        }
        protocolRequire(Base64.getEncoder().encodeToString(result) == value, "Noncanonical Base64")
        return result
    }
}

class TrackState(private val tracks: List<Int>, private val trackLocalStartup: Boolean = false) {
    private val generations = mutableMapOf<Int, Long>()
    private val incarnations = mutableMapOf<Int, Int>()
    private val timestamps = mutableMapOf<Int, Long>()
    private val ready = mutableSetOf<Int>()
    private val codecs = mutableMapOf<Int, String>()
    private var initialReady = false
    private val initiallyReady = mutableSetOf<Int>()

    fun allReady(): Boolean = ready.containsAll(tracks)
    fun allInitiallyReady(): Boolean = initiallyReady.containsAll(tracks)
    fun initiallyReady(track: Int): Boolean = track in initiallyReady

    fun configure(track: Int, generation: Long, codec: String? = null) {
        protocolRequire(track in tracks, "Track is not enabled")
        protocolRequire(generation == (generations[track] ?: 0) + 1, "Stale or skipped track generation")
        generations[track] = generation
        if (codec == null) codecs.remove(track) else codecs[track] = codec
        ready.remove(track)
        timestamps.remove(track)
    }

    fun configureLane(track: Int, generation: Long, incarnation: Int, codec: String? = null) {
        protocolRequire(track in tracks, "Track is not enabled")
        val previousGeneration = generations[track] ?: 0L
        val previousIncarnation = incarnations[track] ?: 0
        protocolRequire(incarnation > 0 && (incarnation > previousIncarnation ||
            track == 1 && incarnation == previousIncarnation && generation > previousGeneration),
            "Media incarnation or video source generation must advance")
        protocolRequire(generation >= previousGeneration && generation > 0,
            "Stale track generation")
        if (generation == previousGeneration)
            protocolRequire(codecs[track] == codec, "Source codec changed without a new generation")
        incarnations[track] = incarnation
        generations[track] = generation
        if (codec == null) codecs.remove(track) else codecs[track] = codec
        ready.remove(track)
        if (generation != previousGeneration) timestamps.remove(track)
    }

    fun ready(track: Int) {
        protocolRequire(generations.containsKey(track), "Track not configured")
        ready.add(track)
        initiallyReady.add(track)
        if (ready.containsAll(tracks)) initialReady = true
    }

    fun readyLane(track: Int, incarnation: Int) {
        protocolRequire(incarnations[track] == incarnation, "Stale media incarnation")
        ready(track)
    }

    fun retireLane(track: Int, incarnation: Int): Boolean {
        if (incarnations[track] != incarnation) return false
        ready.remove(track)
        return true
    }

    fun media(message: Message) {
        protocolRequire((trackLocalStartup || initialReady) && message.track in ready,
            if (trackLocalStartup) "Media arrived before its track was ready"
            else "Media arrived before all initial tracks were ready")
        protocolRequire(generations[message.track] == message.generation, "Stale media generation")
        protocolRequire(message.ptsUs >= 0, "Negative media PTS")
        val opus = message.type == Type.AUDIO_PACKET && message.track == 2 && codecs[message.track] == "opus"
        if (!opus)
            protocolRequire(message.ptsUs >= (timestamps[message.track] ?: 0), "Decreasing media PTS")
        timestamps[message.track] = message.ptsUs
    }

    fun mediaLane(message: Message, incarnation: Int) {
        protocolRequire(incarnations[message.track] == incarnation, "Stale media incarnation")
        media(message)
    }
}
