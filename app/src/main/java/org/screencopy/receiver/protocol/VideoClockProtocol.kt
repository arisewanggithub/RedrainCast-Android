package org.screencopy.receiver.protocol

import org.json.JSONObject

object VideoClockProtocol {
    const val VERSION = 1
    const val IMPLEMENTED = true
    private const val CAPABILITY = "videoClockVersion"
    private const val SELECTION = "videoClock"
    private const val AUDIO_LED_CAPABILITY = "audioLedPresentationVersion"
    private const val ANDROID_PCM = "android-projection-monotonic-pcm"
    private const val ANDROID_COMPRESSED = "android-projection-monotonic-coded-pcm"
    private const val COMPRESSED_AUDIO_LED_CAPABILITY = "compressedAudioLedPresentationVersion"
    private const val ESTIMATED_AUDIO_LED_CAPABILITY = "estimatedAudioLedPresentationVersion"
    private const val ANDROID_ESTIMATED = "android-projection-estimated-pcm"
    private const val ESTIMATED_AUDIO_LED_VERSION = 2
    private const val WINDOWS_ESTIMATED_CAPABILITY = "windowsEstimatedAudioLedPresentationVersion"
    private const val WINDOWS_ESTIMATED = "windows-wgc-process-loopback-estimated-pcm-v1"
    const val WINDOWS_AV1_SDR = "videoClock.windows.av1.sdr.v1"
    const val WINDOWS_HEVC_HDR10 = "videoClock.windows.hevc.hdr10.v1"

    internal fun windowsCombinations(negotiated: Boolean, av1Decoder: Boolean, hdrNegotiated: Boolean,
                                     capabilities: ReceiveCapabilities, nativeHdrSurface: Boolean): Set<String> =
        if (!negotiated) emptySet() else buildSet {
            if (av1Decoder) add(WINDOWS_AV1_SDR)
            if (hdrNegotiated && capabilities.hdr10 && capabilities.nativeHdrAvailable == true && nativeHdrSurface)
                add(WINDOWS_HEVC_HDR10)
        }

    internal fun windowsCombination(codec: String, color: HdrVideoColor?): String? = when {
        codec == "av1" && color == null -> WINDOWS_AV1_SDR
        codec == "h265" && color != null -> WINDOWS_HEVC_HDR10
        codec in setOf("h264", "h265") && color == null -> null
        else -> throw ProtocolException("UNSUPPORTED_CONFIG", "Unsupported Windows codec/color combination")
    }

    fun offerAudioLed(root: JSONObject) { root.put(AUDIO_LED_CAPABILITY, VERSION) }
    fun offerCompressedAudioLed(root: JSONObject) { root.put(COMPRESSED_AUDIO_LED_CAPABILITY, VERSION) }
    fun offerEstimatedAudioLed(root: JSONObject) { root.put(ESTIMATED_AUDIO_LED_CAPABILITY, ESTIMATED_AUDIO_LED_VERSION) }
    internal fun offerWindowsEstimatedAudioLed(root: JSONObject) { root.put(WINDOWS_ESTIMATED_CAPABILITY, VERSION) }
    internal fun windowsEstimatedAudioLedSupported(root: JSONObject): Boolean =
        supported(root, WINDOWS_ESTIMATED_CAPABILITY)
    internal fun windowsEstimatedAudioLedSelected(root: JSONObject): Boolean =
        root.optJSONObject(SELECTION)?.opt("sourceTiming") == WINDOWS_ESTIMATED

    fun audioLedSupported(root: JSONObject): Boolean = supported(root, AUDIO_LED_CAPABILITY)
    fun compressedAudioLedSupported(root: JSONObject): Boolean = supported(root, COMPRESSED_AUDIO_LED_CAPABILITY)
    fun estimatedAudioLedSupported(root: JSONObject): Boolean =
        supported(root, ESTIMATED_AUDIO_LED_CAPABILITY, ESTIMATED_AUDIO_LED_VERSION)
    fun estimatedAudioLedSelected(root: JSONObject): Boolean =
        root.optJSONObject(SELECTION)?.opt("sourceTiming") == ANDROID_ESTIMATED

    private fun supported(root: JSONObject, capability: String, expected: Int = VERSION): Boolean =
        root.has(capability) && root.integer(capability).also {
            protocolRequire(it > 0, "Invalid $capability")
        } == expected

    fun offer(root: JSONObject, implemented: Boolean = IMPLEMENTED) {
        if (implemented) root.put(CAPABILITY, VERSION)
    }

    private fun version(root: JSONObject): Int? {
        if (!root.has(CAPABILITY)) return null
        return root.integer(CAPABILITY).also {
            protocolRequire(it > 0, "Invalid videoClockVersion")
        }
    }

