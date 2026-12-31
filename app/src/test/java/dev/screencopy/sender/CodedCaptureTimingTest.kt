package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import org.screencopy.receiver.media.AudioFormat
import org.screencopy.receiver.media.CodedPcmEvidence
import org.screencopy.receiver.media.StartupTrim
import org.screencopy.receiver.protocol.AudioRecoveryCommit.Bootstrap
import org.screencopy.receiver.protocol.Configuration
import org.screencopy.receiver.protocol.Request

class CodedCaptureTimingTest {
    private val origin = 3_000_000L
    private val opus = "OpusHead".toByteArray() +
        byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0)

    @Test fun attestedOpusRejectForwardGapsButFreshMidstreamLaneCanStartThere() {
        for ((codec, frames, priming) in listOf(Triple("opus", 960, 312))) {
            val format = AudioFormat(codec, 48_000, 2,
                opus, preSkip = priming)
            val packet = byteArrayOf(0xf8.toByte(), 0)
            fun pts(index: Int) = origin + Math.floorDiv((index * frames - priming) * 1_000_000L, 48_000L)
            fun decode(evidence: CodedPcmEvidence, index: Int, bootstrap: Bootstrap) =
                evidence.opusOutput(pts(index), frames, packet, bootstrap)
            val initial = Bootstrap.INITIAL
            val midstream = Bootstrap.MIDSTREAM
            assertNull(decode(CodedPcmEvidence(format, origin), 0, midstream))
            assertNull(decode(CodedPcmEvidence(format, origin), 3, initial))
            val evidence = CodedPcmEvidence(format, origin)
            assertNotNull(decode(evidence, 0, initial))
            assertNotNull(decode(evidence, 1, initial))
            assertNull(decode(evidence, 3, initial))
            assertFalse(evidence.valid)
            assertNull(evidence.sourceUnits(pts(3), 0))
            val replacement = CodedPcmEvidence(format, origin)
            assertNotNull(decode(replacement, 3, midstream))
            assertNotNull(decode(replacement, 4, midstream))
        }
    }

    @Test fun codedOrdinalRequiresSubmittedFramesAndAtMostOneMicrosecondRounding() {
        val timing = CodedCaptureTiming(origin, CodecConfig.audio("opus", opus), 312)
        val au = byteArrayOf(0xf8.toByte(), 0)
        assertNull(timing.decodedStartUs(au, origin + 20_000, 959))
        assertNull(timing.decodedStartUs(au, origin + 19_998, 960))
        assertNull(timing.decodedStartUs(au, origin + 20_002, 960))
        assertEquals(origin - 6500, timing.decodedStartUs(au, origin + 19_999, 960))
        assertEquals(origin + 13_500, timing.decodedStartUs(au, origin + 40_001, 1920))
    }

    @Test fun opusNormalizesAospEndOrdinalsAndDoesNotReapplyPreskipAtMidstreamRecovery() {
        val config = CodecConfig.audio("opus", opus)
        val timing = CodedCaptureTiming(origin, config, 312)
        val au = byteArrayOf(0xf8.toByte(), 0)
        assertNull(timing.decodedStartUs(au, origin, 960))
        val first = checkNotNull(timing.decodedStartUs(au, origin + 20_000, 960))
        val second = checkNotNull(timing.decodedStartUs(au, origin + 40_000, 1920))
        assertEquals(origin - 6500, first)
        assertEquals(origin + 13_500, second)
        val format = Configuration.audio(JSONObject(timing.attest(config).toString()), Request("h264", "opus", 60, "",
            audioLedPresentation = true))
        val initial = CodedPcmEvidence(format, origin)
        assertEquals(312, initial.opusOutput(first, 960, au))
        assertEquals(origin * 48000, initial.sourceUnits(first, 312))
        val resumed = CodedPcmEvidence(format, origin)
        assertEquals(0, resumed.opusOutput(second, 960, au))
        assertEquals((origin + 13_500) * 48000, resumed.sourceUnits(second, 0))
        assertNull(resumed.opusOutput(first, 960, au))
        assertFalse(resumed.valid)
        val nextEncoder = CodedCaptureTiming(origin + 1_000_000, config, 312)
        assertEquals(origin + 993_500, nextEncoder.decodedStartUs(au, origin + 1_020_000, 960))
    }
}
