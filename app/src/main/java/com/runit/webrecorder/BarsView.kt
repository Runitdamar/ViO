package com.runit.webrecorder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** Seven little bars (last 7 days, newest on the right) used on the Shields card. */
class BarsView @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null
) : View(ctx, attrs) {

    private var values = IntArray(7)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun set(v: IntArray) {
        values = if (v.size == 7) v else IntArray(7)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val d = resources.displayMetrics.density
        val barW = 8f * d
        val gap = (w - barW * 7f) / 6f
        val max = (values.maxOrNull() ?: 0).coerceAtLeast(1)
        val base = VioTheme.attrColor(context, R.attr.vioOnAccent)
        for (i in 0 until 7) {
            val frac = if (values[i] <= 0) 0.14f else 0.14f + 0.86f * values[i].toFloat() / max
            val bh = h * frac
            val left = i * (barW + gap)
            rect.set(left, h - bh, left + barW, h)
            paint.color = if (i == 6) base else (base and 0x00FFFFFF) or (0x47 shl 24)
            canvas.drawRoundRect(rect, 3f * d, 3f * d, paint)
        }
    }
}
