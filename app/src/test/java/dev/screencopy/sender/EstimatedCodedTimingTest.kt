package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.AudioPacketTiming

class EstimatedCodedTimingTest {
    private fun config(priming: Int) = CodecConfig.audio("opus",
        "OpusHead".toByteArray() + byteArrayOf(1, 2, priming.toByte(), (priming shr 8).toByte(),
            0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0))

    @Test fun normalizesOpusStartPtsWithSignedFloorEvenWithFractionalPreskip() {
        val origin = 3_000_000L
        val payload = byteArrayOf(0xf8.toByte(), 0xff.toByte(), 0xfe.toByte())
        for (priming in listOf(312, 313)) {
            val config = config(priming)
            val coded = EstimatedCodedTiming(origin, config, priming)
            for (ordinal in 0L..2880L step 960) {
                val capturePts = origin + ordinal * 1_000_000 / 48000
                val wirePts = checkNotNull(coded.packet(config.takeIf { ordinal == 0L },
                    payload, capturePts, ordinal + 960))
                val timing = AudioPacketTiming.fromConfig(config)
                assertEquals(origin + Math.floorDiv((ordinal - priming) * 1_000_000, 48000L), wirePts)
                assertEquals(origin + Math.floorDiv((ordinal + 960 - priming) * 1_000_000, 48000L),
                    timing.endPts(wirePts, payload))
            }
        }
    }

    @Test fun opusAcceptsEncoderEndPtsButWithdrawsMappingWhenOutputExceedsSubmittedPcm() {
        val origin = 3_000_000L
        val config = config(312)
        val payload = byteArrayOf(0xf8.toByte(), 0xff.toByte(), 0xfe.toByte())
        val timing = EstimatedCodedTiming(origin, config, 312)
        assertEquals(origin - 6_500, timing.packet(config, payload, origin + 20_000, 960))
        assertEquals(origin + 13_500, timing.packet(null, payload, origin + 40_000, 1920))
        assertEquals(origin.toString(), config.getString("estimatedSourcePcmOriginUs"))
        assertFalse(config.has("sourceClockQualified"))
        assertNull(timing.packet(null, payload, origin + 60_000, 1920))
    }
}
