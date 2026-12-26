package com.runit.webrecorder

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * Knows whether the phone has internet and whether it is a metered (mobile data) connection.
 * Downloads use it to wait for the network instead of failing, and to honour "Wi-Fi only".
 */
object NetMonitor {

    @Volatile private var online = true
    @Volatile private var metered = false
    private var started = false

    fun init(ctx: Context) {
        if (started) return
        started = true
        val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        refresh(cm)
        try {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    refresh(cm)
                    DownloadCenter.onNetworkChanged()
                }

                override fun onLost(network: Network) {
                    online = false
                    DownloadCenter.onNetworkChanged()
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    refresh(cm)
                    DownloadCenter.onNetworkChanged()
                }
            })
        } catch (_: Exception) {
            // Without the callback we simply assume the network is there
            online = true
        }
    }

    private fun refresh(cm: ConnectivityManager) {
        try {
            val net = cm.activeNetwork
            val caps = if (net != null) cm.getNetworkCapabilities(net) else null
            online = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            metered = cm.isActiveNetworkMetered
        } catch (_: Exception) {
            online = true
        }
    }

    fun isOnline(): Boolean = online

    /** True when downloads may run right now. */
    fun allowed(): Boolean = online && !(Settings.wifiOnly && metered)

    /** Why downloads are waiting. */
    fun reason(): String = if (!online) "Waiting for network" else "Waiting for Wi-Fi"
}
