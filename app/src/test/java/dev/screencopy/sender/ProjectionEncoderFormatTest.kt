package dev.screencopy.sender

import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.content.pm.PackageManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.screencopy.receiver.media.VideoFormat
import org.screencopy.receiver.media.VideoPlayer
import org.mockito.Mockito
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ProjectionEncoderFormatTest {
    private fun audioCapabilities(codec: String): MediaCodecInfo.CodecCapabilities {
        val limits = MediaFormat.createAudioFormat(checkNotNull(HardwareEncoderPolicy.mimeTypes[codec]), 48000, 2).apply {
            setString("sample-rate-ranges", "48000")
            setString("max-channel-count", "2")
            setString("bitrate-range", "64000-320000")
            setString("complexity-range", "0-10")
            setString("feature-bitrate-modes", "VBR,CBR")
        }
        val profiles: Array<MediaCodecInfo.CodecProfileLevel> = if (codec == "aac") arrayOf(MediaCodecInfo.CodecProfileLevel().apply {
            profile = MediaCodecInfo.CodecProfileLevel.AACObjectLC
            level = 0
        }) else emptyArray()
        return MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(limits).setIsEncoder(true).setProfileLevels(profiles).build()
    }

    @Test fun typedAudioOptionsRemainUnchangedWhenExactProbeCannotInspectTheirTypes() {
        for ((codec, option) in listOf(
            "opus" to "complexity:float=1.5",
            "aac" to "bitrate-mode:long=1",
            "aac" to "aac-profile:long=2"
        )) {
            val settings = Settings().apply { video = false; audioCodec = codec; audioOptions = option }
            settings.validate()
            val format = ProjectionCapture.audioEncoderFormat(settings)
            val capabilities = audioCapabilities(codec)
            val encoder = MediaCodecInfoBuilder.newBuilder().setName("typed.options")
                .setIsEncoder(true).setIsSoftwareOnly(true).setCapabilities(capabilities).build()
            assertThrows(ClassCastException::class.java) { capabilities.isFormatSupported(format) }
            val supported = ProjectionInventory.audioFormatSupported(encoder, codec, format)
            assertNull(supported)
            val inventory = HardwareEncoders(listOf(HardwareEncoderDiscovery.metadata(encoder)))
            assertEquals("typed.options", inventory.resolve(settings) { supported }.audioEncoder)
            assertEquals(HardwareEncoderPolicy.mimeTypes[codec], format.getString(MediaFormat.KEY_MIME))
            assertEquals(if (codec == "opus") 256_000 else 320_000, format.getInteger(MediaFormat.KEY_BIT_RATE))
            if (codec == "opus") assertEquals(1.5f, format.getFloat("complexity"), 0f)
            else assertEquals(if (option.startsWith("bitrate-mode")) 1L else 2L,
                format.getLong(option.substringBefore(':')))
        }
    }

    @Test fun exactProbeAndBitrateDiscoveryUseAdvertisedMimeWhileEncoderFormatRemainsCanonical() {
        for ((codec, advertisedType) in listOf("opus" to "AUDIO/OPUS", "aac" to "Audio/MP4A-LATM")) {
            val encoder = Mockito.mock(MediaCodecInfo::class.java)
            val capabilities = audioCapabilities(codec)
            Mockito.`when`(encoder.name).thenReturn("mixed.case")
            Mockito.`when`(encoder.supportedTypes).thenReturn(arrayOf("video/avc", advertisedType))
            Mockito.`when`(encoder.getCapabilitiesForType(advertisedType)).thenReturn(capabilities)
            val format = ProjectionCapture.audioEncoderFormat(Settings().apply { audioCodec = codec })
            assertEquals(true, ProjectionInventory.audioFormatSupported(encoder, codec, format))
            assertEquals(EncoderBitrate(codec, "mixed.case", 64_000, 320_000), CodecBitrateDiscovery.bitrate(codec, encoder))
            assertEquals(HardwareEncoderPolicy.mimeTypes[codec], format.getString(MediaFormat.KEY_MIME))
            Mockito.verify(encoder, Mockito.times(2)).getCapabilitiesForType(advertisedType)
        }
    }

    @Test fun exactProbeDoesNotSwallowClassCastOutsideTypedFormatInspection() {
        val encoder = Mockito.mock(MediaCodecInfo::class.java)
        Mockito.`when`(encoder.supportedTypes).thenReturn(arrayOf("audio/opus"))
        Mockito.`when`(encoder.getCapabilitiesForType("audio/opus")).thenThrow(ClassCastException("unexpected capability query"))
        assertThrows(ClassCastException::class.java) {
            ProjectionInventory.audioFormatSupported(encoder, "opus",
                ProjectionCapture.audioEncoderFormat(Settings().apply { audioCodec = "opus" }))
        }
    }

    @Test fun compressedEncoderAndRequestUseExactCodecRatesDespiteLegacySettingsAndOptions() {
        for ((codec, expected) in listOf("opus" to 256_000, "aac" to 320_000)) {
            for (legacy in listOf(128_000, 192_000, 512_000)) {
                val saved = Settings().saved().apply {
                    getJSONObject("audio").put("codec", codec).put("bitrate", legacy)
                        .put("codecOptions", "bitrate-mode=1")
                }
                val settings = Settings.from(saved)
                val format = ProjectionCapture.audioEncoderFormat(settings)
                assertEquals(expected, format.getInteger(MediaFormat.KEY_BIT_RATE))
                assertEquals(expected, settings.request().getJSONObject("audio").getInt("bitrate"))
                assertEquals(HardwareEncoderPolicy.mimeTypes[codec], format.getString(MediaFormat.KEY_MIME))
                assertEquals(48000, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                assertEquals(2, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                assertEquals(1, format.getInteger(MediaFormat.KEY_BITRATE_MODE))
                if (codec == "aac") assertEquals(MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                    format.getInteger(MediaFormat.KEY_AAC_PROFILE))
            }
        }
    }

    @Test fun audioDisabledSkipsRecordingAndAudioConfigurationAtActualCaptureStartup() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(PackageManager.PERMISSION_DENIED,
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO))
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val sink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        val videoStarted = CountDownLatch(1)
        val audioStarted = AtomicBoolean()
        val unexpectedFailure = AtomicReference<Exception?>()
        ProjectionCapture(context, owner, { unexpectedFailure.set(it) },
            videoStartForTests = { _, _, _ -> videoStarted.countDown() },
            audioStartForTests = { _, _, _ -> audioStarted.set(true) }).use { capture ->
            capture.start(Settings().apply { audio = false }, 1, sink)
            assertTrue(videoStarted.await(3, TimeUnit.SECONDS))
        }
        assertNull(unexpectedFailure.get())
        assertFalse(audioStarted.get())
        Mockito.verifyNoInteractions(sink)
        Mockito.verify(owner, Mockito.never()).mutePlayback(Mockito.any(Settings::class.java) ?: Settings())

        val failure = AtomicReference<Exception?>()
        val failed = CountDownLatch(1)
        ProjectionCapture(context, owner, { failure.set(it); failed.countDown() },
            captureLeaseForTests = { AutoCloseable {} }).use { capture ->
            capture.start(Settings().apply { video = false; audio = true }, 2, sink)
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            assertEquals("AUDIO_FAILED", SessionOutcome.errorCode(checkNotNull(failure.get())))
        }
        Mockito.verifyNoInteractions(sink)
        Mockito.verify(owner, Mockito.never()).mutePlayback(Mockito.any(Settings::class.java) ?: Settings())
    }

    @Test fun videoDefaultsMatchScrcpyWithoutIntroducingACaptureCap() {
        for (codec in listOf("h264", "h265", "av1")) {
            val settings = Settings().apply { videoCodec = codec }
            val format = ProjectionCapture.videoEncoderFormat(settings, VideoSize(1920, 1080))
            assertEquals(HardwareEncoderPolicy.mimeTypes[codec], format.getString(MediaFormat.KEY_MIME))
            assertEquals(1920, format.getInteger(MediaFormat.KEY_WIDTH))
            assertEquals(1080, format.getInteger(MediaFormat.KEY_HEIGHT))
            assertEquals(8_000_000, format.getInteger(MediaFormat.KEY_BIT_RATE))
            assertEquals(60, format.getInteger(MediaFormat.KEY_FRAME_RATE))
            assertFalse(format.containsKey(MediaFormat.KEY_MAX_FPS_TO_ENCODER))
            assertEquals(10, format.getInteger(MediaFormat.KEY_I_FRAME_INTERVAL))
            assertEquals(100_000L, format.getLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER))
            assertEquals(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                format.getInteger(MediaFormat.KEY_COLOR_FORMAT))
            assertEquals(MediaFormat.COLOR_RANGE_LIMITED, format.getInteger(MediaFormat.KEY_COLOR_RANGE))
            assertEquals(0, format.getInteger(MediaFormat.KEY_PRIORITY))
            assertEquals(1, format.getInteger(MediaFormat.KEY_LATENCY))
            assertEquals(0, format.getInteger(MediaFormat.KEY_MAX_B_FRAMES))
        }
    }

    @Test fun selectedCapsConfigureMatchingEncoderRateAndSeparateCaptureCeiling() {
        for (fps in listOf(15, 24, 25, 30, 47, 48, 50, 60, 90, 120, 240)) {
            val settings = Settings().apply { maxFps = fps; videoOptions = "i-frame-interval=2,bitrate-mode=1" }
            settings.validate()
            val format = ProjectionCapture.videoEncoderFormat(settings, VideoSize(640, 360))
            assertEquals(fps, format.getInteger(MediaFormat.KEY_FRAME_RATE))
            assertEquals(fps.toFloat(), format.getFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER), 0f)
            assertEquals(2, format.getInteger(MediaFormat.KEY_I_FRAME_INTERVAL))
            assertEquals(1, format.getInteger(MediaFormat.KEY_BITRATE_MODE))
        }
    }

    @Test fun uncappedReceiverFormatOmitsUnknownFrameRateButCappedFormatKeepsIt() {
        for (fps in listOf(0, 15, 60, 120, 240)) {
            val format = VideoPlayer.mediaFormat(VideoFormat("video/avc", 640, 360, emptyList(), fps))
            assertEquals(fps > 0, format.containsKey(MediaFormat.KEY_FRAME_RATE))
            if (fps > 0) assertEquals(fps, format.getInteger(MediaFormat.KEY_FRAME_RATE))
        }
        for (fps in listOf(-1, 241)) assertThrows(IllegalArgumentException::class.java) {
            VideoPlayer.mediaFormat(VideoFormat("video/avc", 640, 360, emptyList(), fps))
        }
    }
}
