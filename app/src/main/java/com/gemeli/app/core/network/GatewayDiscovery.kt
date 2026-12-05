package com.gemeli.app.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address

data class WifiConnectionInfo(
    val isConnectedToWifi: Boolean,
    val gatewayIp: String,
    val localIp: String?,
    val routerProfileKey: String
)

/**
 * Discovers the real default IPv4 gateway of the current Wi-Fi connection (e.g. 192.168.1.1,
 * 192.168.0.1, 10.0.0.1) via ConnectivityManager LinkProperties.
 */
class GatewayDiscovery(
    private val context: Context,
    private val wifiBinder: WifiNetworkBinder
) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun inspectCurrentWifi(): WifiConnectionInfo {
        val wifiNetwork = wifiBinder.findActiveWifiNetwork()
            ?: return WifiConnectionInfo(
                isConnectedToWifi = false,
                gatewayIp = DEFAULT_GATEWAY,
                localIp = null,
                routerProfileKey = "gw_$DEFAULT_GATEWAY"
            )

        val caps = connectivityManager.getNetworkCapabilities(wifiNetwork)
        val hasWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        if (!hasWifi) {
            return WifiConnectionInfo(
                isConnectedToWifi = false,
                gatewayIp = DEFAULT_GATEWAY,
                localIp = null,
                routerProfileKey = "gw_$DEFAULT_GATEWAY"
            )
        }

        val linkProperties = connectivityManager.getLinkProperties(wifiNetwork)
        val defaultGateway = linkProperties?.routes
            ?.firstOrNull { route ->
                route.isDefaultRoute && route.gateway is Inet4Address
            }
            ?.gateway
            ?.hostAddress
            ?.takeIf { PrivateIpGuard.isPrivateLanIp(it) }
            ?: linkProperties?.routes
                ?.firstOrNull { it.gateway is Inet4Address && PrivateIpGuard.isPrivateLanIp(it.gateway?.hostAddress.orEmpty()) }
                ?.gateway
                ?.hostAddress
            ?: DEFAULT_GATEWAY

        val localIp = linkProperties?.linkAddresses
            ?.mapNotNull { it.address as? Inet4Address }
            ?.firstOrNull()
            ?.hostAddress

        // Derive a stable subnet key without requiring location permission for BSSID/SSID
        val subnetPrefix = localIp?.substringBeforeLast('.') ?: defaultGateway.substringBeforeLast('.')
        val profileKey = "lan_${defaultGateway}_$subnetPrefix"

        return WifiConnectionInfo(
            isConnectedToWifi = true,
            gatewayIp = defaultGateway,
            localIp = localIp,
            routerProfileKey = profileKey
        )
    }

    companion object {
        const val DEFAULT_GATEWAY = "192.168.1.1"
    }
}
