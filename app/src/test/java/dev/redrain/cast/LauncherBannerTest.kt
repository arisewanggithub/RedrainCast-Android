package dev.redrain.cast

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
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
class LauncherBannerTest {
    @Test fun tvLauncherUsesVariantBannerWithVisibleDevBadgeOnlyInDebug() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.applicationInfo
        val debugBanner = context.resources.getIdentifier("cast_banner_debug", "drawable", context.packageName)
        if (BuildConfig.DEBUG) {
            assertNotEquals(0, debugBanner)
            assertEquals(debugBanner, info.banner)
        } else {
            assertEquals(0, debugBanner)
            assertEquals(R.drawable.cast_icon, info.icon)
            assertEquals(R.drawable.cast_banner, info.banner)
        }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            .setPackage(context.packageName)
        val activities = context.packageManager.queryIntentActivities(launcher, 0)
        assertEquals(1, activities.size)
        val banner = activities.single().activityInfo.loadBanner(context.packageManager)!!
        val production = context.getDrawable(R.drawable.cast_banner)!!
        for (width in listOf(160, 320)) {
            val rendered = render(banner, width)
            val original = render(production, width)
            var yellow = 0
            var dark = 0
            var white = 0
            for (y in 0 until rendered.height) for (x in 0 until width) {
                val color = rendered.getPixel(x, y)
                assertEquals("Opaque banner at $x,$y", 255, Color.alpha(color))
                val inBadge = x >= width * 224 / 320 && x < width * 304 / 320 &&
                    y >= width * 130 / 320 && y < width * 166 / 320
                if (!BuildConfig.DEBUG || !inBadge) {
                    assertEquals("Production artwork at $x,$y", original.getPixel(x, y), color)
                }
                if (Color.red(color) > 230 && Color.green(color) > 190 && Color.blue(color) < 100) yellow++
                if (Color.red(color) < 50 && Color.green(color) < 50 && Color.blue(color) < 50) dark++
                if (color == Color.WHITE) white++
            }
            assertTrue("Cast glyph retained at $width px", white > width * rendered.height / 20)
            if (BuildConfig.DEBUG) {
                assertTrue("Yellow badge visible at $width px", yellow > width * rendered.height / 40)
                assertTrue("Dark DEV lettering visible at $width px", dark > width * rendered.height / 250)
                // Sample strokes and counters of D, E and V, not just badge-colored pixels.
                for ((x, y) in listOf(232 to 146, 240 to 140, 260 to 140, 260 to 146, 260 to 152, 280 to 152)) {
                    assertEquals("DEV stroke $x,$y at $width px", Color.rgb(22, 22, 22),
                        rendered.getPixel(x * width / 320, y * width / 320))
                }
                for ((x, y) in listOf(240 to 146, 260 to 143, 280 to 140)) {
                    assertEquals("DEV counter $x,$y at $width px", Color.rgb(255, 223, 64),
                        rendered.getPixel(x * width / 320, y * width / 320))
                }
            } else {
                assertEquals(0, yellow)
                assertEquals(0, dark)
            }
        }
    }

    private fun render(drawable: Drawable, width: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, width * 9 / 16, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, bitmap.width, bitmap.height)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }
}
