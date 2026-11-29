package org.screencopy.receiver.protocol

import dev.screencopy.sender.Settings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VideoClockProtocolTest {
    private fun request(video: Boolean = true, audio: Boolean = true) =
        ReceiverOptionProtocol.apply(
            Settings().apply { this.video = video; this.audio = audio }.request(),
            ReceiverOptions(videoQueueLimitMs = 250.takeIf { video }, audioQueueLimitMs = 250.takeIf { audio }),
            video, audio)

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

    @Test fun independentDualTrackSelectionRequiresNegotiationAndBothTracks() {
        val dual = VideoClockProtocol.apply(request(), true, true, true)
        assertEquals(250, Request.parse(dual, negotiated = ReceiverOptionProtocol.IMPLEMENTED,
            videoClockNegotiated = true).receiverOptions.audioQueueLimitMs)
        assertThrows(ProtocolException::class.java) {
            Request.parse(dual, negotiated = ReceiverOptionProtocol.IMPLEMENTED)
        }
        for ((video, audio) in listOf(true to false, false to true)) {
            val single = request(video, audio)
            VideoClockProtocol.apply(single, negotiated = false, video = video, audio = audio)
            assertFalse(single.has("videoClock"))
            Request.parse(single, negotiated = ReceiverOptionProtocol.IMPLEMENTED,
                audioOnlyNegotiated = true, videoClockNegotiated = true)
            single.put("videoClock", JSONObject().put("version", 1).put("mode", "independent"))
            assertThrows(ProtocolException::class.java) {
                Request.parse(single, negotiated = ReceiverOptionProtocol.IMPLEMENTED,
                    audioOnlyNegotiated = true, videoClockNegotiated = true)
            }
        }
        val unsupported = assertThrows(ProtocolException::class.java) {
            VideoClockProtocol.apply(request(), false, true, true)
        }
        assertEquals("UNSUPPORTED_CONFIG", unsupported.code)
    }

    @Test fun malformedSelectionsAreRejectedEvenWithoutNegotiation() {
        for (value in listOf(
            "independent", JSONObject.NULL, JSONObject(), JSONObject().put("version", "1").put("mode", "independent"),
            JSONObject().put("version", 1).put("mode", true),
            JSONObject().put("version", 1).put("mode", "unknown"),
            JSONObject().put("version", 1).put("mode", "audio").put("extra", false)
        )) {
            assertThrows(ProtocolException::class.java) {
                Request.parse(request().put("videoClock", value), negotiated = ReceiverOptionProtocol.IMPLEMENTED)
            }
        }
        assertThrows(ProtocolException::class.java) {
            Request.parse(request().put("videoClock",
                JSONObject().put("version", 2).put("mode", "independent")),
                negotiated = ReceiverOptionProtocol.IMPLEMENTED, videoClockNegotiated = true)
        }
    }
}
