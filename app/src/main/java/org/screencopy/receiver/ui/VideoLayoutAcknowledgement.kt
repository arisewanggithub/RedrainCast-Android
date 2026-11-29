package org.screencopy.receiver.ui

import android.view.View
import android.view.ViewTreeObserver

/** Main-thread-owned layout request; commit callbacks return to that thread before acknowledging. */
internal class VideoLayoutAcknowledgement(
    private val view: View,
    private val owns: () -> Boolean,
    private val applied: () -> Unit,
    private val postUi: (() -> Unit) -> Unit
) : AutoCloseable {
    private val observer = view.viewTreeObserver
    private var active = true
    private val committed = Runnable {
        postUi { if (active && owns()) { close(); applied() } }
    }
    private val listener: ViewTreeObserver.OnPreDrawListener = ViewTreeObserver.OnPreDrawListener {
        val live = liveObserver()
        live.removeOnPreDrawListener(listener)
        if (active && owns()) live.registerFrameCommitCallback(committed) else close()
        true
    }

    init {
        observer.addOnPreDrawListener(listener)
        view.invalidate()
    }

    private fun liveObserver() = if (observer.isAlive) observer else view.viewTreeObserver

    override fun close() {
        if (!active) return
        active = false
        val live = liveObserver()
        live.removeOnPreDrawListener(listener)
        live.unregisterFrameCommitCallback(committed)
    }
}
