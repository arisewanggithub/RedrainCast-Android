package org.screencopy.receiver.ui

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class VideoLayoutAcknowledgementTest {
    @Test fun preDrawDoesNotAcknowledgeUntilTheLaidOutFrameCommitsAndReturnsToUi() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val view = FrameLayout(controller.get())
            val ui = ArrayDeque<() -> Unit>()
            var acknowledged = false
            VideoLayoutAcknowledgement(view, { true }, {
                assertEquals(200, view.width)
                acknowledged = true
            }, ui::addLast).use {
                view.measure(View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, 200, 100)
                view.viewTreeObserver.dispatchOnPreDraw()
                assertFalse(acknowledged)
                val callbacks = captureCommits(view)
                assertEquals(1, callbacks.size)
                callbacks.single().run()
                assertFalse(acknowledged)
                ui.removeFirst().invoke()
                assertTrue(acknowledged)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun cancellationOrOwnershipLossRejectsAlreadyCapturedCommitCallbacks() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            for (cancel in listOf(false, true)) {
                val view = FrameLayout(controller.get())
                var owns = true
                var acknowledged = false
                val ui = ArrayDeque<() -> Unit>()
                val request = VideoLayoutAcknowledgement(view, { owns }, { acknowledged = true }, ui::addLast)
                view.viewTreeObserver.dispatchOnPreDraw()
                val callbacks = captureCommits(view)
                if (cancel) request.close() else owns = false
                callbacks.single().run()
                ui.removeFirst().invoke()
                assertFalse(acknowledged)
                request.close()
            }
        } finally { controller.pause().stop().destroy() }
    }

    private fun captureCommits(view: View): ArrayList<Runnable> =
        ReflectionHelpers.callInstanceMethod(view.viewTreeObserver, "captureFrameCommitCallbacks")
}
