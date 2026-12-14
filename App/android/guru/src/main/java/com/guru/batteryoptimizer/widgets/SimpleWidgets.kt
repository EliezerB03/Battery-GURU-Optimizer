package com.guru.batteryoptimizer.widgets
import com.guru.batteryoptimizer.R

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.AppCompatTextView
import androidx.appcompat.widget.SeslLinearLayoutCompat
import androidx.appcompat.widget.SeslSeekBar
import androidx.appcompat.widget.TooltipCompat
import androidx.core.widget.TextViewCompat

// ======= Widgets Class =======
fun View.semSetToolTipText(text: CharSequence?) = TooltipCompat.setTooltipText(this, text)

// SeekBarPlus Widget
class SeekBarPlus @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.seekBarStyle
) : SeslSeekBar(context, attrs, defStyleAttr) {
    init {
        val a = context.obtainStyledAttributes(attrs, intArrayOf(android.R.attr.min), 0, 0)
        try { if (a.hasValue(0)) min = a.getInt(0, 0) } finally { a.recycle() }
    }
}

// SectionSeparator Widget
class SectionSeparator @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {
    init {
        TextViewCompat.setTextAppearance(this, R.style.OneUI_Separator)
        val d = resources.displayMetrics.density
        setPaddingRelative((16 * d).toInt(), (16 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
        minHeight = (20 * d).toInt()
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }
}

// Support Groups Behavior
fun View.refreshSupportGroups() {
    if (this !is ViewGroup || this is ListItemView || this is UpdatableWidget) return
    for (i in 0 until childCount) getChildAt(i).refreshSupportGroups()
    if (this !is SeslLinearLayoutCompat) return
    val kids = (0 until childCount).map { getChildAt(it) }
    fun isDivider(v: View) = v.javaClass == View::class.java
    fun shown(v: View) = !isDivider(v) && v.visibility != View.GONE
    val last = kids.indexOfLast(::shown)
    var before = false
    kids.forEachIndexed { i, v ->
        if (isDivider(v)) v.visibility = if (before && i < last) View.VISIBLE else View.GONE
        else if (shown(v)) before = true
    }
    visibility = if (last >= 0) View.VISIBLE else View.GONE
    val p = parent as? ViewGroup ?: return
    val idx = p.indexOfChild(this)
    if (idx > 0) (p.getChildAt(idx - 1) as? SectionSeparator)?.visibility = visibility
}
