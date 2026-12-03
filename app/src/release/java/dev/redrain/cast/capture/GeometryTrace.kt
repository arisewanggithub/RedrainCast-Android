@file:Suppress("UNUSED_PARAMETER")

package dev.redrain.cast.capture

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.display.VirtualDisplay
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout

internal object GeometryTrace {
    val enabled = false
    fun frameLayout(context: Context, role: String): FrameLayout = FrameLayout(context)
    fun textureView(context: Context): TextureView = TextureView(context)
    fun event(owner: Any, name: String, a: Int = 0, b: Int = 0, c: Int = 0, d: Int = 0,
        ptsUs: Long = -1, related: Any? = null, timeNs: Long = 0) = Unit
    fun layout(name: String, texture: TextureView, box: View, aspect: Double, rotation: Int) = Unit
    fun receiverFrame(surface: SurfaceTexture, texture: TextureView, box: View, aspect: Double, rotation: Int) = Unit
    fun senderFrame(owner: Any, width: Int, height: Int, rotation: Int, ptsUs: Long, matrix: FloatArray) = Unit
    fun virtualDisplay(owner: Any, name: String, width: Int, height: Int, display: VirtualDisplay?) = Unit
}
