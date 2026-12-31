package dev.redrain.cast

import android.content.Context
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.CheckedTextView
import android.widget.FrameLayout
import android.widget.TextView

internal class DropdownLabelAdapter(
    context: Context,
    private val isChecked: ((Int) -> Boolean)? = null,
    private val textDirection: (Int) -> Int = { View.TEXT_DIRECTION_INHERIT },
) : ArrayAdapter<String>(context, 0) {
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        // API 30 DropDownListView forces horizontal scrolling on direct TextView rows.
        val row = convertView as? FrameLayout ?: FrameLayout(context).apply {
            val label = if (isChecked == null) TextView(context) else LayoutInflater.from(context)
                .inflate(android.R.layout.simple_list_item_single_choice, this, false)
            addView(label, FrameLayout.LayoutParams(-1, -2))
            layoutParams = AbsListView.LayoutParams(-1, -2)
        }
        (row.getChildAt(0) as TextView).apply {
            setSingleLine(false)
            maxLines = Int.MAX_VALUE
            ellipsize = null
            setHorizontallyScrolling(false)
            textSize = 16f
            setTextColor(context.getColor(R.color.rc_text))
            gravity = Gravity.CENTER_VERTICAL
            this.textDirection = this@DropdownLabelAdapter.textDirection(position)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minHeight = dp(48)
            text = getItem(position)
            if (this is CheckedTextView) this.isChecked = checkNotNull(this@DropdownLabelAdapter.isChecked)(position)
        }
        return row
    }
}
