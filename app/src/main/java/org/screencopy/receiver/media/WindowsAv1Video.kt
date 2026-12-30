package org.screencopy.receiver.media

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import androidx.media3.container.ObuParser
import dev.screencopy.sender.Av1Configuration
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.protocolRequire
import java.io.IOException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object WindowsAv1Video {
    fun decoderAvailable(candidates: List<MediaCodecInfo> =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()): Boolean =
        candidates.any { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals("video/av01", true) } &&
                info.getCapabilitiesForType("video/av01").let { caps ->
                    caps.videoCapabilities != null &&
                        caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8 }
                }
        }

    private inline fun <T> parse(block: () -> T): T = try { block() }
        catch (error: ProtocolException) { throw error }
        catch (error: IOException) { throw ProtocolException("PROTOCOL", "Malformed Windows AV1: ${error.message}") }
        catch (error: IllegalArgumentException) { throw ProtocolException("PROTOCOL", "Malformed Windows AV1: ${error.message}") }
        catch (error: IndexOutOfBoundsException) { throw ProtocolException("PROTOCOL", "Truncated Windows AV1: ${error.message}") }

    private fun units(bytes: ByteArray): List<ObuParser.Obu> = parse {
        Av1Configuration.obus(bytes).also { units ->
            units.forEach { obu ->
                val header = obu.header.duplicate()
                val flags = header.get().toInt() and 255
                protocolRequire(flags and 2 != 0 && obu.type != 8,
                    "Windows AV1 requires sized low-overhead OBUs")
                if (flags and 4 != 0)
                    protocolRequire(header.get().toInt() and 31 == 0,
                        "Windows AV1 spatial layers are unsupported", "UNSUPPORTED_CONFIG")
            }
        }
    }

    private fun sequence(format: VideoFormat): ObuParser.Obu {
        protocolRequire(format.configuration.size == 1 && format.configuration.single().size <= 4096,
            "Windows AV1 requires one transport-safe CSD buffer", "UNSUPPORTED_CONFIG")
        val config = units(format.configuration.single())
        protocolRequire(config.count { it.type == ObuParser.OBU_SEQUENCE_HEADER } == 1 &&
            config.all { it.type in setOf(1, 2, 5, 15) }, "Windows AV1 CSD requires one sequence header and no pictures")
        return config.single { it.type == ObuParser.OBU_SEQUENCE_HEADER }
    }

    fun validateConfiguration(format: VideoFormat) = parse {
        val sequence = sequence(format)
        val header = ObuParser.SequenceHeader.parse(sequence)
        protocolRequire(header != null && header.seqProfile == 0 && !header.highBitdepth &&
            !header.twelveBit && !header.monochrome && header.subsamplingX && header.subsamplingY &&
            header.chromaSamplePosition in 0..2 &&
            (header.transferCharacteristics.toInt() and 255) !in setOf(16, 18) &&
            (header.matrixCoefficients.toInt() and 255) in setOf(1, 2, 5, 6),
            "Windows AV1 requires Profile 0 8-bit 4:2:0 SDR", "UNSUPPORTED_CONFIG")
        val (width, height) = Av1Configuration.dimensions(format.configuration.single())
        protocolRequire(format.width <= width && format.height <= height,
            "Windows AV1 sequence cannot contain the configured raster", "UNSUPPORTED_CONFIG")
    }

    class Admission(format: VideoFormat) {
        private val expected = sequence(format)
        private val reduced = checkNotNull(ObuParser.SequenceHeader.parse(expected)).reducedStillPictureHeader

        fun validate(packet: AccessUnit) {
            val units = units(packet.bytes)
            val sequences = units.filter { it.type == ObuParser.OBU_SEQUENCE_HEADER }
            protocolRequire(sequences.size <= 1 && sequences.all {
                it.header.duplicate() == expected.header.duplicate() &&
                    it.payload.duplicate() == expected.payload.duplicate()
            }, "Unannounced Windows AV1 sequence-header change", "UNSUPPORTED_CONFIG")
            val frames = units.filter { it.type == ObuParser.OBU_FRAME || it.type == ObuParser.OBU_FRAME_HEADER }
            protocolRequire(frames.size == 1 && units.none { it.type == 7 },
                "Windows AV1 requires exactly one displayed frame")
            val frame = frames.single()
            val tiles = units.filter { it.type == 4 }
            protocolRequire(if (frame.type == ObuParser.OBU_FRAME) frame.payload.remaining() > 1 && tiles.isEmpty()
                else frame.payload.hasRemaining() && tiles.isNotEmpty() && tiles.all { it.payload.hasRemaining() },
                "Windows AV1 requires complete unmixed frame/tile data")
            val index = units.indexOf(frame)
            protocolRequire(units.take(index).none { it.type == 4 } &&
                units.drop(index + 1).none { it.type in setOf(1, 2) }, "Misordered Windows AV1 picture")
            val flags = frame.payload.get(frame.payload.position()).toInt() and 255
            protocolRequire(reduced || flags and 0x80 == 0 && flags and 0x10 != 0,
                "Windows AV1 hidden/show-existing frames are unsupported", "UNSUPPORTED_CONFIG")
            val key = reduced || flags and 0x60 == 0
            protocolRequire(packet.keyFrame == key, "Windows AV1 keyframe flag differs from the coded picture")
        }
    }

    fun validateOutput(actual: MediaFormat) {
        protocolRequire(actual.containsKey(MediaFormat.KEY_COLOR_TRANSFER) &&
            actual.getInteger(MediaFormat.KEY_COLOR_TRANSFER) == MediaFormat.COLOR_TRANSFER_SDR_VIDEO &&
            (!actual.containsKey(MediaFormat.KEY_PROFILE) ||
                actual.getInteger(MediaFormat.KEY_PROFILE) == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8) &&
            (!actual.containsKey(MediaFormat.KEY_COLOR_FORMAT) ||
                actual.getInteger(MediaFormat.KEY_COLOR_FORMAT) != MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010),
            "Decoder output does not match Windows AV1 8-bit SDR", "UNSUPPORTED_CONFIG")
    }
}
