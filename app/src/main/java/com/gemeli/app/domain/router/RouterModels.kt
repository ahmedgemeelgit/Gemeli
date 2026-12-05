package com.gemeli.app.domain.router

data class RouterCapabilities(
    val supportsDualBand: Boolean = false,
    val supportsHideSsid: Boolean = true,
    val supportsMaxClients: Boolean = true,
    val supportsConnectedDevices: Boolean = true,
    val supportsReboot: Boolean = true
)

enum class WifiBand(val label: String) {
    BAND_2_4GHZ("2.4 GHz"),
    BAND_5GHZ("5 GHz")
}

data class WifiBandConfig(
    val band: WifiBand,
    val enabled: Boolean,
    val ssid: String,
    val password: String,
    val isHidden: Boolean,
    val maxClients: Int,
    val maxClientsLimit: Int = 32
)

enum class ConnectionType(val labelAr: String) {
    WIFI_2_4G("2.4G"),
    WIFI_5G("5G"),
    LAN("سلك LAN"),
    UNKNOWN("متصل")
}

data class ConnectedDevice(
    val id: String,
    val name: String,
    val ipAddress: String,
    val macAddress: String,
    val connectionType: ConnectionType,
    val isActive: Boolean = true
)

data class ProbeSnapshot(
    val gatewayIp: String,
    val baseUrl: String,
    val statusCode: Int,
    val headers: Map<String, String>,
    val title: String,
    val bodySnippet: String,
    val hostInfoBody: String? = null,
    val extraProbes: Map<String, String> = emptyMap()
)

data class DetectedRouter(
    val gatewayIp: String,
    val baseUrl: String,
    val modelName: String,
    val manufacturer: String,
    val driverId: String,
    val isFallback: Boolean,
    val probeSnapshot: ProbeSnapshot
)

sealed class RouterResult<out T> {
    data class Success<T>(val data: T) : RouterResult<T>()
    data class Error(
        val userMessageAr: String,
        val technicalDetail: String = ""
    ) : RouterResult<Nothing>()
}
