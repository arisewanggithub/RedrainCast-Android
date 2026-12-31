package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class BitratesTest {
    private fun ranges(codec: String = "opus", name: String = "encoder", min: Int = 64_000, max: Int = 192_000) =
        CodecBitrates(listOf(EncoderBitrate(codec, name, min, max)))

    @Test fun persistedBpsDisplayAsMbpsAndRoundTripWithoutDoubleScaling() {
        assertEquals("8", Bitrates.videoMbps(Settings().videoBitrate))
        for (bps in listOf(100_000, 100_001, 999_999, 1_000_001, 8_000_000, 12_345_678, 200_000_000))
            assertEquals(bps, Bitrates.videoBps(Bitrates.videoMbps(bps)))
        val saved = Settings.from(Settings().request())
        assertEquals(8_000_000, saved.videoBitrate)
        assertEquals(192_000, saved.audioBitrate)
    }
    @Test fun decimalRatesAreExactIncludingOneBitFractionAndDecimalComma() {
        assertEquals(2_500_000, Bitrates.videoBps("2.5"))
        assertEquals(2_000_001, Bitrates.videoBps("2.000001"))
        assertEquals(2_000_001, Bitrates.videoBps("2,000001"))
        assertEquals(500_000, Bitrates.videoBps(".5"))
        assertEquals(8_000_000, Bitrates.videoBps(" 8. "))
    }
    @Test fun conversionIsLocaleIndependentAndNeverUsesGrouping() {
        val before = Locale.getDefault()
        try {
            for (locale in listOf(Locale.US, Locale.GERMANY, Locale.FRANCE)) {
                Locale.setDefault(locale)
                assertEquals("1.234567", Bitrates.videoMbps(1_234_567))
                assertEquals(1_250_000, Bitrates.videoBps("1,25"))
                assertEquals(1_250_000, Bitrates.videoBps("1.25"))
            }
        } finally { Locale.setDefault(before) }
        for (input in listOf("1,000,000", "1.000,5", "1 000", "1_000"))
            assertThrows(IllegalArgumentException::class.java) { Bitrates.videoBps(input) }
    }
    @Test fun invalidNonfiniteFractionalBitOverflowAndRangeAreExplicitErrors() {
        for (input in listOf("", "NaN", "Infinity", "-1", "+1", "1e2", "0", "0.099999", "200.000001",
            "0.1000001", "2147.483648", "9999999999999999999999999999999999999999999"))
            assertThrows("Accepted invalid Mbps $input", IllegalArgumentException::class.java) { Bitrates.videoBps(input) }
    }
    @Test fun savedAndAssignedUserRatesCannotOverrideCodecPolicyOrRequest() {
        for ((codec, expected) in listOf("opus" to 256_000, "aac" to 320_000)) {
            for (legacy in listOf(0, 16_000, 128_000, 192_000, 150_500, 512_000, Int.MAX_VALUE)) {
                val root = Settings().saved().apply {
                    getJSONObject("audio").put("codec", codec).put("bitrate", legacy)
                }
                val settings = Settings.from(root)
                settings.audioBitrate = legacy
                assertEquals(expected, settings.audioBitrate)
                assertEquals(legacy, settings.saved().getJSONObject("audio").getInt("bitrate"))
                assertEquals(expected, Settings.from(settings.saved()).audioBitrate)
                assertEquals(expected, settings.request().getJSONObject("audio").getInt("bitrate"))
                settings.audioCodec = if (codec == "opus") "aac" else "opus"
                assertEquals(if (codec == "opus") 320_000 else 256_000,
                    settings.request().getJSONObject("audio").getInt("bitrate"))
            }
        }
    }
    @Test fun rawPlaceholderAndDisabledAudioRequestRemainUnchanged() {
        val settings = Settings().apply { audioBitrate = 123_456 }
        val raw = Settings.from(settings.saved())
        assertEquals(123_456, raw.request().getJSONObject("audio").getInt("bitrate"))
        for (codec in listOf("opus", "aac")) {
            raw.audioCodec = codec
            val restored = Settings.from(raw.saved())
            restored.audioCodec = "raw"
            assertEquals(123_456, restored.audioBitrate)
        }
        raw.audioCodec = "opus"; raw.audio = false
        val disabled = raw.request().getJSONObject("audio")
        assertFalse(disabled.getBoolean("enabled"))
        assertEquals("raw", disabled.getString("codec"))
        assertEquals(192_000, disabled.getInt("bitrate"))
        assertEquals("", disabled.getString("encoder"))
    }
    @Test fun encoderCapabilityValidationUsesFixedRateInsteadOfSavedOverride() {
        for ((codec, fixed) in listOf("opus" to 256_000, "aac" to 320_000)) {
            val settings = Settings().apply { audioCodec = codec; audioBitrate = 128_000 }
            val error = assertThrows(IllegalArgumentException::class.java) {
                Bitrates.validate(settings, ranges(codec, min = 64_000, max = fixed - 1))
            }
            assertTrue(error.message!!.contains("$fixed bits/s"))
            assertFalse(error.message!!.contains("choose a rate"))
            assertEquals("UNSUPPORTED_CONFIG", SessionOutcome.errorCode(error))
            Bitrates.validate(settings, ranges(codec, min = fixed, max = fixed))
            settings.audio = false
            Bitrates.validate(settings, ranges(codec, max = 128_000))
        }
    }
    @Test fun automaticEncoderRangeNeverUsesCompatibleSecondCandidateAsFallback() {
        val metadata = CodecBitrates(listOf(EncoderBitrate("opus", "a", 16_000, 128_000),
            EncoderBitrate("opus", "b", 128_000, 256_000)))
        assertFalse(metadata.permits("opus", "", 192_000))
        assertFalse(metadata.permits("opus", "a", 192_000))
        assertFalse(metadata.permits("opus", "", 512_000))
        assertTrue(metadata.describe("opus", "").contains("first advertised compatible encoder"))
        assertFalse(metadata.describe("opus", "").contains("hardware encoder"))
        assertTrue(metadata.describe("h264", "").contains("first advertised hardware encoder"))
        assertFalse(metadata.describe("opus", "").contains("b:"))
        assertTrue(metadata.describe("opus", "").contains("do not guarantee"))
        val unknown = CodecBitrates(listOf(EncoderBitrate("opus", "x", null, null, "not published")))
        assertTrue(unknown.permits("opus", "x", 192_000))
        assertTrue(unknown.describe("opus", "x").contains("unavailable"))
    }
    @Test fun applyAndStartupRejectStaleVideoAndAudioSettingsAgainstFreshPrivilegedRanges() {
        val metadata = CodecBitrates(listOf(EncoderBitrate("h264", "video", 100_000, 4_000_000),
            EncoderBitrate("aac", "audio", 64_000, 128_000)))
        val restored = Settings.from(Settings().apply { videoEncoder = "video" }.request())
        assertThrows(IllegalArgumentException::class.java) { Bitrates.validate(restored, metadata) }
        restored.videoBitrate = 4_000_000; restored.audioCodec = "aac"; restored.audioEncoder = "audio"
        assertThrows(IllegalArgumentException::class.java) { Bitrates.validate(restored, metadata) }
        restored.audioBitrate = 128_000
        assertThrows(IllegalArgumentException::class.java) { Bitrates.validate(restored, metadata) }
        restored.audioCodec = "raw"; restored.audioBitrate = 1
        Bitrates.validate(restored, metadata)
        restored.audioBitrate = 0
        assertThrows(IllegalArgumentException::class.java) { restored.validate() }
    }
    @Test fun internalMetadataRoundTripsAndMalformedDuplicateReportsFailExplicitly() {
        val metadata = ranges()
        assertEquals(metadata.encoders, CodecBitrates.fromReport("scrcpy listing\n" + metadata.report()).encoders)
        assertTrue(CodecBitrates.fromReport("old report without ranges").encoders.isEmpty())
        assertThrows(IllegalStateException::class.java) { CodecBitrates.fromReport(metadata.report() + "\n" + metadata.report()) }
        assertThrows(IllegalArgumentException::class.java) { EncoderBitrate("opus", "bad", 200_000, 100_000) }
    }
}
