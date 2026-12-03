package dev.redrain.cast.capture

import android.content.Context
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout

private class TraversalHooks(private val role: String) {
    private var rootWindowId = 0L
    private var rootMeasureId = -1

    fun begin(view: View, operation: String, a: Int = 0, b: Int = 0, c: Int = 0, d: Int = 0,
        changed: Boolean = false): GeometryTrace.Traversal? {
        val call = GeometryTrace.beginTraversal(view, role, operation, a, b, c, d, changed,
            rootWindowId, rootMeasureId)
        if (call != null && role == "root" && operation == "measure") {
            rootWindowId = call.windowId
            rootMeasureId = call.id
        }
        return call
    }
}

internal class GeometryTraceFrameLayout(context: Context, role: String) : FrameLayout(context) {
    // View constructors can call requestLayout before subclass hooks are initialized.
    private var hooks: TraversalHooks? = null

    init { hooks = TraversalHooks(role) }

    constructor(context: Context) : this(context, "view")

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val call = hooks?.begin(this, "measure", widthMeasureSpec, heightMeasureSpec)
        var completed = false
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            completed = true
        } finally { GeometryTrace.endTraversal(call, this, completed) }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val call = hooks?.begin(this, "layout", left, top, right, bottom, changed)
        var completed = false
        try {
            super.onLayout(changed, left, top, right, bottom)
            completed = true
        } finally { GeometryTrace.endTraversal(call, this, completed) }
    }

    override fun requestLayout() {
        val call = hooks?.begin(this, "request")
        var completed = false
        try {
            super.requestLayout()
            completed = true
        } finally { GeometryTrace.endTraversal(call, this, completed) }
    }
}

internal class GeometryTraceTextureView(context: Context) : TextureView(context) {
    private var hooks: TraversalHooks? = null

    init { hooks = TraversalHooks("texture") }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val call = hooks?.begin(this, "measure", widthMeasureSpec, heightMeasureSpec)
        var completed = false
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            completed = true
        } finally { GeometryTrace.endTraversal(call, this, completed) }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val call = hooks?.begin(this, "layout", left, top, right, bottom, changed)
        var completed = false
        try {
            super.onLayout(changed, left, top, right, bottom)
            completed = true
        } finally { GeometryTrace.endTraversal(call, this, completed) }
    }

    override fun requestLayout() {
        val call = hooks?.begin(this, "request")
        var completed = false
        try {
            super.requestLayout()
            completed = true
        } finally { GeometryTrace.endTraversal(call, this, completed) }
    }
}
