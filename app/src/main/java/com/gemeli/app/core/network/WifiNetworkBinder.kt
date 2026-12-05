package com.gemeli.app.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import javax.net.SocketFactory

/**
 * Finds the active Wi-Fi Network on Android 9+ so router traffic is routed strictly over Wi-Fi
 * even when mobile data (4G/5G) is enabled simultaneously.
 */
class WifiNetworkBinder(context: Context) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun findActiveWifiNetwork(): Network? {
        @Suppress("DEPRECATION")
        val allNetworks = connectivityManager.allNetworks
        return allNetworks.firstOrNull { network ->
            val caps = connectivityManager.getNetworkCapabilities(network)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }

    fun getWifiSocketFactory(): SocketFactory? {
        return findActiveWifiNetwork()?.socketFactory
    }

    fun bindProcessToWifi(): Boolean {
        val wifiNetwork = findActiveWifiNetwork() ?: return false
        return connectivityManager.bindProcessToNetwork(wifiNetwork)
    }

    fun unbindProcess() {
        connectivityManager.bindProcessToNetwork(null)
    }
}
