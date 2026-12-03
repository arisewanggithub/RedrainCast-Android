@file:Suppress("UNUSED_PARAMETER")

package dev.redrain.cast.capture

import android.content.Context
import dev.screencopy.sender.CaptureDisplay
import dev.screencopy.sender.Settings
import dev.screencopy.sender.VideoSize

/** No control, storage, executor or readback implementation is linked into release builds. */
internal object PrivateProjectionCapture {
    class Request
    fun attach(owner: Any) {}
    fun detach(owner: Any) {}
    fun claim(owner: Any): Request? = null
    fun snapshot(request: Request, context: Context, source: CaptureDisplay, settings: Settings,
        output: VideoSize, timeNs: Long, matrix: FloatArray, coordinates: FloatArray,
        viewport: IntArray, drawInput: () -> Unit) {}
}
