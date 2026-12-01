package com.runit.webrecorder

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import androidx.core.graphics.ColorUtils
import android.view.MotionEvent
import android.widget.FrameLayout

/**
 * One tile cut in two by a diagonal slit: "New tab" on the cream side, "Private" on the ink side.
 * The labels and icons are ordinary child views; this view paints the two halves and works out which half was tapped.
 */
class SplitTileView @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null
) : FrameLayout(ctx, attrs) {

    var onNewTab: (() -> Unit)? = null
    var onPrivate: (() -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val radius = 26f * d
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rrect = Path()
    private val leftPath = Path()
    private val rightPath = Path()
    private val poly = Path()
    private val rect = RectF()
    private var inkShader: Shader? = null
    private var creamShader: Shader? = null
    private var pressLeft = true
    private var down = false

    init {
        setWillNotDraw(false)
        isClickable = true
        // No system shadow: it would show through the cut. onDraw paints its own, outside the tile only.
        outlineProvider = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val slit = 2.5f * d
        rect.set(0f, 0f, wf, hf)
        rrect.reset()
        rrect.addRoundRect(rect, radius, radius, Path.Direction.CW)

        poly.reset()
        poly.moveTo(0f, 0f)
        poly.lineTo(0.60f * wf - slit, 0f)
        poly.lineTo(0.44f * wf - slit, hf)
        poly.lineTo(0f, hf)
        poly.close()
        leftPath.reset()
        leftPath.op(rrect, poly, Path.Op.INTERSECT)

        poly.reset()
        poly.moveTo(0.60f * wf + slit, 0f)
        poly.lineTo(wf, 0f)
        poly.lineTo(wf, hf)
        poly.lineTo(0.44f * wf + slit, hf)
        poly.close()
        rightPath.reset()
        rightPath.op(rrect, poly, Path.Op.INTERSECT)

        val surface = VioTheme.attrColor(context, R.attr.vioSurface)
        val shade = ColorUtils.blendARGB(surface, VioTheme.attrColor(context, R.attr.vioBorder), 0.9f)
        creamShader = LinearGradient(0f, 0f, 0f, hf, surface, shade, Shader.TileMode.CLAMP)
        inkShader = LinearGradient(0f, 0f, 0f, hf, 0xFF1C3027.toInt(), 0xFF0A1611.toInt(), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        fill.shader = null
        fill.color = 0x12000000
        canvas.save()
        canvas.clipOutPath(rrect)
        for (i in 1..4) {
            canvas.save()
            canvas.translate(0f, i * 1.5f * d)
            canvas.drawPath(rrect, fill)
            canvas.restore()
        }
        canvas.restore()
        // cream half, then ink half
        fill.color = -1
        fill.shader = creamShader
        canvas.drawPath(leftPath, fill)
        fill.shader = inkShader
        canvas.drawPath(rightPath, fill)
        fill.shader = null
    }

    private fun isLeft(x: Float, y: Float): Boolean {
        val w = width.toFloat()
        val h = height.toFloat().coerceAtLeast(1f)
        val boundary = 0.60f * w - 0.16f * w * (y / h)
        return x < boundary
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressLeft = isLeft(e.x, e.y)
                down = true
                animate().scaleX(0.97f).scaleY(0.97f).setDuration(110).start()
                return true
            }
            MotionEvent.ACTION_UP -> {
                animate().scaleX(1f).scaleY(1f).setDuration(110).start()
                val hit = down && e.x >= 0 && e.y >= 0 && e.x <= width && e.y <= height
                down = false
                if (hit) {
                    performClick()
                    if (pressLeft) onNewTab?.invoke() else onPrivate?.invoke()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                down = false
                animate().scaleX(1f).scaleY(1f).setDuration(110).start()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }
}
