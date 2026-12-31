package org.screencopy.receiver.media

import android.media.MediaCodecInfo
import android.media.MediaFormat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.screencopy.receiver.protocol.Configuration
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.Request
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
@ConscryptMode(ConscryptMode.Mode.OFF)
class WindowsAv1VideoTest {
    // Same Media3 sequence vector as AdditionalCodecsTest (854x480).
    private val sequence = "0a0e00000024c6abdf3efe2404040410".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun selected() = Request("av1", "raw", 60, "", audioLedPresentation = true,
        estimatedAudioLed = true, windowsEstimatedAudioLed = true)
    private fun config(bytes: ByteArray = sequence, width: Int = 854) =
        JSONObject().put("codec", "av1").put("width", width).put("height", 480)
            .put("csd", JSONArray().put(Base64.getEncoder().encodeToString(bytes)))
    private fun format() = Configuration.video(config(), selected())
    private fun frame(flags: Int = 0x10) = byteArrayOf(0x32, 2, flags.toByte(), 0)

    @Test fun configurationPinsMain8SdrWithoutChangingOrdinaryAv1() {
        val format = format()
        assertTrue(format.windowsAv1Sdr)
        val media = VideoPlayer.mediaFormat(format)
        assertEquals(MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8, media.getInteger(MediaFormat.KEY_PROFILE))
        val ordinary = Configuration.video(config(), selected().copy(windowsEstimatedAudioLed = false))
        assertFalse(ordinary.windowsAv1Sdr)
        assertFalse(VideoPlayer.mediaFormat(ordinary).containsKey(MediaFormat.KEY_PROFILE))
        for (bad in listOf(sequence.copyOf(5), sequence + sequence, sequence + frame(),
            sequence.copyOf().apply { this[2] = (this[2].toInt() or 0x20).toByte() })) {
            assertThrows(ProtocolException::class.java) { Configuration.video(config(bad), selected()) }
        }
        assertThrows(ProtocolException::class.java) { Configuration.video(config(width = 856), selected()) }
    }

    @Test fun ordinaryPicturesRejectChangedHeadersHiddenFramesMissingTilesAndFalseKeys() {
        val admission = WindowsAv1Video.Admission(format())
        admission.validate(AccessUnit(1_000_000, sequence + frame(), true))
        admission.validate(AccessUnit(1_016_667, frame(0x30)))
        admission.validate(AccessUnit(1_033_334, byteArrayOf(0x1a, 1, 0x30, 0x22, 1, 1)))
        for ((bytes, key) in listOf(
            frame(0x80) to false, frame(0) to true, frame() to false,
            byteArrayOf(0x32, 1, 0x10) to true,
            byteArrayOf(0x1a, 1, 0x10) to true,
            (frame() + byteArrayOf(0x22, 1, 1)) to true,
            (frame() + sequence) to true, (frame() + frame()) to true,
            (sequence + sequence + frame()) to true,
            (sequence.copyOf().apply { this[lastIndex] = 0x11 } + frame()) to true
        )) assertThrows(ProtocolException::class.java) {
            admission.validate(AccessUnit(2_000_000, bytes, key))
        }
    }

    @Test fun selectedConfigurationRejectsTenBitAndHdrEvenWithoutVideoColorEnvelope() {
        fun reducedSequence(tenBit: Boolean = false, transfer: Int = 1): ByteArray {
            val bits = StringBuilder()
            fun put(value: Int, count: Int) { bits.append(value.toString(2).padStart(count, '0')) }
            put(0, 3); put(1, 1); put(1, 1); put(0, 5)
            put(3, 4); put(3, 4); put(15, 4); put(15, 4)
            put(0, 6)
            put(if (tenBit) 1 else 0, 1); put(0, 1); put(1, 1)
            put(1, 8); put(transfer, 8); put(1, 8)
            put(0, 1); put(0, 2); put(0, 1); put(0, 1); put(1, 1)
            while (bits.length % 8 != 0) bits.append('0')
            val payload = bits.toString().chunked(8).map { it.toInt(2).toByte() }.toByteArray()
            return byteArrayOf(0x0a, payload.size.toByte()) + payload
        }
        fun parse(bytes: ByteArray) = Configuration.video(config(bytes, 16).put("height", 16), selected())
        assertTrue(parse(reducedSequence()).windowsAv1Sdr)
        for (bytes in listOf(reducedSequence(tenBit = true), reducedSequence(transfer = 16),
            reducedSequence(transfer = 18))) {
            assertEquals("UNSUPPORTED_CONFIG", assertThrows(ProtocolException::class.java) { parse(bytes) }.code)
        }
    }

    @Test fun invalidOrdinaryPictureNeverReachesDecoderInput() {
        val inputs = AtomicInteger()
        val failed = CountDownLatch(1)
        val code = AtomicReference<String>()
        val decoder = object : VideoDecoder {
            override val description = "AV1 admission fixture"
            override fun dequeueInput() = 0
            override fun input(index: Int): java.nio.ByteBuffer {
                inputs.incrementAndGet()
                return java.nio.ByteBuffer.allocate(32)
            }
            override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) = Unit
            override fun dequeueOutput(): VideoOutput? = null
            override fun releaseOutput(index: Int, renderAtNs: Long?) = Unit
            override fun close() = Unit
        }
        VideoPlayer(format(), PlaybackClock(), { value, _ -> code.set(value); failed.countDown() }, decoder).use {
            it.start()
            it.offer(AccessUnit(1_000_000, frame(0x80), true))
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            assertEquals("UNSUPPORTED_CONFIG", code.get())
            assertEquals(0, inputs.get())
        }
    }

    @Test fun decoderCapabilityAndOutputCannotBorrowMain10OrHdr() {
        fun decoder(profile: Int, encoder: Boolean = false): MediaCodecInfo {
            val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(MediaFormat().apply { setString(MediaFormat.KEY_MIME, "video/av01") })
                .setProfileLevels(arrayOf(MediaCodecInfo.CodecProfileLevel().apply {
                    this.profile = profile
                    level = MediaCodecInfo.CodecProfileLevel.AV1Level31
                }))
                .setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)).build()
            return MediaCodecInfoBuilder.newBuilder().setName("fixture.av1").setIsEncoder(encoder)
                .setCapabilities(caps).build()
        }
        val main8 = MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8
        val main10 = MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10
        assertTrue(WindowsAv1Video.decoderAvailable(listOf(decoder(main8))))
        assertFalse(WindowsAv1Video.decoderAvailable(listOf(decoder(main10), decoder(main8, true))))
        assertFalse(WindowsAv1Video.decoderAvailable(emptyList()))
        assertThrows(ProtocolException::class.java) { WindowsAv1Video.validateOutput(MediaFormat()) }
        val output = MediaFormat().apply {
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_PROFILE, main8)
        }
        WindowsAv1Video.validateOutput(output)
        for (transfer in listOf(MediaFormat.COLOR_TRANSFER_ST2084, MediaFormat.COLOR_TRANSFER_HLG)) {
            output.setInteger(MediaFormat.KEY_COLOR_TRANSFER, transfer)
            assertThrows(ProtocolException::class.java) { WindowsAv1Video.validateOutput(output) }
        }
        output.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        output.setInteger(MediaFormat.KEY_PROFILE, main10)
        assertThrows(ProtocolException::class.java) { WindowsAv1Video.validateOutput(output) }
    }
}
