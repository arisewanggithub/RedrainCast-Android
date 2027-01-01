package org.screencopy.receiver.protocol

import dev.screencopy.sender.Settings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class WindowsAudioLedConfigurationTest {
    @Test fun codecColorCombinationsRequireExactBilateralIdsOnlyForWindowsSelection() {
        val av1 = VideoClockProtocol.WINDOWS_AV1_SDR
        val hdr = VideoClockProtocol.WINDOWS_HEVC_HDR10
        val request = Settings().apply { video = true; audio = true; audioCodec = "raw" }.request()
        request.getJSONObject("audio").put("source", "output")
        request.put("videoClock", JSONObject().put("version", 1).put("mode", "audio-led")
            .put("sourceTiming", "windows-wgc-process-loopback-estimated-pcm-v2"))
        ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250), true, true)
        fun parse(ids: Set<String> = emptySet(), caps: ReceiveCapabilities = ReceiveCapabilities(true, true)) =
            Request.parse(request, ReceiverOptionProtocol.IMPLEMENTED, hdrNegotiated = true,
                receiveCapabilities = caps, videoClockNegotiated = true, windowsEstimatedAudioLedNegotiated = true,
                windowsVideoCombinations = ids)
        for (codec in listOf("h264", "h265")) {
            request.getJSONObject("video").put("codec", codec)
            assertTrue(parse().windowsEstimatedAudioLed)
        }
        request.getJSONObject("video").put("codec", "av1")
        for (ids in listOf(emptySet(), setOf(hdr), setOf(av1.uppercase()), setOf("$av1.extra"))) {
            assertEquals("UNSUPPORTED_CONFIG", assertThrows(ProtocolException::class.java) { parse(ids) }.code)
        }
        assertTrue(parse(setOf(av1)).windowsEstimatedAudioLed)
        request.getJSONObject("video").put("codec", "h265")
        request.put("videoColor", HdrVideoColor().json())
        assertThrows(ProtocolException::class.java) { parse(setOf(av1)) }
        assertNotNull(parse(setOf(hdr)).videoColor)
        for (caps in listOf(ReceiveCapabilities(true, false, true), ReceiveCapabilities(true, null, true),
            ReceiveCapabilities(false, true))) {
            assertThrows(ProtocolException::class.java) { parse(setOf(hdr), caps) }
        }
        request.remove("videoColor")
        request.getJSONObject("video").put("codec", "av1")
        request.put("videoClock", JSONObject().put("version", 1).put("mode", "independent"))
        assertFalse(parse().audioLedPresentation)
        request.put("videoClock", JSONObject().put("version", 1).put("mode", "audio-led")
            .put("sourceTiming", "android-projection-estimated-pcm"))
        assertFalse(Request.parse(request, ReceiverOptionProtocol.IMPLEMENTED, videoClockNegotiated = true,
            estimatedAudioLedNegotiated = true).windowsEstimatedAudioLed)
    }

    @Test fun optionalCombinationsRequireUsableDecoderAndNativeHdrRouteRatherThanMappingClaims() {
        val native = ReceiveCapabilities(true, true)
        val all = setOf(VideoClockProtocol.WINDOWS_AV1_SDR, VideoClockProtocol.WINDOWS_HEVC_HDR10)
        assertEquals(all, VideoClockProtocol.windowsCombinations(true, true, true, native, true))
        assertTrue(VideoClockProtocol.windowsCombinations(false, true, true, native, true).isEmpty())
        assertEquals(setOf(VideoClockProtocol.WINDOWS_HEVC_HDR10),
            VideoClockProtocol.windowsCombinations(true, false, true, native, true))
        for ((hdr, caps, surface) in listOf(
            Triple(false, native, true), Triple(true, native, false),
            Triple(true, ReceiveCapabilities(true, false, true), true),
            Triple(true, ReceiveCapabilities(true, null, true), true),
            Triple(true, ReceiveCapabilities(false, true), true)
        )) assertEquals(setOf(VideoClockProtocol.WINDOWS_AV1_SDR),
            VideoClockProtocol.windowsCombinations(true, true, hdr, caps, surface))
    }

    @Test fun requiresExactCapabilityAndSelectionWithoutBorrowingAndroidSupport() {
        val capability = "windowsEstimatedAudioLedPresentationVersion"
        fun supported(value: Any) =
            VideoClockProtocol.windowsEstimatedAudioLedSupported(JSONObject().put(capability, value))
        assertTrue(supported(2))
        assertFalse(supported(1))
        assertFalse(supported(3))
        listOf("2", 2.0, true, 0).forEach {
            assertThrows(ProtocolException::class.java) { supported(it) }
        }
        assertFalse(VideoClockProtocol.windowsEstimatedAudioLedSupported(
            JSONObject().put("WindowsEstimatedAudioLedPresentationVersion", 2)
                .also(VideoClockProtocol::offerEstimatedAudioLed)))

        val request = Settings().apply { video = true; audio = true; audioCodec = "opus" }.request()
        val audio = request.getJSONObject("audio").put("enabled", true).put("source", "output")
            .put("encoder", "libopus").put("codecOptions", "")
        val clock = JSONObject().put("version", 1).put("mode", "audio-led")
            .put("sourceTiming", "windows-wgc-process-loopback-estimated-pcm-v2")
        request.put("videoClock", clock)
        fun parse(windows: Boolean = true, base: Boolean = true): Request {
            ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250),
                videoEnabled = true, audioEnabled = audio.getBoolean("enabled"))
            return Request.parse(request, ReceiverOptionProtocol.IMPLEMENTED,
                videoClockNegotiated = base, estimatedAudioLedNegotiated = true,
                windowsEstimatedAudioLedNegotiated = windows)
        }
        assertTrue(parse().windowsEstimatedAudioLed)
        assertTrue(parse().estimatedAudioLed)
        clock.put("sourceTiming", "windows-wgc-process-loopback-estimated-pcm-v1")
        assertEquals("UNSUPPORTED_CONFIG", assertThrows(ProtocolException::class.java) { parse() }.code)
        clock.put("sourceTiming", "windows-wgc-process-loopback-estimated-pcm-v2")
        val video = request.getJSONObject("video").put("codecOptions", "custom")
        assertEquals("UNSUPPORTED_CONFIG", assertThrows(ProtocolException::class.java) { parse() }.code)
        video.put("codecOptions", "")
        assertThrows(ProtocolException::class.java) { parse(windows = false) }
        assertThrows(ProtocolException::class.java) { parse(base = false) }
        audio.put("source", "playback")
        assertThrows(ProtocolException::class.java) { parse() }
        audio.put("source", "output").put("codecOptions", "custom")
        assertThrows(ProtocolException::class.java) { parse() }
        audio.put("codecOptions", "").put("enabled", false)
        assertThrows(ProtocolException::class.java) { parse() }
        audio.put("enabled", true)
        clock.put("sourceTiming", "Windows-wgc-process-loopback-estimated-pcm-v2")
        assertThrows(ProtocolException::class.java) { parse() }
        clock.put("sourceTiming", "android-projection-estimated-pcm")
        video.put("codecOptions", "custom")
        assertFalse(parse(windows = false).windowsEstimatedAudioLed)
        request.put("videoClock", JSONObject().put("version", 1).put("mode", "independent"))
        assertFalse(parse().audioLedPresentation)
    }

    @Test fun windowsOpusRequiresCanonicalOriginAndDeferredModeButAndroidCanOmitMapping() {
        val config = opus(312)
        val expected = windows("opus")
        val format = Configuration.audio(config, expected)
        assertEquals(5_000_007L, format.sourcePcmOriginUs)
        assertTrue(format.windowsEstimatedSourceClock)
        assertThrows(ProtocolException::class.java) {
            Configuration.audio(config, expected.copy(estimatedAudioLed = false, windowsEstimatedAudioLed = false))
        }
        for ((key, badValues) in mapOf(
            "estimatedSourcePcmOriginUs" to listOf(null, "05000007", "0", "1", 5000007, " 5000007",
                (Long.MAX_VALUE / 48000).toString()),
            "audioRecovery" to listOf(null, "deferred-v2"),
            "recoveryPtsUs" to listOf("5000007"),
            "sourceClockQualified" to listOf(true),
            "csd" to listOf(JSONArray().put("EZQ="))
        )) for (value in badValues) {
            val invalid = JSONObject(config.toString()).put(key, value)
            assertThrows("$key=$value", ProtocolException::class.java) { Configuration.audio(invalid, expected) }
        }
        config.remove("estimatedSourcePcmOriginUs")
        assertFalse(Configuration.audio(config, expected.copy(windowsEstimatedAudioLed = false)).estimatedSourceClock)
    }

    @Test fun windowsV2FixtureKeepsExactCodedOrdinalAndRecoveryWirePts() {
        val timing = WindowsCodedAudioTiming(Configuration.audio(opus(312), windows("opus")))
        // Local Windows windows-sender-timing-v2.json: capture QPC 50000079 -> origin 5000007.
        val ordinals = listOf(0L, 960, 1920, 2880, 96000, 96960, 97920, 98880)
        val wirePts = listOf(4993507L, 5013507, 5033507, 5053507, 6993507, 7013507, 7033507, 7053507)
        for ((ordinal, pts) in ordinals.zip(wirePts)) {
            assertEquals(ordinal - 312, timing.sourceFrame(pts))
            assertNull(timing.sourceFrame(pts + 1))
            assertNull(timing.sourceFrame(pts - 1))
        }
        assertTrue(timing.supportsInitialMapping())
        assertEquals(-312L, timing.sourceFrameForAuZero)
    }

    @Test fun opusPreservesHeaderGainAndAcceptsOnlyMatchingBoundedPadding() {
        val expected = windows("opus")
        for (padding in listOf(0, 312, 9600)) {
            val config = opus(padding)
            val format = Configuration.audio(config, expected)
            assertEquals(padding, format.preSkip)
            assertEquals(-11, format.outputGainQ8)
            config.put("codecDelayNs", config.getInt("codecDelayNs") + 1)
            assertThrows(ProtocolException::class.java) { Configuration.audio(config, expected) }
        }
        assertThrows(ProtocolException::class.java) { Configuration.audio(opus(9601), expected) }
        val config = opus(312)
        for ((field, value) in listOf("sourcePrimingFrames" to 312, "seekPrerollNs" to 1, "channels" to 1)) {
            assertThrows(ProtocolException::class.java) {
                Configuration.audio(JSONObject(config.toString()).put(field, value), expected)
            }
        }
    }

    @Test fun rawSelectsPerPacketMappingWithoutCodedMetadata() {
        val config = JSONObject().put("codec", "raw").put("sampleFormat", "s16le")
            .put("channels", 2).put("sampleRate", 48000).put("csd", JSONArray())
        val format = Configuration.audio(config, windows("raw"))
        assertTrue(format.estimatedSourceClock)
        assertNull(format.sourcePcmOriginUs)
        assertThrows(ProtocolException::class.java) {
            Configuration.audio(config.put("estimatedSourcePcmOriginUs", "5000007"), windows("raw"))
        }
    }

    private fun windows(codec: String) = Request("h264", codec, 60, "", audioLedPresentation = true,
        estimatedAudioLed = true, windowsEstimatedAudioLed = true)

    private fun coded(codec: String, csd: String) = JSONObject().put("codec", codec).put("sampleRate", 48000)
        .put("channels", 2).put("csd", JSONArray().put(csd)).put("estimatedSourcePcmOriginUs", "5000007")
        .put("audioRecovery", "deferred-v1")

    private fun opus(padding: Int): JSONObject {
        val head = "OpusHead".toByteArray() + byteArrayOf(1, 2, padding.toByte(), (padding shr 8).toByte(),
            0, 0, 0, 0, -11, -1, 0)
        return coded("opus", Base64.getEncoder().encodeToString(head))
            .put("codecDelayNs", (padding * 1_000_000_000L / 48000).toInt()).put("seekPrerollNs", 80_000_000)
    }
}
