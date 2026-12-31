package org.screencopy.receiver.protocol

import dev.screencopy.sender.CodecConfig
import dev.screencopy.sender.Settings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AudioLedNegotiationTest {
    @Test fun experimentCannotSubstituteForMutualSupportOrStrictAttestation() {
        val hello = JSONObject().also(VideoClockProtocol::offerEstimatedAudioLed)
        assertTrue(VideoClockProtocol.estimatedAudioLedSupported(hello))
        assertFalse(VideoClockProtocol.estimatedAudioLedSupported(JSONObject().put("estimatedAudioLedPresentationVersion", 1)))
        assertFalse(VideoClockProtocol.audioLedSupported(hello))
        assertFalse(VideoClockProtocol.compressedAudioLedSupported(hello))
        for (codec in listOf("raw", "opus")) {
            val request = VideoClockProtocol.apply(Settings().apply { audioCodec = codec }.request(),
                true, true, true, audioLed = true, estimated = true)
            ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250),
                videoEnabled = true, audioEnabled = true)
            fun parse(mutual: Boolean) = Request.parse(request, ReceiverOptionProtocol.IMPLEMENTED,
                videoClockNegotiated = true, audioLedNegotiated = true, compressedAudioLedNegotiated = true,
                estimatedAudioLedNegotiated = mutual)
            assertThrows(ProtocolException::class.java) { parse(false) }
            assertTrue(parse(true).estimatedAudioLed)
        }
        val experiment = Request("h264", "opus", 60, "", audioLedPresentation = true, estimatedAudioLed = true)
        val opus = dev.screencopy.sender.CodecConfig.audio("opus", java.util.Base64.getDecoder().decode("T3B1c0hlYWQBAjgBgLsAAAAAAA=="))
            .put("estimatedSourcePcmOriginUs", "3000000")
        val approximate = Configuration.audio(opus, experiment)
        assertTrue(approximate.estimatedSourceClock)
        assertFalse(approximate.sourceClockQualified)
        assertThrows(ProtocolException::class.java) { Configuration.audio(opus, experiment.copy(estimatedAudioLed = false)) }
        opus.put("sourceClockQualified", true)
        assertThrows(ProtocolException::class.java) { Configuration.audio(opus, experiment) }
    }

    @Test fun estimatedProfileRequiresCheckedSettingAndBothPlaybackTracks() {
        assertFalse(Settings().syncVideoToAudio)
        assertFalse(VideoClockProtocol.useEstimatedAudioLed(false, true, true, true, "playback"))
        assertFalse(VideoClockProtocol.useEstimatedAudioLed(true, false, true, true, "playback"))
        assertFalse(VideoClockProtocol.useEstimatedAudioLed(true, true, false, true, "playback"))
        assertFalse(VideoClockProtocol.useEstimatedAudioLed(true, true, true, false, "playback"))
        assertFalse(VideoClockProtocol.useEstimatedAudioLed(true, true, true, true, "mic"))
        assertTrue(VideoClockProtocol.useEstimatedAudioLed(true, true, true, true, "playback"))
        assertTrue(VideoClockProtocol.useEstimatedAudioLed(true, true, true, true, "output"))
    }

    @Test fun compressedProfileRequiresItsOwnCapabilityAndStrictPerGenerationAttestation() {
        val hello = JSONObject().also(VideoClockProtocol::offerAudioLed)
        assertFalse(VideoClockProtocol.compressedAudioLedSupported(hello))
        VideoClockProtocol.offerCompressedAudioLed(hello)
        for (codec in listOf("opus")) {
            val request = VideoClockProtocol.apply(Settings().apply {
                audioCodec = codec
                if (codec == "opus") audioEncoder = "c2.android.opus.encoder"
            }.request(), true, true, true, audioLed = true, compressed = true)
            ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250),
                videoEnabled = true, audioEnabled = true)
            fun parse(compressed: Boolean) = Request.parse(request, ReceiverOptionProtocol.IMPLEMENTED,
                videoClockNegotiated = true, audioLedNegotiated = true, compressedAudioLedNegotiated = compressed)
            assertThrows(ProtocolException::class.java) {
                parse(false)
            }
            assertTrue(parse(VideoClockProtocol.compressedAudioLedSupported(hello)).audioLedPresentation)
        }
        val opus = dev.screencopy.sender.CodecConfig.audio("opus", java.util.Base64.getDecoder().decode("T3B1c0hlYWQBAjgBgLsAAAAAAA=="))
        val selected = Request("h264", "opus", 60, "", audioLedPresentation = true)
        assertFalse(Configuration.audio(opus, selected).sourceClockQualified)
        opus.put("sourceClockQualified", true).put("sourcePcmOriginUs", "3000000")
        assertEquals(312, Configuration.audio(opus, selected).preSkip)
        assertThrows(ProtocolException::class.java) {
            Configuration.audio(opus, selected.copy(audioLedPresentation = false))
        }
    }

    @Test fun dualTrackDefaultsToIndependentAndSingleTrackOmitsSelection() {
        assertFalse(VideoClockProtocol.audioLedSupported(JSONObject()))
        assertFalse(VideoClockProtocol.selection(VideoClockProtocol.apply(JSONObject(), true, true, true),
            true, true, true, true, "raw", "playback"))
        assertFalse(VideoClockProtocol.apply(JSONObject(), true, false, true).has("videoClock"))
    }

    @Test fun onlyMutuallyNegotiatedProjectionPcmMayAttestItsSourceClock() {
        val capabilities = JSONObject().also(VideoClockProtocol::offerAudioLed)
        assertTrue(VideoClockProtocol.audioLedSupported(capabilities))
        val settings = Settings().apply { audioCodec = "raw" }
        val request = VideoClockProtocol.apply(settings.request(), true, true, true, audioLed = true)
        ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250),
            videoEnabled = true, audioEnabled = true)
        fun parse(eligible: Boolean = true) = Request.parse(request, ReceiverOptionProtocol.IMPLEMENTED,
            videoClockNegotiated = true, audioLedNegotiated = eligible)
        val selected = parse()
        assertTrue(selected.audioLedPresentation)
        assertThrows(ProtocolException::class.java) { parse(false) }
        val raw = CodecConfig.audio("raw", byteArrayOf())
        assertFalse(Configuration.audio(raw, selected).sourceClockQualified)
        raw.put("sourceClockQualified", true)
        assertTrue(Configuration.audio(raw, selected).sourceClockQualified)
        assertThrows(ProtocolException::class.java) {
            Configuration.audio(raw, selected.copy(audioLedPresentation = false))
        }
        request.getJSONObject("audio").put("codec", "opus")
        assertThrows(ProtocolException::class.java) { parse() }
        request.getJSONObject("audio").put("codec", "raw").put("source", "mic")
        assertThrows(ProtocolException::class.java) { parse() }
    }

    @Test fun onlyExactUnmodifiedOpusProfileCanSelectCodedAudioLedTiming() {
        for ((encoder, options) in listOf("" to "", "vendor.opus" to "", "C2.android.opus.encoder" to "",
            "c2.android.opus.encoder" to "complexity=5", "c2.android.opus.encoder" to " ")) {
            val request = Settings().apply {
                audioCodec = "opus"
                audioEncoder = encoder
                audioOptions = options
            }.request()
            ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250),
                videoEnabled = true, audioEnabled = true)
            fun parse() = Request.parse(request, ReceiverOptionProtocol.IMPLEMENTED,
                videoClockNegotiated = true, compressedAudioLedNegotiated = true)
            VideoClockProtocol.apply(request, true, true, true, audioLed = true, compressed = true)
            assertEquals("UNSUPPORTED_CONFIG", assertThrows(ProtocolException::class.java) { parse() }.code)
            VideoClockProtocol.apply(request, true, true, true)
            assertEquals("opus", parse().audioCodec)
            assertFalse(parse().audioLedPresentation)
        }
    }
}
