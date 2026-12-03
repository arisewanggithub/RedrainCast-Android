package org.screencopy.receiver.ui

import android.os.Handler
import android.os.Looper
import android.view.View
import java.io.Closeable

/** UI-thread owned. Recompute from current state, not the state that queued the fit. */
internal class VideoFitUpdates(private val view: View, private val fit: () -> Unit) :
    View.OnAttachStateChangeListener, Closeable {
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private var closed = false
    private var detached = false

    init { view.addOnAttachStateChangeListener(this) }

    fun update() {
        if (closed || detached) return
        if (!view.isInLayout) {
            cancel()
            fit()
        } else if (pending == null) {
            val action = object : Runnable {
                override fun run() {
                    if (pending !== this) return
                    pending = null
                    if (!closed && view.isAttachedToWindow) update()
                }
            }
            pending = action
            // Params changed inside View.layout can lose their request when layout clears its flags.
            if (!handler.post(action)) pending = null
        }
    }

    fun cancel() {
        pending?.let(handler::removeCallbacks)
        pending = null
    }

    override fun onViewAttachedToWindow(v: View) {
        detached = false
        update()
    }

    override fun onViewDetachedFromWindow(v: View) {
        detached = true
        cancel()
    }

    override fun close() {
        closed = true
        cancel()
        view.removeOnAttachStateChangeListener(this)
    }
}
