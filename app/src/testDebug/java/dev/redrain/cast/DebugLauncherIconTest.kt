package dev.redrain.cast

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DebugLauncherIconTest {
    @Test fun launcherResolvesToBadgedAdaptiveIcon() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.applicationInfo
        assertEquals(R.drawable.cast_icon_debug, info.icon)
        val icon = context.getDrawable(info.icon)!!
        assertTrue(icon is AdaptiveIconDrawable)

        for (size in listOf(48, 96)) {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            icon.setBounds(0, 0, size, size)
            icon.draw(Canvas(bitmap))
            var yellow = 0
            var dark = 0
            var white = 0
            for (y in 0 until size) for (x in 0 until size) {
                val color = bitmap.getPixel(x, y)
                if (Color.alpha(color) < 240) continue
                val r = Color.red(color)
                val g = Color.green(color)
                val b = Color.blue(color)
                if (r > 230 && g > 190 && b < 100) yellow++
                if (r < 50 && g < 50 && b < 50) dark++
                if (r > 235 && g > 235 && b > 235) white++
            }
            assertTrue("Badge background missing at $size px", yellow > size * size / 60)
            assertTrue("Badge lettering missing at $size px", dark > size * size / 300)
            assertTrue("Cast branding missing at $size px", white > size * size / 60)
        }
    }
}
