package com.runit.webrecorder

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

/** The bottom sheets (new group, move to group) and the dark confirm card. */
object Sheet {

    private const val CREAM = 0xFFF4EFE2.toInt()
    private const val CREAM_SUB = 0xFFCFE3D6.toInt()
    private const val INK = 0xFF0B1A14.toInt()

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    private fun attr(ctx: Context, a: Int): Int = VioTheme.attrColor(ctx, a)

    /** Opens [content] as a panel that slides up from the bottom of the screen. */
    fun open(ctx: Context, content: View): Dialog {
        val d = Dialog(ctx, R.style.VioSheet)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(content)
        val w = d.window
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
            w.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            )
        }
        d.show()
        return d
    }

    /** What every sheet shares: a cream panel with a handle and a serif title. Add your views to it. */
    fun panel(ctx: Context, title: String): LinearLayout {
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.setBackgroundResource(R.drawable.bg_sheet)
        col.setPadding(dp(ctx, 22), dp(ctx, 10), dp(ctx, 22), dp(ctx, 24))

        val handle = View(ctx)
        handle.setBackgroundResource(R.drawable.bg_handle)
        val hp = LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 5))
        hp.gravity = Gravity.CENTER_HORIZONTAL
        col.addView(handle, hp)

        val t = TextView(ctx)
        t.text = title
        t.setTextColor(attr(ctx, R.attr.vioText))
        t.textSize = 30f
        t.includeFontPadding = false
        t.typeface = ResourcesCompat.getFont(ctx, R.font.instrument_serif)
        val tp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        tp.topMargin = dp(ctx, 16)
        col.addView(t, tp)
        return col
    }

    /** Small spaced capitals above a field ("NAME", "COLOUR", "TABS"). */
    fun label(ctx: Context, text: String): TextView {
        val t = TextView(ctx)
        t.text = text
        t.setTextColor(attr(ctx, R.attr.vioSubtext))
        t.textSize = 11f
        t.letterSpacing = 0.12f
        t.typeface = Typeface.create(t.typeface, Typeface.BOLD)
        return t
    }

    /** The big accent pill at the bottom of a sheet. */
    fun primaryButton(ctx: Context, label: String): TextView {
        val b = TextView(ctx)
        b.text = label
        b.gravity = Gravity.CENTER
        b.setBackgroundResource(R.drawable.bg_btn_lime_pill)
        b.setTextColor(attr(ctx, R.attr.vioOnAccent))
        b.textSize = 16f
        b.typeface = Typeface.create(b.typeface, Typeface.BOLD)
        b.isClickable = true
        b.isFocusable = true
        b.elevation = dp(ctx, 3).toFloat()
        return b
    }

    /** A round tick box. [darkSurface] is for dark cards and the ink dialog, where the box is drawn in light colours. */
    fun styleCheck(v: ImageView, on: Boolean, darkSurface: Boolean) {
        v.setBackgroundResource(
            when {
                on && darkSurface -> R.drawable.bg_check_on_acc
                on -> R.drawable.bg_check_on
                darkSurface -> R.drawable.bg_check_off_light
                else -> R.drawable.bg_check_off
            }
        )
        if (on) {
            v.setImageResource(R.drawable.ic_check)
            v.setColorFilter(if (darkSurface) INK else Color.WHITE)
        } else {
            v.setImageDrawable(null)
        }
    }

    /**
     * The dark confirm card. [onOk] gets whether "Don't ask again" was ticked (always false when
     * [askAgainBox] is false).
     */
    fun confirmInk(
        ctx: Context,
        title: String,
        body: String,
        okLabel: String,
        askAgainBox: Boolean,
        onOk: (Boolean) -> Unit
    ) {
        val d = Dialog(ctx, R.style.VioConfirm)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = LinearLayout(ctx)
        card.orientation = LinearLayout.VERTICAL
        card.setBackgroundResource(R.drawable.bg_dialog_ink)
        card.setPadding(dp(ctx, 22), dp(ctx, 26), dp(ctx, 22), dp(ctx, 20))
        card.elevation = dp(ctx, 12).toFloat()

        val t = TextView(ctx)
        t.text = title
        t.setTextColor(CREAM)
        t.textSize = 30f
        t.includeFontPadding = false
        t.typeface = ResourcesCompat.getFont(ctx, R.font.instrument_serif)
        card.addView(t)

        val b = TextView(ctx)
        b.text = body
        b.setTextColor(CREAM_SUB)
        b.textSize = 14.5f
        b.setLineSpacing(0f, 1.2f)
        val bp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        bp.topMargin = dp(ctx, 12)
        card.addView(b, bp)

        var dontAsk = false
        if (askAgainBox) {
            val row = LinearLayout(ctx)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.isClickable = true
            row.isFocusable = true
            val box = ImageView(ctx)
            box.setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
            styleCheck(box, false, true)
            row.addView(box, LinearLayout.LayoutParams(dp(ctx, 22), dp(ctx, 22)))
            val label = TextView(ctx)
            label.text = "Don’t ask again"
            label.setTextColor(CREAM)
            label.textSize = 14f
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginStart = dp(ctx, 12)
            row.addView(label, lp)
            row.setOnClickListener {
                dontAsk = !dontAsk
                styleCheck(box, dontAsk, true)
            }
            val rp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 40))
            rp.topMargin = dp(ctx, 14)
            card.addView(row, rp)
        }

        val buttons = LinearLayout(ctx)
        buttons.orientation = LinearLayout.HORIZONTAL
        buttons.gravity = Gravity.END
        val cancel = TextView(ctx)
        cancel.text = "Cancel"
        cancel.gravity = Gravity.CENTER
        cancel.setTextColor(CREAM)
        cancel.textSize = 14.5f
        cancel.typeface = Typeface.create(cancel.typeface, Typeface.BOLD)
        cancel.setBackgroundResource(R.drawable.bg_btn_outline_light)
        cancel.setPadding(dp(ctx, 22), 0, dp(ctx, 22), 0)
        cancel.isClickable = true
        cancel.setOnClickListener { d.dismiss() }
        buttons.addView(cancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 46)))

        val ok = TextView(ctx)
        ok.text = okLabel
        ok.gravity = Gravity.CENTER
        ok.setTextColor(INK)
        ok.textSize = 14.5f
        ok.typeface = Typeface.create(ok.typeface, Typeface.BOLD)
        ok.setBackgroundResource(R.drawable.bg_btn_lime_pill)
        ok.setPadding(dp(ctx, 22), 0, dp(ctx, 22), 0)
        ok.isClickable = true
        ok.setOnClickListener {
            d.dismiss()
            onOk(dontAsk)
        }
        val op = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 46))
        op.marginStart = dp(ctx, 10)
        buttons.addView(ok, op)

        val bl = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        bl.topMargin = dp(ctx, 24)
        card.addView(buttons, bl)

        val wrap = FrameLayout(ctx)
        wrap.setPadding(dp(ctx, 22), dp(ctx, 16), dp(ctx, 22), dp(ctx, 16))
        wrap.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        d.setContentView(wrap)
        val w = d.window
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.CENTER)
        }
        d.show()
    }
}
