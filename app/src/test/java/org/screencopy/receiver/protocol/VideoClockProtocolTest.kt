package org.screencopy.receiver.protocol

import dev.screencopy.sender.Settings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VideoClockProtocolTest {
    @Test fun capabilitiesAreGatedAndRequireMatchingRecovery() {
        val hello = JSONObject()
        VideoClockProtocol.offer(hello)
        assertEquals(1, hello.getInt("videoClockVersion"))
        assertFalse(VideoClockProtocol.acceptOffer(hello, recovery = true, implemented = false))
        assertFalse(VideoClockProtocol.acceptOffer(hello, recovery = false, implemented = true))
        assertTrue(VideoClockProtocol.acceptOffer(hello, recovery = true, implemented = true))
        assertTrue(VideoClockProtocol.acknowledge(hello, offered = true, recovery = true))
        assertThrows(ProtocolException::class.java) {
            VideoClockProtocol.acknowledge(hello, offered = false, recovery = true)
        }
        assertThrows(ProtocolException::class.java) {
            VideoClockProtocol.acknowledge(hello, offered = true, recovery = false)
        }
        for (invalid in listOf("1", 1.0, 0, -1, JSONObject.NULL)) {
            val malformed = JSONObject().put("videoClockVersion", invalid)
            assertThrows(ProtocolException::class.java) {
                VideoClockProtocol.acceptOffer(malformed, recovery = true)
            }
            assertThrows(ProtocolException::class.java) {
                VideoClockProtocol.acknowledge(malformed, offered = true, recovery = true)
            }
        }
        val newer = JSONObject().put("videoClockVersion", 2)
        assertFalse(VideoClockProtocol.acceptOffer(newer, recovery = true, implemented = true))
        assertThrows(ProtocolException::class.java) {
            VideoClockProtocol.acknowledge(newer, offered = true, recovery = true)
        }
    }

    @Test fun requestSelectionRequiresNegotiationAndBothTracks() {
        for ((sync, expected) in listOf(true to VideoClockMode.AUDIO, false to VideoClockMode.INDEPENDENT)) {
            val request = VideoClockProtocol.apply(Settings().request(), true, true, true, sync)
            assertEquals(expected, Request.parse(request, videoClockNegotiated = true).videoClockMode)
            assertThrows(ProtocolException::class.java) { Request.parse(request) }
        }
        val legacy = Settings().request()
        assertEquals(VideoClockMode.LEGACY, Request.parse(legacy).videoClockMode)
        assertThrows(ProtocolException::class.java) { Request.parse(legacy, videoClockNegotiated = true) }
        for ((video, audio) in listOf(true to false, false to true)) {
            val single = Settings().apply { this.video = video; this.audio = audio }.request()
            VideoClockProtocol.apply(single, negotiated = false, video = video, audio = audio, sync = false)
            assertFalse(single.has("videoClock"))
            assertEquals(VideoClockMode.LEGACY, Request.parse(single, audioOnlyNegotiated = true,
                videoClockNegotiated = true).videoClockMode)
            single.put("videoClock", JSONObject().put("version", 1).put("mode", "independent"))
            assertThrows(ProtocolException::class.java) {
                Request.parse(single, audioOnlyNegotiated = true, videoClockNegotiated = true)
            }
        }
        val unsupported = assertThrows(ProtocolException::class.java) {
            VideoClockProtocol.apply(Settings().request(), false, true, true, false)
        }
        assertEquals("UNSUPPORTED_CONFIG", unsupported.code)
        assertFalse(VideoClockProtocol.apply(Settings().request(), false, true, true, true).has("videoClock"))
    }

    @Test fun malformedSelectionsAreRejectedEvenWithoutNegotiation() {
        for (value in listOf(
            "independent", JSONObject.NULL, JSONObject(), JSONObject().put("version", "1").put("mode", "audio"),
            JSONObject().put("version", 1).put("mode", true),
            JSONObject().put("version", 1).put("mode", "unknown"),
            JSONObject().put("version", 1).put("mode", "audio").put("extra", false)
        )) {
            assertThrows(ProtocolException::class.java) {
                Request.parse(Settings().request().put("videoClock", value))
            }
        }
        assertThrows(ProtocolException::class.java) {
            Request.parse(Settings().request().put("videoClock",
                JSONObject().put("version", 2).put("mode", "audio")), videoClockNegotiated = true)
        }
    }
}
