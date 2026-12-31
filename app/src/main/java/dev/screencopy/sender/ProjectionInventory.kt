package dev.screencopy.sender

import android.content.Context
import android.hardware.display.DisplayManager
import android.graphics.Point
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Display
import java.io.IOException

internal class DisplayRotationChangingException :
    IOException("Capture display rotation is changing. Retry after the display settles.")

object ProjectionInventory {
    data class Snapshot(val capabilities: String, val ready: Boolean = true, val generation: Long = 0)

    internal fun displays(context: Context): DisplayInventory {
        val display = checkNotNull(context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)) {
            "Default display is unavailable"
        }
        // Service/application WindowMetrics can retain the Activity's previous rotation.
        val size = Point()
        repeat(3) {
            val rotation = display.rotation
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            if (display.rotation == rotation)
                return DisplayInventory(listOf(CaptureDisplay(Display.DEFAULT_DISPLAY, display.name,
                    size.x, size.y, rotation, 1)))
        }
        throw DisplayRotationChangingException()
    }

    fun read(context: Context): Snapshot {
        val encoders = HardwareEncoderDiscovery.read()
        val listing = HardwareEncoderPolicy.mimeTypes.keys.flatMap { codec ->
            val track = if (HardwareEncoderPolicy.requiresHardware(codec)) "video" else "audio"
            encoders.names(codec).map { "--$track-codec=$codec --$track-encoder='$it'" }
        }.joinToString("\n")
        return Snapshot(listOf(listing, encoders.report(), CodecBitrateDiscovery.read().report(), displays(context).report()).joinToString("\n"))
    }

    fun validate(context: Context, settings: Settings, natural: Boolean = true): Settings {
        require(natural) { "UNSUPPORTED_CONFIG: fixed-natural capture is required" }
        settings.validate()
        val ranges = CodecBitrateDiscovery.read()
        val audioFormat = if (settings.audio && settings.audioCodec != "raw")
            ProjectionCapture.audioEncoderFormat(settings) else null
        val audioEncoders = if (audioFormat != null) HardwareEncoderDiscovery.codecs(settings.audioCodec) else emptyList()
        val resolved = HardwareEncoderDiscovery.read().resolve(settings, ranges) { name ->
            val encoder = audioEncoders.firstOrNull { it.name == name }
            if (encoder == null) {
                android.util.Log.w("ScreenCopyShell", "Audio capability metadata unavailable: $name")
                null
            } else audioFormatSupported(encoder, settings.audioCodec, checkNotNull(audioFormat))
        }
        Bitrates.validate(resolved, ranges)
        if (resolved.video) {
            check(resolved.displayId == Display.DEFAULT_DISPLAY) {
                "UNSUPPORTED_CONFIG: MediaProjection captures the default display only. Choose Main screen."
            }
            val inventory = displays(context)
            inventory.validate(resolved)
            VideoEncoderPreflight.validate(resolved, inventory)
        }
        return resolved
    }

    internal fun audioFormatSupported(encoder: MediaCodecInfo, codec: String, format: MediaFormat): Boolean? = try {
        val advertisedType = checkNotNull(HardwareEncoderPolicy.advertisedType(codec, encoder.supportedTypes.asIterable()))
        val capabilities = encoder.getCapabilitiesForType(advertisedType)
        try {
            capabilities.isFormatSupported(format)
        } catch (error: ClassCastException) {
            android.util.Log.w("ScreenCopyShell", "Audio configuration metadata cannot inspect typed options: ${encoder.name}", error)
            null
        }
    } catch (error: IllegalArgumentException) {
        android.util.Log.w("ScreenCopyShell", "Audio configuration metadata query rejected: ${encoder.name}", error)
        null
    } catch (error: IllegalStateException) {
        android.util.Log.w("ScreenCopyShell", "Audio configuration metadata query failed: ${encoder.name}", error)
        null
    }
}
