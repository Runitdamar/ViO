package com.runit.webrecorder

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Tab groups. A group is the name that its tabs share (Tab.group). This remembers how a group
 * looks (its colour) and when it last changed. Normal groups are kept between launches,
 * private ones only while the app is open.
 */
object TabGroups {

    class Swatch(val name: String, val color: Int)

    val SWATCHES: List<Swatch> = listOf(
        Swatch("Lime", 0xFFD5F36B.toInt()),
        Swatch("Mint", 0xFF7FE0B8.toInt()),
        Swatch("Sand", 0xFFF2D48A.toInt()),
        Swatch("Coral", 0xFFFF9E85.toInt()),
        Swatch("Sky", 0xFF8CC8F5.toInt()),
        Swatch("Violet", 0xFFB79CFF.toInt()),
        Swatch("Pink", 0xFFFF9FCB.toInt()),
        Swatch("Cyan", 0xFF6FE3E8.toInt()),
        Swatch("Grey", 0xFFB9C2BD.toInt())
    )

    private class Meta(var color: Int, var updated: Long)

    private lateinit var prefs: SharedPreferences

    // "n:name" for a normal group, "p:name" for a private one
    private val metas = HashMap<String, Meta>()

    fun init(ctx: Context) {
        if (::prefs.isInitialized) return
        prefs = ctx.applicationContext.getSharedPreferences("vio_tabs", Context.MODE_PRIVATE)
        try {
            val o = JSONObject(prefs.getString("groups", "{}") ?: "{}")
            val keys = o.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val m = o.getJSONObject(name)
                val c = m.optInt("c", 0).coerceIn(0, SWATCHES.size - 1)
                metas["n:$name"] = Meta(c, m.optLong("u", 0L))
            }
        } catch (_: Exception) {
        }
    }

    fun key(name: String, priv: Boolean): String = (if (priv) "p:" else "n:") + name

    /** Index into [SWATCHES]. A group nobody has coloured yet gets a steady colour picked from its name. */
    fun colorIndex(name: String, priv: Boolean): Int {
        val m = metas[key(name, priv)]
        if (m != null) return m.color
        return Math.floorMod(name.hashCode(), SWATCHES.size)
    }

    fun color(name: String, priv: Boolean): Int = SWATCHES[colorIndex(name, priv)].color

    fun colorName(name: String, priv: Boolean): String = SWATCHES[colorIndex(name, priv)].name

    /** When the group last changed (0 = never recorded). */
    fun updated(name: String, priv: Boolean): Long = metas[key(name, priv)]?.updated ?: 0L

    /** Gives the group this colour and marks it as just changed. */
    fun set(name: String, priv: Boolean, colorIdx: Int) {
        val c = colorIdx.coerceIn(0, SWATCHES.size - 1)
        val k = key(name, priv)
        val m = metas[k]
        if (m == null) {
            metas[k] = Meta(c, System.currentTimeMillis())
        } else {
            m.color = c
            m.updated = System.currentTimeMillis()
        }
        save()
    }

    /** Marks the group as just changed. */
    fun touch(name: String, priv: Boolean) {
        val k = key(name, priv)
        val m = metas[k]
        if (m == null) {
            metas[k] = Meta(colorIndex(name, priv), System.currentTimeMillis())
        } else {
            m.updated = System.currentTimeMillis()
        }
        save()
    }

    fun rename(old: String, new: String, priv: Boolean) {
        if (old == new) return
        val m = metas.remove(key(old, priv))
        if (m != null) {
            m.updated = System.currentTimeMillis()
            metas[key(new, priv)] = m
        }
        save()
    }

    fun forget(name: String, priv: Boolean) {
        if (metas.remove(key(name, priv)) != null) save()
    }

    /** Drops what is remembered about groups that no longer have any tab. */
    fun keepOnly(liveKeys: Set<String>) {
        val gone = metas.keys.filter { !liveKeys.contains(it) }
        if (gone.isEmpty()) return
        for (k in gone) metas.remove(k)
        save()
    }

    /** A colour that none of [used] has, so new groups next to each other look different. */
    fun nextFreeColor(used: Collection<Int>): Int {
        for (i in SWATCHES.indices) {
            if (!used.contains(i)) return i
        }
        return used.size % SWATCHES.size
    }

    private fun save() {
        if (!::prefs.isInitialized) return
        val o = JSONObject()
        for ((k, m) in metas) {
            if (!k.startsWith("n:")) continue
            val e = JSONObject()
            e.put("c", m.color)
            e.put("u", m.updated)
            o.put(k.substring(2), e)
        }
        prefs.edit().putString("groups", o.toString()).apply()
    }
}
