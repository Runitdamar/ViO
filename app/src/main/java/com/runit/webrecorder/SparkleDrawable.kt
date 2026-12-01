package com.runit.webrecorder

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import java.util.Random

/** Fine grain, tiny dots and four-point sparkles laid over a rounded card. Positions are fractions of the card. */
class SparkleDrawable private constructor(
    private val density: Float,
    private val stars: List<Star>,
    private val dots: List<Dot>
) : Drawable() {

    private class Star(val x: Float, val y: Float, val size: Float, val color: Int)
    private class Dot(val x: Float, val y: Float, val size: Float, val color: Int)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grain = Paint().apply {
        shader = BitmapShader(noise, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }
    private val rect = RectF()
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val radius = 26f * density
        rect.set(b)
        canvas.drawRoundRect(rect, radius, radius, grain)
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        for (d in dots) {
            paint.color = d.color
            canvas.drawCircle(b.left + d.x * w, b.top + d.y * h, d.size * density, paint)
        }
        for (s in stars) {
            val cx = b.left + s.x * w
            val cy = b.top + s.y * h
            val r = s.size * density
            // soft halo, then the sparkle itself
            paint.color = (s.color and 0x00FFFFFF) or (0x2E shl 24)
            canvas.drawCircle(cx, cy, r * 1.1f, paint)
            path.reset()
            path.moveTo(cx, cy - r)
            path.quadTo(cx, cy, cx + r, cy)
            path.quadTo(cx, cy, cx, cy + r)
            path.quadTo(cx, cy, cx - r, cy)
            path.quadTo(cx, cy, cx, cy - r)
            path.close()
            paint.color = s.color
            canvas.drawPath(path, paint)
        }
    }

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private const val WHITE = -1

        private val noise: Bitmap by lazy {
            val size = 96
            val r = Random(7)
            val px = IntArray(size * size) {
                val alpha = r.nextInt(11)
                val tone = if (r.nextBoolean()) 0x00FFFFFF else 0
                (alpha shl 24) or tone
            }
            Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
        }

        fun record(density: Float, accent: Int): SparkleDrawable {
            val faint = 0x8CFFFFFF.toInt()
            val lime = (accent and 0x00FFFFFF) or (0xB3 shl 24)
            return SparkleDrawable(
                density,
                listOf(
                    Star(0.955f, 0.17f, 5f, WHITE),
                    Star(0.52f, 0.50f, 4.5f, accent),
                    Star(0.945f, 0.83f, 5f, accent)
                ),
                listOf(
                    Dot(0.12f, 0.53f, 0.9f, faint), Dot(0.15f, 0.50f, 0.7f, faint),
                    Dot(0.33f, 0.47f, 0.8f, faint), Dot(0.64f, 0.16f, 0.7f, faint),
                    Dot(0.92f, 0.24f, 0.9f, lime), Dot(0.91f, 0.34f, 0.7f, faint),
                    Dot(0.27f, 0.16f, 0.6f, lime), Dot(0.38f, 0.93f, 0.8f, lime),
                    Dot(0.71f, 0.98f, 0.7f, faint), Dot(0.46f, 0.96f, 0.6f, faint)
                )
            )
        }

        fun shields(density: Float): SparkleDrawable {
            val soft = 0x99FFFFFF.toInt()
            return SparkleDrawable(
                density,
                listOf(
                    Star(0.09f, 0.92f, 6f, WHITE), Star(0.115f, 0.965f, 4f, WHITE),
                    Star(0.755f, 0.92f, 6f, WHITE), Star(0.78f, 0.965f, 4f, WHITE)
                ),
                listOf(
                    Dot(0.07f, 0.10f, 1.2f, soft), Dot(0.21f, 0.06f, 0.8f, soft),
                    Dot(0.38f, 0.28f, 0.9f, soft), Dot(0.52f, 0.14f, 1.3f, soft),
                    Dot(0.63f, 0.42f, 0.8f, soft), Dot(0.58f, 0.81f, 1.2f, soft),
                    Dot(0.34f, 0.90f, 0.8f, soft), Dot(0.86f, 0.30f, 0.9f, soft),
                    Dot(0.45f, 0.62f, 0.7f, soft), Dot(0.93f, 0.88f, 1.0f, soft)
                )
            )
        }
    }
}
