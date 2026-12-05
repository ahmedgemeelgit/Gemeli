package com.gemeli.app.data.drivers

import com.gemeli.app.domain.router.ConnectedDevice
import com.gemeli.app.domain.router.ConnectionType
import com.gemeli.app.domain.router.ProbeSnapshot
import com.gemeli.app.domain.router.RouterCapabilities
import com.gemeli.app.domain.router.RouterDriver
import com.gemeli.app.domain.router.RouterResult
import com.gemeli.app.domain.router.WifiBand
import com.gemeli.app.domain.router.WifiBandConfig
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient

/**
 * In-memory simulator mimicking Huawei DN8245V-56 so the user can preview and interact
 * with every screen of Gemeli immediately without needing a live router connection.
 */
class DemoPreviewDriver : RouterDriver {

    override val id: String = DEMO_DRIVER_ID
    override val displayName: String = "Huawei DN8245V-56 (وضع معاينة)"
    override val manufacturer: String = "Huawei"
    override val capabilities = RouterCapabilities(
        supportsDualBand = true,
        supportsHideSsid = true,
        supportsMaxClients = true,
        supportsConnectedDevices = true,
        supportsReboot = true
    )

    private val wifiConfigs = mutableMapOf(
        WifiBand.BAND_2_4GHZ to WifiBandConfig(
            band = WifiBand.BAND_2_4GHZ,
            enabled = true,
            ssid = "Gemeli_Home",
            password = "Gemeli@2026",
            isHidden = false,
            maxClients = 10,
            maxClientsLimit = 32
        ),
        WifiBand.BAND_5GHZ to WifiBandConfig(
            band = WifiBand.BAND_5GHZ,
            enabled = true,
            ssid = "Gemeli_Home_5G",
            password = "Gemeli@5G2026",
            isHidden = false,
            maxClients = 10,
            maxClientsLimit = 32
        )
    )

    private val demoDevices = listOf(
        ConnectedDevice("1", "موبايلي (Galaxy S24)", "192.168.1.4", "A4:50:46:1B:92:10", ConnectionType.WIFI_5G),
        ConnectedDevice("2", "لابتوب الشغل", "192.168.1.7", "3C:22:FB:84:11:0A", ConnectionType.WIFI_5G),
        ConnectedDevice("3", "تلفزيون الصالة (Smart TV)", "192.168.1.12", "78:C5:E5:20:4B:88", ConnectionType.WIFI_2_4G),
        ConnectedDevice("4", "iPhone أخويا", "192.168.1.15", "F0:99:B6:61:33:C2", ConnectionType.WIFI_2_4G),
        ConnectedDevice("5", "PlayStation 5", "192.168.1.20", "00:D9:D1:7A:55:E1", ConnectionType.LAN)
    )

    override fun matches(probe: ProbeSnapshot): Boolean = false
    override fun extractModelName(probe: ProbeSnapshot): String = "Huawei DN8245V-56"

    override suspend fun login(
        baseUrl: String,
        client: OkHttpClient,
        username: String,
        password: String
    ): RouterResult<Unit> {
        delay(250)
        return RouterResult.Success(Unit)
    }

    override suspend fun getWifiConfigs(): RouterResult<List<WifiBandConfig>> {
        delay(200)
        return RouterResult.Success(
            listOfNotNull(
                wifiConfigs[WifiBand.BAND_2_4GHZ],
                wifiConfigs[WifiBand.BAND_5GHZ]
            )
        )
    }

    override suspend fun updateWifiConfig(config: WifiBandConfig): RouterResult<Unit> {
        delay(250)
        wifiConfigs[config.band] = config
        return RouterResult.Success(Unit)
    }

    override suspend fun getConnectedDevices(): RouterResult<List<ConnectedDevice>> {
        delay(200)
        return RouterResult.Success(demoDevices)
    }

    override suspend fun setMaxClients(band: WifiBand, maxClients: Int): RouterResult<Unit> {
        delay(200)
        val current = wifiConfigs[band] ?: wifiConfigs[WifiBand.BAND_2_4GHZ]
        if (current != null) {
            wifiConfigs[current.band] = current.copy(maxClients = maxClients)
        }
        return RouterResult.Success(Unit)
    }

    override suspend fun reboot(): RouterResult<Unit> {
        delay(300)
        return RouterResult.Success(Unit)
    }

    override suspend fun logout() = Unit

    companion object {
        const val DEMO_DRIVER_ID = "demo_preview"
    }
}
