package com.gemeli.app.data.drivers

import com.gemeli.app.domain.router.ConnectedDevice
import com.gemeli.app.domain.router.ConnectionType
import com.gemeli.app.domain.router.ProbeSnapshot
import com.gemeli.app.domain.router.RouterCapabilities
import com.gemeli.app.domain.router.RouterDriver
import com.gemeli.app.domain.router.RouterResult
import com.gemeli.app.domain.router.WifiBand
import com.gemeli.app.domain.router.WifiBandConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Basic detection & adapter for common TP-Link routers (Archer / TD-W series).
 */
class TpLinkDriver : RouterDriver {

    override val id: String = "tplink_basic"
    override val displayName: String = "TP-Link"
    override val manufacturer: String = "TP-Link"
    override val capabilities = RouterCapabilities(
        supportsDualBand = false,
        supportsHideSsid = true,
        supportsMaxClients = false,
        supportsConnectedDevices = true,
        supportsReboot = true
    )

    private var baseUrl: String = ""
    private var client: OkHttpClient? = null
    private var basicAuthHeader: String = ""
    private val debugLog = mutableListOf<String>()

    override fun getDebugSummary(): String = debugLog.takeLast(16).joinToString("\n")

    override fun matches(probe: ProbeSnapshot): Boolean {
        val combined = "${probe.title}\n${probe.bodySnippet}\n${probe.headers.values.joinToString(" ")}"
        return combined.contains("TP-LINK", ignoreCase = true) ||
            combined.contains("TP-Link", ignoreCase = true) ||
            combined.contains("userRpm", ignoreCase = true)
    }

    override fun extractModelName(probe: ProbeSnapshot): String {
        val match = Regex("(Archer\\s*[\\w-]+|TD-W\\w+|TL-WR\\w+)", RegexOption.IGNORE_CASE)
            .find("${probe.title}\n${probe.bodySnippet}")
        return if (match != null) "TP-Link ${match.value}" else "TP-Link Router"
    }

    override suspend fun login(
        baseUrl: String,
        client: OkHttpClient,
        username: String,
        password: String
    ): RouterResult<Unit> = withContext(Dispatchers.IO) {
        this@TpLinkDriver.baseUrl = baseUrl.trimEnd('/')
        this@TpLinkDriver.client = client
        val token = DriverNetHelper.base64Encode("$username:$password".toByteArray(Charsets.UTF_8))
        basicAuthHeader = "Basic $token"

        val ok = runCatching {
            val req = Request.Builder()
                .url("${this@TpLinkDriver.baseUrl}/userRpm/StatusRpm.htm")
                .header("Authorization", basicAuthHeader)
                .header("Referer", "${this@TpLinkDriver.baseUrl}/")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                logTrace("GET /userRpm/StatusRpm.htm -> HTTP ${resp.code}")
                resp.isSuccessful
            }
        }.getOrDefault(false)

        if (ok) {
            RouterResult.Success(Unit)
        } else {
            RouterResult.Error("راوتر TP-Link ده محتاج تدخله من الصفحة الأصلية أو البيانات غلط")
        }
    }

    override suspend fun getWifiConfigs(): RouterResult<List<WifiBandConfig>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val body = getWithAuth(c, "$baseUrl/userRpm/WlanNetworkRpm.htm")
            ?: return@withContext RouterResult.Error("معرفناش نقرا إعدادات الواي فاي")
        val ssid = Regex("""wlanPara\s*=\s*new Array\([^)]*"([^"]+)"""").find(body)?.groupValues?.getOrNull(1) ?: "TP-Link_WiFi"
        RouterResult.Success(
            listOf(
                WifiBandConfig(
                    band = WifiBand.BAND_2_4GHZ,
                    enabled = true,
                    ssid = ssid,
                    password = "",
                    isHidden = false,
                    maxClients = 16,
                    maxClientsLimit = 32
                )
            )
        )
    }

    override suspend fun updateWifiConfig(config: WifiBandConfig): RouterResult<Unit> {
        return RouterResult.Error("لتعديل راوتر TP-Link بأمان، افتح الصفحة الأصلية من الرئيسية")
    }

    override suspend fun getConnectedDevices(): RouterResult<List<ConnectedDevice>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val body = getWithAuth(c, "$baseUrl/userRpm/AssignedIpAddrListRpm.htm")
            ?: return@withContext RouterResult.Error("معرفناش نجيب الأجهزة المتصلة")

        val macs = Regex("""\b([0-9A-Fa-f]{2}-){5}[0-9A-Fa-f]{2}\b""").findAll(body).map { it.value }.toList()
        val ips = Regex("""\b192\.168\.\d{1,3}\.\d{1,3}\b""").findAll(body).map { it.value }.toList()
        val raw = macs.mapIndexed { idx, mac ->
            ConnectedDevice(
                id = mac,
                name = "جهاز ${idx + 1}",
                ipAddress = ips.getOrElse(idx) { "—" },
                macAddress = mac,
                connectionType = ConnectionType.WIFI_2_4G
            )
        }
        RouterResult.Success(DriverNetHelper.deduplicateDevices(raw))
    }

    override suspend fun setMaxClients(band: WifiBand, maxClients: Int): RouterResult<Unit> {
        return RouterResult.Error("الموديل ده مفيهوش تحديد عدد الأجهزة من هنا")
    }

    override suspend fun reboot(): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val req = Request.Builder()
            .url("$baseUrl/userRpm/SysRebootRpm.htm?Reboot=Reboot")
            .header("Authorization", basicAuthHeader)
            .header("Referer", "$baseUrl/")
            .get()
            .build()

        val code = try {
            c.newCall(req).execute().use { resp ->
                logTrace("GET /userRpm/SysRebootRpm.htm -> HTTP ${resp.code}")
                resp.code
            }
        } catch (e: IOException) {
            logTrace("GET /userRpm/SysRebootRpm.htm -> IOException (rebooting): ${e.message}")
            return@withContext RouterResult.Success(Unit)
        }

        if (code in 200..399) {
            RouterResult.Success(Unit)
        } else {
            RouterResult.Error("الراوتر رفض أمر الريستارت (HTTP $code) — جرب الصفحة الأصلية")
        }
    }

    override suspend fun logout() {
        basicAuthHeader = ""
    }

    private fun logTrace(entry: String) {
        DriverNetHelper.trace("GemeliTpLink", debugLog, entry)
    }

    private fun getWithAuth(c: OkHttpClient, url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", basicAuthHeader)
            .header("Referer", "$baseUrl/")
            .get()
            .build()
        c.newCall(req).execute().use { resp ->
            val body = if (resp.isSuccessful) resp.body?.string() else null
            logTrace("GET ${url.removePrefix(baseUrl)} -> HTTP ${resp.code} (${body?.length ?: 0} chars)")
            body
        }
    }.getOrNull()
}
