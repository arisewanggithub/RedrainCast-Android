package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.AudioPacketTiming

class EstimatedCodedTimingTest {
    @Test fun recoveryFreshnessUsesExactCaptureFrameEndEvenWithFractionalPrimingOffset() {
        val origin = 3_000_000L
        val payload = byteArrayOf(1)
        for (priming in listOf(2112, 2113)) {
            val config = CodecConfig.audio("aac", byteArrayOf(0x11, 0x90.toByte()))
            val coded = EstimatedCodedTiming("aac", origin, config, priming)
            for (ordinal in 0L..3072L step 1024) {
                val capturePts = origin + ordinal * 1_000_000 / 48000
                val wirePts = checkNotNull(coded.packet(config.takeIf { ordinal == 0L },
                    payload, capturePts, ordinal + 1024))
                val timing = AudioPacketTiming.fromConfig(config)
                assertEquals(origin + Math.floorDiv((ordinal - priming) * 1_000_000, 48000L), wirePts)
                assertEquals(origin + (ordinal + 1024) * 1_000_000 / 48000,
                    timing.recoverySelectionEndPts(wirePts, payload))
                val strict = AudioPacketTiming.fromConfig(org.json.JSONObject(config.toString()).apply {
                    remove("estimatedSourcePcmOriginUs")
                    put("sourcePcmOriginUs", origin.toString())
                    put("sourceClockQualified", true)
                })
                assertEquals(strict.endPts(wirePts, payload), strict.recoverySelectionEndPts(wirePts, payload))
            }
        }
    }

    @Test fun aacUsesReportedPrimingOnlyWhileMappingIsValid() {
        val origin = 3_000_000L
        val asc = byteArrayOf(0x11, 0x90.toByte())
        val payload = byteArrayOf(1)
        val exact = CodecConfig.audio("aac", asc)
        val reportedDelay = EstimatedCodedTiming("aac", origin, exact, 2112)
        assertEquals(origin - 44_000, checkNotNull(reportedDelay.packet(exact, payload, origin, 1024)))
        assertEquals(origin - 22_667, checkNotNull(reportedDelay.packet(null, payload, origin + 21_333, 2048)))
        assertNull(reportedDelay.packet(null, payload, origin + 60_000, 3072))
        assertEquals(2112, exact.getInt("sourcePrimingFrames"))
        assertFalse(exact.has("sourceClockQualified"))
        val approximate = CodecConfig.audio("aac", asc)
        val noDelay = EstimatedCodedTiming("aac", origin, approximate, 0)
        assertEquals(origin, checkNotNull(noDelay.packet(approximate, payload, origin, 1024)))
        assertFalse(approximate.has("sourcePrimingFrames"))
        assertNull(noDelay.packet(null, payload, origin + 21_333, 1024))
    }
}
