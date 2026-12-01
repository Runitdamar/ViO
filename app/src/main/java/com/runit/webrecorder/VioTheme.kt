package com.runit.webrecorder

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import androidx.core.view.WindowInsetsControllerCompat

/** Light (cream) / dark (emerald) / system, accent colours, app font and text size. */
object VioTheme {

    val ACCENT_NAMES = arrayOf("Lime", "Mint", "Amber", "Sky")

    // What the swatches show: the bright fill colour of each accent (same as res/values/colors.xml)
    val ACCENT_LIGHT = intArrayOf(
        0xFFD5F36B.toInt(), 0xFF7CE0B5.toInt(), 0xFFF2C14E.toInt(), 0xFF8FD3F4.toInt()
    )
    val ACCENT_DARK = ACCENT_LIGHT

    private val ACCENT_STYLES = intArrayOf(
        R.style.VioAccent0, R.style.VioAccent1, R.style.VioAccent2, R.style.VioAccent3
    )
    private val ACCENT_STYLES_DK = intArrayOf(
        R.style.VioAccent0Dk, R.style.VioAccent1Dk, R.style.VioAccent2Dk, R.style.VioAccent3Dk
    )
    private val FONT_STYLES = intArrayOf(R.style.VioFont0, R.style.VioFont1, R.style.VioFont2, R.style.VioFont3)

    val FONT_NAMES = arrayOf("Default", "Serif", "Monospace", "Condensed")
    val THEME_NAMES = arrayOf("Same as phone", "Cream (light)", "Emerald (dark)")
    val TEXT_SCALES = intArrayOf(85, 100, 115, 130)
    val TEXT_SCALE_NAMES = arrayOf("Small", "Default", "Large", "Extra large")

    fun isDark(ctx: Context): Boolean = when (Settings.themeMode) {
        1 -> false
        2 -> true
        else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    /** Puts the chosen theme, accent and font on the activity's theme. Call before the layout is inflated. */
    fun apply(a: Activity) {
        val dark = isDark(a)
        val t = a.theme
        t.applyStyle(if (dark) R.style.VioDark else R.style.VioLight, true)
        val i = Settings.accent.coerceIn(0, ACCENT_STYLES.size - 1)
        t.applyStyle(if (dark) ACCENT_STYLES_DK[i] else ACCENT_STYLES[i], true)
        t.applyStyle(FONT_STYLES[Settings.uiFont.coerceIn(0, FONT_STYLES.size - 1)], true)
        applyFontScale(a)
        val bg = attrColor(a, R.attr.vioBg)
        a.window.setBackgroundDrawable(ColorDrawable(bg))
        a.window.statusBarColor = bg
        a.window.navigationBarColor = attrColor(a, R.attr.vioNavBar)
    }

    /** Status / navigation bar icons: dark on light themes, light on dark ones. Needs the layout to exist. */
    fun applyBars(a: Activity) {
        val dark = isDark(a)
        val c = WindowInsetsControllerCompat(a.window, a.window.decorView)
        c.isAppearanceLightStatusBars = !dark
        c.isAppearanceLightNavigationBars = !dark
    }

    /** The screen width (in dp) that the design was drawn at. */
    private const val DESIGN_WIDTH_DP = 390f

    /**
     * Density that makes a narrower phone show the whole design in proportion (a 360dp phone draws
     * everything at about 92%). Wider screens keep their own density.
     */
    private fun designDensity(): Int {
        val m = Resources.getSystem().displayMetrics
        val shortSideDp = minOf(m.widthPixels, m.heightPixels) * 160f / m.densityDpi
        val factor = (shortSideDp / DESIGN_WIDTH_DP).coerceIn(0.85f, 1f)
        return Math.round(m.densityDpi * factor)
    }

    /**
     * Sets the app's scale and text size (what the phone uses x the size picked in Settings).
     */
    @Suppress("DEPRECATION")
    fun applyFontScale(a: Activity) {
        val res = a.resources
        val cfg = Configuration(res.configuration)
        cfg.fontScale = Resources.getSystem().configuration.fontScale * Settings.uiTextScale / 100f
        cfg.densityDpi = designDensity()
        res.updateConfiguration(cfg, res.displayMetrics)
    }

    fun attrColor(ctx: Context, attr: Int): Int {
        val tv = TypedValue()
        ctx.theme.resolveAttribute(attr, tv, true)
        return tv.data
    }
}
