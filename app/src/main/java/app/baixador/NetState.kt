package app.baixador

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

object NetState {

    @Volatile
    var online = true

    @Volatile
    var vpn = false

    @Volatile
    var wifi = false

    @Volatile
    var generation = 0

    private var started = false
    private var lastKey = ""

    private fun manager(ctx: Context): ConnectivityManager =
        ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Synchronized
    fun start(ctx: Context) {
        if (started) return
        started = true
        val cm = manager(ctx)
        refresh(cm)
        try {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    refresh(cm)
                }

                override fun onLost(network: Network) {
                    refresh(cm)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    refresh(cm)
                }
            })
        } catch (e: Throwable) {
            // sem monitoramento em tempo real: o estado é lido sob demanda
        }
    }

    fun refreshNow(ctx: Context) {
        refresh(manager(ctx))
    }

    @Synchronized
    private fun refresh(cm: ConnectivityManager) {
        val net: Network? = try {
            cm.activeNetwork
        } catch (e: Throwable) {
            null
        }
        val caps: NetworkCapabilities? = if (net != null) {
            try {
                cm.getNetworkCapabilities(net)
            } catch (e: Throwable) {
                null
            }
        } else {
            null
        }
        val isOnline = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val isWifi = computeWifi(cm, caps, isVpn)
        online = isOnline
        vpn = isVpn
        wifi = isWifi
        val key = "${net?.toString()}|$isOnline|$isVpn|$isWifi"
        if (key != lastKey) {
            lastKey = key
            generation += 1
        }
    }

    @Suppress("DEPRECATION")
    private fun computeWifi(cm: ConnectivityManager, caps: NetworkCapabilities?, isVpn: Boolean): Boolean {
        if (caps == null) return false
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        ) return true
        if (!isVpn) return false
        return try {
            cm.allNetworks.any { n ->
                val c = cm.getNetworkCapabilities(n) ?: return@any false
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        } catch (e: Throwable) {
            false
        }
    }
}
