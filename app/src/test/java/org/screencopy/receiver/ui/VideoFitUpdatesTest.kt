package org.screencopy.receiver.ui

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class VideoFitUpdatesTest {
    private class Parent(context: Context) : FrameLayout(context) {
        var targetWidth = 1080
        var targetHeight = 2283
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(MeasureSpec.makeMeasureSpec(targetWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(targetHeight, MeasureSpec.EXACTLY))
        }
    }

    private class Box(context: Context) : FrameLayout(context) {
        var constrained = false
        override fun measureChildWithMargins(child: View, parentWidthMeasureSpec: Int, widthUsed: Int,
            parentHeightMeasureSpec: Int, heightUsed: Int) {
            if (constrained) child.measure(MeasureSpec.makeMeasureSpec(200, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(300, MeasureSpec.EXACTLY))
            else super.measureChildWithMargins(child, parentWidthMeasureSpec, widthUsed,
                parentHeightMeasureSpec, heightUsed)
        }
    }

    private class Texture(context: Context) : TextureView(context) {
        var measured = mutableListOf<Pair<Int, Int>>()
        var sized: (() -> Unit)? = null
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            measured += measuredWidth to measuredHeight
        }
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            sized?.invoke()
        }
    }

    private class Fixture(private val deferred: Boolean = true) : AutoCloseable {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val outer = Parent(activity)
        val box = Box(activity)
        val texture = Texture(activity)
        var rotation = 0
        var aspect = 1080.0 / 1920
        var fits = 0
        var duringSize: (() -> Unit)? = null
        var afterParentLayout: (() -> Unit)? = null
        var sawOldMeasuredSizeInLayout = false
        val updates = VideoFitUpdates(texture) { fit() }

        init {
            box.addView(texture, FrameLayout.LayoutParams(1080, 1920, Gravity.CENTER))
            outer.addView(box, FrameLayout.LayoutParams(-1, -1))
            texture.sized = {
                if (texture.width == 607 && texture.height == 1080) {
                    sawOldMeasuredSizeInLayout = texture.isInLayout && texture.isAttachedToWindow
                }
                request()
                duringSize?.invoke()
            }
            outer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                request()
                afterParentLayout?.invoke()
            }
            activity.setContentView(outer)
            controller.visible()
            settle()
            assertTrue(texture.isAttachedToWindow)
            assertEquals("android.view.ViewRootImpl", texture.rootView.parent.javaClass.name)
            assertEquals(1080 to 1920, texture.width to texture.height)
        }

        private fun fit() {
            fits++
            VideoPresentation.fit(texture, box, aspect, rotation)
        }

        fun request() { if (deferred) updates.update() else fit() }
        fun turn() {
            rotation = 270
            request()
            assertEquals(607, texture.layoutParams.width)
            outer.targetWidth = 2283
            outer.targetHeight = 1080
            outer.requestLayout()
        }
        fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        override fun close() {
            updates.close()
            controller.pause().stop().destroy()
        }
    }

    @Test fun attachedRootRemeasuresCorrectTargetAfterSizeCallbackInsideSameLayout() {
        Fixture().use { f ->
            f.turn()
            f.settle()
            assertTrue(f.sawOldMeasuredSizeInLayout)
            assertTrue(f.texture.measured.contains(607 to 1080))
            assertEquals(1080 to 1920, f.texture.measured.last())
            assertEquals(1080 to 1920, f.texture.width to f.texture.height)
            assertEquals(270f, f.texture.rotation, 0f)
            val passes = f.texture.measured.size
            f.settle()
            assertEquals(passes, f.texture.measured.size)
        }
    }

    @Test fun legacyInlineFitLosesRemeasureInTheSameAttachedRootScenario() {
        Fixture(deferred = false).use { f ->
            f.turn()
            f.settle()
            assertTrue(f.sawOldMeasuredSizeInLayout)
            assertEquals(1080 to 1920, f.texture.layoutParams.width to f.texture.layoutParams.height)
            assertEquals(607 to 1080, f.texture.width to f.texture.height)
            assertFalse(f.texture.isLayoutRequested)
            f.texture.requestLayout()
            f.settle()
            assertEquals(1080 to 1920, f.texture.width to f.texture.height)
        }
    }

    @Test fun rapidUpdatesDuringLayoutUseLatestAspectRotationAndParentBounds() {
        Fixture().use { f ->
            var changed = false
            f.duringSize = {
                if (!changed && f.sawOldMeasuredSizeInLayout) {
                    changed = true
                    repeat(100) {
                        f.rotation = if (it % 2 == 0) 0 else 90
                        f.aspect = if (it % 2 == 0) 1.0 else 0.75
                        f.request()
                    }
                }
            }
            f.turn()
            f.settle()
            assertTrue(changed)
            assertEquals(1080 to 1440, f.texture.width to f.texture.height)
            assertEquals(90f, f.texture.rotation, 0f)
            val fits = f.fits
            f.settle()
            assertEquals(fits, f.fits)
        }
    }

    @Test fun detachCancelsPendingFitAndReattachRecomputesCurrentState() {
        Fixture().use { f ->
            var detached = false
            f.duringSize = {
                if (!detached && f.sawOldMeasuredSizeInLayout) {
                    detached = true
                    f.box.removeView(f.texture)
                }
            }
            f.turn()
            f.settle()
            assertTrue(detached)
            assertFalse(f.texture.isAttachedToWindow)
            val fits = f.fits
            f.request()
            f.settle()
            assertEquals(fits, f.fits)
            f.rotation = 180
            f.aspect = 1.0
            f.box.addView(f.texture)
            f.settle()
            assertEquals(1080 to 1080, f.texture.width to f.texture.height)
            assertEquals(180f, f.texture.rotation, 0f)
        }
    }

    @Test fun closedPendingWorkDoesNotApplyAnOldFit() {
        Fixture().use { f ->
            var closed = false
            f.duringSize = {
                if (!closed && f.sawOldMeasuredSizeInLayout) {
                    closed = true
                    f.updates.close()
                }
            }
            f.turn()
            f.settle()
            assertTrue(closed)
            assertEquals(607 to 1080, f.texture.layoutParams.width to f.texture.layoutParams.height)
            assertEquals(607 to 1080, f.texture.width to f.texture.height)
        }
    }

    @Test fun cancellingPendingFitAllowsANewImmediateUpdateWithoutOldWork() {
        Fixture().use { f ->
            f.afterParentLayout = { f.updates.cancel() }
            f.turn()
            f.settle()
            assertTrue(f.sawOldMeasuredSizeInLayout)
            assertEquals(607 to 1080, f.texture.width to f.texture.height)
            val fits = f.fits
            f.settle()
            assertEquals(fits, f.fits)
            f.rotation = 180
            f.aspect = 1.0
            f.request()
            assertEquals(1080 to 1080, f.texture.layoutParams.width to f.texture.layoutParams.height)
            assertEquals(180f, f.texture.rotation, 0f)
            f.settle()
            assertEquals(1080 to 1080, f.texture.width to f.texture.height)
        }
    }

    @Test fun constrainedMeasurementDoesNotCauseRetriesOrInfiniteRelayout() {
        Fixture().use { f ->
            f.box.constrained = true
            f.turn()
            f.settle()
            assertEquals(1080 to 1920, f.texture.layoutParams.width to f.texture.layoutParams.height)
            assertEquals(200 to 300, f.texture.width to f.texture.height)
            val passes = f.texture.measured.size
            val fits = f.fits
            f.settle()
            assertEquals(passes, f.texture.measured.size)
            assertEquals(fits, f.fits)
        }
    }
}
