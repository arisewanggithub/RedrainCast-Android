package dev.screencopy.sender

import android.util.Log
import android.media.MediaCodecInfo

/** Called inside the verified shell/root UserService, not inferred from ordinary app UID. */
internal object CodecBitrateDiscovery {
    fun read(): CodecBitrates {
        val result = mutableListOf<EncoderBitrate>()
        for (codec in HardwareEncoderPolicy.mimeTypes.keys) {
            for (encoder in HardwareEncoderDiscovery.codecs(codec)) {
                result.add(bitrate(codec, encoder))
            }
        }
        check(result.size <= 256) { "Encoder bitrate enumeration exceeds limit" }
        return CodecBitrates(result)
    }

    internal fun bitrate(codec: String, encoder: MediaCodecInfo): EncoderBitrate = try {
        val advertisedType = checkNotNull(HardwareEncoderPolicy.advertisedType(codec, encoder.supportedTypes.asIterable()))
        val capabilities = encoder.getCapabilitiesForType(advertisedType)
        val range = if (HardwareEncoderPolicy.requiresHardware(codec)) capabilities.videoCapabilities?.bitrateRange
            else capabilities.audioCapabilities?.bitrateRange
        if (range == null) EncoderBitrate(codec, encoder.name, null, null, "not published")
        else EncoderBitrate(codec, encoder.name, range.lower, range.upper)
    } catch (error: IllegalArgumentException) {
        Log.w("ScreenCopyShell", "Encoder bitrate metadata unavailable: ${encoder.name}", error)
        EncoderBitrate(codec, encoder.name, null, null, "capability query rejected")
    } catch (error: IllegalStateException) {
        Log.w("ScreenCopyShell", "Encoder bitrate metadata unavailable: ${encoder.name}", error)
        EncoderBitrate(codec, encoder.name, null, null, "capability query failed")
    }
}
