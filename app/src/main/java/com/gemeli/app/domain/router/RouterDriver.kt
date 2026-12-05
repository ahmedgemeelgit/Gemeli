package com.gemeli.app.domain.router

import okhttp3.OkHttpClient

/**
 * Strategy interface implemented by every router family driver (Huawei, ZTE, TP-Link, etc.).
 */
interface RouterDriver {
    val id: String
    val displayName: String
    val manufacturer: String
    val capabilities: RouterCapabilities

    fun matches(probe: ProbeSnapshot): Boolean
    fun extractModelName(probe: ProbeSnapshot): String

    suspend fun login(
        baseUrl: String,
        client: OkHttpClient,
        username: String,
        password: String
    ): RouterResult<Unit>

    suspend fun getWifiConfigs(): RouterResult<List<WifiBandConfig>>

    suspend fun updateWifiConfig(config: WifiBandConfig): RouterResult<Unit>

    suspend fun getConnectedDevices(): RouterResult<List<ConnectedDevice>>

    suspend fun setMaxClients(band: WifiBand, maxClients: Int): RouterResult<Unit>

    suspend fun reboot(): RouterResult<Unit>

    suspend fun logout()

    fun getDebugSummary(): String = ""
}