    fun acceptOffer(root: JSONObject, recovery: Boolean, implemented: Boolean = IMPLEMENTED): Boolean =
        version(root) == VERSION && recovery && implemented

    fun acknowledge(root: JSONObject, offered: Boolean, recovery: Boolean): Boolean {
        val version = version(root) ?: return false
        protocolRequire(offered, "Unsolicited videoClockVersion acknowledgement")
        protocolRequire(version == VERSION, "Incompatible video clock protocol", "UNSUPPORTED_CONFIG")
        protocolRequire(recovery, "Video clock requires negotiated stream recovery")
        return true
    }

    fun requireSelection(negotiated: Boolean, video: Boolean, audio: Boolean) {
        protocolRequire(!video || !audio || negotiated,
            "Independent video/audio playback is not supported by this receiver; update the receiver", "UNSUPPORTED_CONFIG")
    }

    fun apply(root: JSONObject, negotiated: Boolean, video: Boolean, audio: Boolean,
              audioLed: Boolean = false, compressed: Boolean = false, estimated: Boolean = false): JSONObject {
        requireSelection(negotiated, video, audio)
        require(!estimated || audioLed && !compressed)
        protocolRequire(!audioLed || negotiated && video && audio, "Audio-led selection requires A/V negotiation",
            "UNSUPPORTED_CONFIG")
        if (negotiated && video && audio)
            root.put(SELECTION, JSONObject().put("version", VERSION).apply {
                put("mode", if (audioLed) "audio-led" else "independent")
                if (audioLed) put("sourceTiming", when {
                    estimated -> ANDROID_ESTIMATED
                    compressed -> ANDROID_COMPRESSED
                    else -> ANDROID_PCM
                })
            })
        return root
    }

    fun selection(root: JSONObject, negotiated: Boolean, video: Boolean, audio: Boolean,
                  audioLedNegotiated: Boolean = false, audioCodec: String? = null,
                  audioSource: String? = null, compressedAudioLedNegotiated: Boolean = false,
                  audioEncoder: String? = null, audioOptions: String? = null,
                  estimatedAudioLedNegotiated: Boolean = false,
                  windowsEstimatedAudioLedNegotiated: Boolean = false): Boolean {
        if (!root.has(SELECTION)) {
            requireSelection(negotiated, video, audio)
            protocolRequire(!video || !audio, "Negotiated independent videoClock selection is missing",
                "UNSUPPORTED_CONFIG")
            return false
        }
        val value = root.obj(SELECTION)
        val keys = value.keys().asSequence().toSet()
        val version = value.integer("version")
        protocolRequire(version == VERSION, "Incompatible video clock selection", "UNSUPPORTED_CONFIG")
        val mode = value.string("mode")
        protocolRequire(video && audio, "videoClock requires both tracks")
        protocolRequire(negotiated, "Video clock was not negotiated", "UNSUPPORTED_CONFIG")
        if (windowsEstimatedAudioLedSelected(root)) {
            protocolRequire(windowsEstimatedAudioLedNegotiated,
                "Windows estimated audio-led presentation v1 was not negotiated", "UNSUPPORTED_CONFIG")
            protocolRequire(mode == "audio-led" && audioSource == "output" && audioOptions == "" &&
                audioCodec in setOf("raw", "aac", "opus") && keys == setOf("version", "mode", "sourceTiming"),
                "Unsupported Windows estimated audio-led presentation settings", "UNSUPPORTED_CONFIG")
            return true
        }
        if (mode == "independent") {
            protocolRequire(keys == setOf("version", "mode"), "Invalid videoClock members")
            return false
        }
        val sourceTiming = when {
            estimatedAudioLedSelected(root) && estimatedAudioLedNegotiated &&
                audioCodec in setOf("raw", "aac", "opus") -> ANDROID_ESTIMATED
            audioCodec == "raw" && audioLedNegotiated -> ANDROID_PCM
            audioCodec == "aac" && compressedAudioLedNegotiated -> ANDROID_COMPRESSED
            audioCodec == "opus" && compressedAudioLedNegotiated &&
                audioEncoder == "c2.android.opus.encoder" && audioOptions == "" -> ANDROID_COMPRESSED
            else -> null
        }
        protocolRequire(mode == "audio-led" && sourceTiming != null &&
            audioSource in setOf("playback", "output") &&
            keys == setOf("version", "mode", "sourceTiming") && value.opt("sourceTiming") == sourceTiming,
            "Unsupported audio-led presentation profile", "UNSUPPORTED_CONFIG")
        return true
    }

    internal fun useEstimatedAudioLed(enabled: Boolean, mutual: Boolean, video: Boolean, audio: Boolean,
                                      source: String): Boolean =
        enabled && mutual && video && audio && source in setOf("playback", "output")
}
