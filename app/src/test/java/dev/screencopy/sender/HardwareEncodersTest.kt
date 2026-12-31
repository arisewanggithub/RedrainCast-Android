package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class HardwareEncodersTest {
    private fun encoder(name: String, codec: String = "h264", hardware: Boolean = true,
                        software: Boolean = false, isEncoder: Boolean = true, canonical: String = name,
                        alias: Boolean = false) = EncoderMetadata(name, canonical,
        listOf(HardwareEncoderPolicy.mimeTypes.getValue(codec)), isEncoder, hardware, software, alias)
    private fun backend(codec: String, name: String): String {
        val track = if (codec in setOf("h264", "h265", "av1")) "video" else "audio"
        return "    --$track-codec=$codec --$track-encoder='$name'"
    }

    @Test fun onlyVideoRequiresOfficialHardwareFlagsAndAllTracksRequireEncoderMimeCompatibility() {
        for (codec in HardwareEncoderPolicy.mimeTypes.keys) {
            val good = encoder("arbitrary.vendor", codec)
            assertTrue(HardwareEncoderPolicy.eligible(good, codec))
            val audio = HardwareEncoderPolicy.mimeTypes.getValue(codec).startsWith("audio/")
            assertEquals(audio, HardwareEncoderPolicy.eligible(encoder("c2.qti.fake", codec, hardware = false), codec))
            assertEquals(audio, HardwareEncoderPolicy.eligible(encoder("vendor.inconsistent", codec, software = true), codec))
            assertFalse(HardwareEncoderPolicy.eligible(encoder("vendor.decoder", codec, isEncoder = false), codec))
            assertEquals(audio, HardwareEncoderPolicy.eligible(encoder("c2.android.software", codec, false, true), codec))
            assertFalse(HardwareEncoderPolicy.eligible(good.copy(supportedTypes = listOf("wrong/mime")), codec))
            assertTrue(HardwareEncoderPolicy.eligible(good.copy(supportedTypes =
                good.supportedTypes.map { it.uppercase() }), codec))
        }
        assertFalse(HardwareEncoderPolicy.eligible(encoder("raw", "opus"), "raw"))
    }

    @Test fun reportRetainsSoftwareAudioFlagsWithoutMakingItsVideoMimeEligible() {
        val mixed = encoder("mixed.software", "opus", hardware = false, software = true).copy(
            supportedTypes = listOf("audio/opus", "video/avc"))
        val inventory = HardwareEncoders(listOf(encoder("hardware"), encoder("software", hardware = false, software = true),
            encoder("unknown", hardware = false), encoder("inconsistent", software = true),
            encoder("decoder", isEncoder = false), mixed,
            encoder("aac.software", "opus", false, true).copy(supportedTypes = listOf("audio/mp4a-latm"))))
        val restored = HardwareEncoders.fromReport(inventory.report())
        assertEquals(listOf("hardware"), restored.names("h264"))
        assertEquals(listOf("mixed.software"), restored.names("opus"))
        assertTrue(restored.names("aac").isEmpty())
        assertEquals(listOf(mixed), restored.candidates("opus"))
        assertTrue(restored.names("raw").isEmpty())
    }

    @Test fun aliasesPreserveExactExplicitNamesAndBackendOrderingForAutomatic() {
        val primary = encoder("primary")
        val alias = encoder("alias", canonical = "primary", alias = true)
        val next = encoder("next")
        val hardware = HardwareEncoders(listOf(primary, alias, next))
        val backend = listOf(backend("h264", "next"), backend("h264", "alias"), backend("h264", "primary")).joinToString("\n")
        val listed = HardwareEncoders.fromReport(hardware.report()).listedBy(backend)
        assertEquals("next", listed.resolve("h264", ""))
        assertEquals("alias", listed.resolve("h264", "alias"))
        assertEquals(listOf("next", "alias", "primary"), listed.names("h264"))
    }

    @Test fun backendIntersectionMatchesExactTokensAndRemovesSoftwareListings() {
        val hardware = HardwareEncoders(listOf(encoder("vendor"), encoder("vendor.extra"),
            encoder("soft", hardware = false, software = true), encoder("opus.soft", "opus", false, true)))
        val backend = backend("h264", "vendor.extra") + "\n" + backend("h264", "soft") +
            "\n" + backend("opus", "opus.soft") + "\nDisplays:"
        val filtered = hardware.filterBackendReport(backend)
        assertFalse(filtered.contains("'soft'"))
        assertTrue(filtered.contains("Displays:"))
        assertTrue(filtered.contains("'opus.soft'"))
        assertEquals(listOf("vendor.extra"), hardware.listedBy(backend).names("h264"))
        assertEquals("opus.soft", hardware.listedBy(backend).resolve("opus", ""))
        assertEquals("opus.soft", hardware.listedBy(backend).resolve("opus", "opus.soft"))
        assertThrows(IOException::class.java) { hardware.listedBy(backend).resolve("h264", "vendor") }
        assertTrue(hardware.listedBy(backend("h265", "vendor")).names("h264").isEmpty())
    }

    @Test fun backendIntersectionCannotAuthorizeAnUnlistedMimeFromTheSameEncoderName() {
        val shared = encoder("shared").copy(supportedTypes = listOf("video/avc", "audio/opus"))
        val inventory = HardwareEncoders(listOf(shared))
        val videoOnly = inventory.listedBy(backend("h264", "shared"))
        assertEquals("shared", videoOnly.resolve("h264", ""))
        assertThrows(IOException::class.java) { videoOnly.resolve("opus", "shared") }
        val audioOnly = inventory.listedBy(backend("opus", "shared"))
        assertEquals("shared", audioOnly.resolve("opus", ""))
        assertThrows(IOException::class.java) { audioOnly.resolve("h264", "shared") }
    }

    @Test fun softwareAudioAutomaticAndManualAreAcceptedWithoutChangingCodecOrSavedChoices() {
        val hardware = HardwareEncoders(listOf(encoder("video"), encoder("old.software", hardware = false, software = true),
            encoder("opus.software", "opus", false, true), encoder("opus.hardware", "opus")))
        val settings = Settings().apply { audioCodec = "opus" }
        val before = settings.request().toString()
        val automatic = hardware.resolve(settings)
        assertEquals("video", automatic.videoEncoder)
        assertEquals("opus.software", automatic.audioEncoder)
        assertEquals("opus", automatic.audioCodec)
        assertTrue(automatic.audio)
        assertEquals(before, settings.request().toString())
        settings.audioEncoder = "opus.software"
        assertEquals("opus.software", hardware.resolve(settings).audioEncoder)
        settings.videoEncoder = "old.software"
        assertThrows(IOException::class.java) { hardware.resolve(settings) }
        settings.videoEncoder = ""
        settings.audioCodec = "opus"
        settings.audioEncoder = ""
        val resolved = hardware.resolve(settings)
        assertEquals("video", resolved.videoEncoder)
        assertEquals("opus.software", resolved.audioEncoder)
        assertEquals("", settings.videoEncoder)
        assertEquals("", settings.audioEncoder)
        assertTrue(settings.audio)
    }

    @Test fun absentOrWrongMimeAudioFailsWithoutCodecOrEncoderSubstitution() {
        val unsupported = encoder("aac.software", "opus", false, true).copy(supportedTypes = listOf("audio/mp4a-latm"))
        val inventory = HardwareEncoders(listOf(encoder("video"), unsupported))
        val settings = Settings().apply { audioCodec = "opus" }
        val before = settings.request().toString()
        val failure = assertThrows(IOException::class.java) { inventory.resolve(settings) }
        assertTrue(failure.message!!.contains("No compatible opus encoder"))
        assertEquals(before, settings.request().toString())
        settings.audioEncoder = "aac.software"
        assertThrows(IOException::class.java) { inventory.resolve(settings) }
        settings.audioCodec = "aac"
        assertThrows(IllegalArgumentException::class.java) { inventory.resolve(settings) }
    }

    @Test fun audioAutomaticPreservesBackendPriorityAndUsesTheSameSoftwareBitrateRangeAsManual() {
        val inventory = HardwareEncoders(listOf(encoder("video"), encoder("opus.hardware", "opus"),
            encoder("opus.software", "opus", false, true)))
        val listing = backend("h264", "video") + "\n" + backend("opus", "opus.software") +
            "\n" + backend("opus", "opus.hardware")
        val listed = HardwareEncoders.fromReport(inventory.report()).listedBy(listing)
        val settings = Settings().apply { audioCodec = "opus"; audioBitrate = 128_000 }
        val ranges = CodecBitrates(listOf(EncoderBitrate("h264", "video", 100_000, 20_000_000),
            EncoderBitrate("opus", "opus.software", 64_000, 320_000),
            EncoderBitrate("opus", "opus.hardware", 64_000, 512_000)))
        val automatic = listed.resolve(settings, ranges)
        assertEquals("opus.software", automatic.audioEncoder)
        Bitrates.validate(automatic, ranges)
        settings.audioEncoder = "opus.software"
        Bitrates.validate(listed.resolve(settings), ranges)
        settings.audioEncoder = ""; settings.audioBitrate = 192_000
        Bitrates.validate(listed.resolve(settings), ranges)
        val tooLow = CodecBitrates(listOf(EncoderBitrate("opus", "opus.software", 64_000, 192_000),
            EncoderBitrate("opus", "opus.hardware", 64_000, 512_000)))
        val compatible = listed.resolve(settings, tooLow)
        assertEquals("opus.hardware", compatible.audioEncoder)
        Bitrates.validate(compatible, tooLow)
        settings.audioEncoder = "opus.software"
        assertThrows(IllegalArgumentException::class.java) { Bitrates.validate(listed.resolve(settings, tooLow), tooLow) }
    }

    @Test fun automaticAudioSkipsKnownRateAndFormatRejectionsForLaterSameCodecSupport() {
        for ((codec, fixed) in listOf("opus" to 256_000)) {
            val inventory = HardwareEncoders(listOf(encoder("video"), encoder("capped", codec),
                encoder("wrong.format", codec), encoder("unknown", codec), encoder("supported", codec),
                encoder("later.supported", codec)))
            val settings = Settings().apply { audioCodec = codec; audioBitrate = 128_000 }
            val ranges = CodecBitrates(listOf(EncoderBitrate(codec, "capped", 16_000, fixed - 1),
                EncoderBitrate(codec, "wrong.format", 16_000, fixed),
                EncoderBitrate(codec, "supported", 16_000, fixed),
                EncoderBitrate(codec, "later.supported", 16_000, fixed)))
            val resolved = inventory.resolve(settings, ranges) { name ->
                when (name) {
                    "wrong.format" -> false
                    "supported", "later.supported" -> true
                    else -> null
                }
            }
            assertEquals("supported", resolved.audioEncoder)
            assertEquals(codec, resolved.audioCodec)
            assertEquals(fixed, resolved.request().getJSONObject("audio").getInt("bitrate"))
            assertEquals("video", resolved.videoEncoder)
        }
    }

    @Test fun automaticAudioRetainsEqualSupportRankAndUsesHonestUnknownFallback() {
        val inventory = HardwareEncoders(listOf(encoder("video"), encoder("first", "opus"), encoder("second", "opus")))
        val settings = Settings().apply { audioCodec = "opus" }
        val ranges = CodecBitrates(listOf(EncoderBitrate("opus", "second", 16_000, 320_000)))
        assertEquals("first", inventory.resolve(settings) { true }.audioEncoder)
        assertEquals("second", inventory.resolve(settings) { if (it == "first") null else true }.audioEncoder)
        assertEquals("second", inventory.resolve(settings, ranges).audioEncoder)
        assertEquals("first", inventory.resolve(settings).audioEncoder)
        assertThrows(IOException::class.java) { inventory.resolve(settings) { false } }
        assertTrue(settings.audio)
        assertEquals("", settings.audioEncoder)
        assertEquals("opus", settings.audioCodec)
    }

    @Test fun allKnownRateRejectionsAndExplicitAudioChoiceNeverFallback() {
        for ((codec, fixed) in listOf("opus" to 256_000)) {
            val inventory = HardwareEncoders(listOf(encoder("video"), encoder("first", codec),
                encoder("second", codec), encoder("other.codec", codec).copy(supportedTypes = listOf("audio/mp4a-latm"))))
            val settings = Settings().apply { audioCodec = codec }
            val rejected = CodecBitrates(listOf(EncoderBitrate(codec, "first", 16_000, fixed - 1),
                EncoderBitrate(codec, "second", 16_000, fixed - 1)))
            assertThrows(IOException::class.java) { inventory.resolve(settings, rejected) }
            settings.audioEncoder = "first"
            val rangeFailure = assertThrows(IllegalArgumentException::class.java) {
                Bitrates.validate(inventory.resolve(settings, rejected), rejected)
            }
            assertEquals("UNSUPPORTED_CONFIG", SessionOutcome.errorCode(rangeFailure))
            val formatFailure = assertThrows(IllegalArgumentException::class.java) { inventory.resolve(settings) { false } }
            assertEquals("UNSUPPORTED_CONFIG", SessionOutcome.errorCode(formatFailure))
            assertEquals(codec, settings.audioCodec)
            assertEquals("first", settings.audioEncoder)
            assertEquals(fixed, settings.audioBitrate)
            assertTrue(settings.audio)
        }
    }

    @Test fun automaticChecksChosenBitrateAndGeometryNotUnionOrCompatibleFallback() {
        val hardware = HardwareEncoders(listOf(encoder("first"), encoder("second")))
        val settings = Settings().apply { audio = false }
        val resolved = hardware.resolve(settings)
        assertEquals("first", resolved.videoEncoder)
        val ranges = CodecBitrates(listOf(EncoderBitrate("h264", "first", 100_000, 1_000_000),
            EncoderBitrate("h264", "second", 100_000, 20_000_000)))
        assertThrows(IllegalArgumentException::class.java) { Bitrates.validate(resolved, ranges) }
        assertEquals("first", hardware.resolve(settings).videoEncoder)
        val geometry = VideoGeometry(VideoSize(1920, 1080), VideoSize(1920, 1080), 1920, 1920, 60)
        val limits = VideoLimits(16, 1920, 16, 1080, 2, 2, 1.0, 30.0)
        assertThrows(VideoGeometryException::class.java) {
            VideoGeometryValidation.validate(geometry,
                listOf(EncoderGeometryCheck(limits, true, false)), automatic = false)
        }
        assertEquals("", settings.videoEncoder)
        assertEquals(8_000_000, settings.videoBitrate)
        assertEquals(0, settings.maxFps)
    }

    @Test fun rawAudioBypassesEncodingWithoutInventingHardwareAndUnavailableInventoryFailsClosed() {
        val hardware = HardwareEncoders(listOf(encoder("video")))
        val settings = Settings().apply { audioCodec = "raw" }
        assertEquals("raw", settings.audioCodec)
        assertEquals("", hardware.resolve(settings).audioEncoder)
        assertTrue(hardware.names("raw").isEmpty())
        assertThrows(IllegalStateException::class.java) { HardwareEncoders.fromReport("legacy backend report") }
        assertThrows(IOException::class.java) { HardwareEncoders(emptyList()).resolve("h265", "") }
    }
}
