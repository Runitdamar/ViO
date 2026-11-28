package com.runit.webrecorder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** A small progress ring (Home "Downloads" card). progress is 0..1. */
class RingView @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null
) : View(ctx, attrs) {

    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val stroke = minOf(w, h) * 5f / 44f
        track.strokeWidth = stroke
        arc.strokeWidth = stroke
        val ink = VioTheme.attrColor(context, R.attr.vioText)
        track.color = (ink and 0x00FFFFFF) or (0x24 shl 24)
        arc.color = VioTheme.attrColor(context, R.attr.vioAccentInk)
        val inset = stroke / 2f + 1f
        rect.set(inset, inset, w - inset, h - inset)
        canvas.drawOval(rect, track)
        if (progress > 0f) canvas.drawArc(rect, -90f, 360f * progress, false, arc)
    }
}
