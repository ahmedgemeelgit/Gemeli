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
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Native driver for older ZTE routers (ZXHN H168N v3.1, ZXHN H108N) using getpage.gch.
 */
class ZteLegacyDriver : RouterDriver {

    override val id: String = "zte_legacy"
    override val displayName: String = "ZTE Legacy (H168N v3.1 / H108N)"
    override val manufacturer: String = "ZTE"
    override val capabilities = RouterCapabilities(
        supportsDualBand = false,
        supportsHideSsid = true,
        supportsMaxClients = true,
        supportsConnectedDevices = true,
        supportsReboot = true
    )

    private var baseUrl: String = ""
    private var client: OkHttpClient? = null
    private var lastUsername: String = ""
    private var lastPassword: String = ""
    private val debugLog = mutableListOf<String>()

    override fun getDebugSummary(): String = debugLog.takeLast(16).joinToString("\n")

    override fun matches(probe: ProbeSnapshot): Boolean {
        val gch = probe.extraProbes["/getpage.gch"].orEmpty()
        val combined = "${probe.title}\n${probe.bodySnippet}\n$gch"
        if (combined.contains("DN8245", ignoreCase = true) ||
            combined.contains("Huawei", ignoreCase = true) ||
            combined.contains("EchoLife", ignoreCase = true)
        ) {
            return false
        }
        val hasGchMarkers = gch.contains("getpage.gch", ignoreCase = true) ||
            gch.contains("Frm_Logintoken", ignoreCase = true) ||
            gch.contains("ZXHN", ignoreCase = true)
        return hasGchMarkers ||
            combined.contains("H108N", ignoreCase = true) ||
            combined.contains("H168N", ignoreCase = true) ||
            combined.contains("getpage.gch", ignoreCase = true)
    }

    override fun extractModelName(probe: ProbeSnapshot): String {
        val combined = "${probe.title}\n${probe.bodySnippet}\n${probe.extraProbes.values.joinToString("\n")}"
        val match = Regex("(ZXHN\\s*H108N|ZXHN\\s*H168N|H108N|H168N)", RegexOption.IGNORE_CASE).find(combined)
        return if (match != null) "ZTE ${match.value.uppercase()}" else "ZTE H-Series"
    }

    override suspend fun login(
        baseUrl: String,
        client: OkHttpClient,
        username: String,
        password: String
    ): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val rootFetch = fetchPage(client, "${baseUrl.trimEnd('/')}/")
            ?: return@withContext RouterResult.Error(
                "مش قادرين نوصل لصفحة تسجيل دخول الراوتر",
                technicalDetail = LOGIN_PAGE_UNREACHABLE
            )
        val resolvedBase = rootFetch.finalBaseUrl
        this@ZteLegacyDriver.baseUrl = resolvedBase
        this@ZteLegacyDriver.client = client
        val token = extractLoginToken(rootFetch.body)

        val form = FormBody.Builder()
            .add("Username", username)
            .add("Password", password)
            .add("action", "login")
            .apply { if (token.isNotBlank()) add("Frm_Logintoken", token) }
            .build()

        val resp = runCatching {
            client.newCall(
                Request.Builder()
                    .url("$resolvedBase/")
                    .header("Referer", "$resolvedBase/")
                    .post(form)
                    .build()
            ).execute().use { r ->
                val b = r.body?.string().orEmpty()
                logTrace("POST / (login) -> HTTP ${r.code} (${b.length} chars)")
                b
            }
        }.getOrNull() ?: return@withContext RouterResult.Error("مش قادرين ندخل على الراوتر")

        val stillLogin = isLoginPage(resp)
        val hasAuthenticatedBody = resp.contains("getpage.gch", ignoreCase = true) ||
            resp.contains("top_menu", ignoreCase = true) ||
            resp.contains("status_dev", ignoreCase = true)

        if (stillLogin || !hasAuthenticatedBody) {
            RouterResult.Error("اليوزر أو الباسورد غلط، راجعهم من ضهر الراوتر")
        } else {
            lastUsername = username
            lastPassword = password
            RouterResult.Success(Unit)
        }
    }

    private suspend fun tryRelogin(c: OkHttpClient): Boolean {
        if (lastUsername.isBlank() || baseUrl.isBlank()) return false
        logTrace("Session expired -> attempting auto-relogin")
        return login(baseUrl, c, lastUsername, lastPassword) is RouterResult.Success
    }

    override suspend fun getWifiConfigs(): RouterResult<List<WifiBandConfig>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")

        fun fetchAndParse(): List<WifiBandConfig>? {
            val html = getString(c, "$baseUrl/getpage.gch?pid=1002&nextpage=net_wlan_conf_t.gch") ?: return null
            if (isLoginPage(html)) return null
            val ssid = extractJsAssign(html, "ESSID") ?: return null
            val pass = extractJsAssign(html, "KeyPassphrase") ?: ""
            val hidden = extractJsAssign(html, "ESSIDHideEnable") == "1"
            val maxClients = extractJsAssign(html, "MaxUserNum")?.toIntOrNull()?.coerceIn(1, 32) ?: 16
            return listOf(
                WifiBandConfig(
                    band = WifiBand.BAND_2_4GHZ,
                    enabled = true,
                    ssid = ssid,
                    password = pass,
                    isHidden = hidden,
                    maxClients = maxClients,
                    maxClientsLimit = 32
                )
            )
        }

        fetchAndParse()?.let { return@withContext RouterResult.Success(it) }
        if (tryRelogin(c)) {
            fetchAndParse()?.let { return@withContext RouterResult.Success(it) }
        }
        RouterResult.Error("معرفناش نقرا إعدادات الواي فاي — جرب الصفحة الأصلية")
    }

    override suspend fun updateWifiConfig(config: WifiBandConfig): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val targetUrl = "$baseUrl/getpage.gch?pid=1002&nextpage=net_wlan_conf_t.gch"
        var lastCode: Int? = null

        for (attempt in 0 until 2) {
            val form = FormBody.Builder()
                .add("IF_ACTION", "apply")
                .add("IF_ERRORSTR", "SUCC")
                .add("IF_ERRORPARAM", "SUCC")
                .add("IF_ERRORTYPE", "-1")
                .add("ESSID", config.ssid)
                .add("KeyPassphrase", config.password)
                .add("ESSIDHideEnable", if (config.isHidden) "1" else "0")
                .add("MaxUserNum", config.maxClients.toString())
                .build()

            val (code, body) = try {
                c.newCall(
                    Request.Builder()
                        .url(targetUrl)
                        .header("Referer", targetUrl)
                        .post(form)
                        .build()
                ).execute().use { resp ->
                    val b = resp.body?.string().orEmpty()
                    logTrace("POST /getpage.gch (wlan) -> HTTP ${resp.code} (${b.length} chars)")
                    resp.code to b
                }
            } catch (e: IOException) {
                logTrace("POST /getpage.gch (wlan) -> IOException (Wi-Fi reconnecting): ${e.message}")
                return@withContext RouterResult.Success(Unit)
            }

            lastCode = code
            val authFail = code == 401 || code == 403 || isLoginPage(body)
            if (code in 200..399 && !authFail) {
                return@withContext RouterResult.Success(Unit)
            }
            if (attempt == 0 && authFail && tryRelogin(c)) {
                continue
            }
            break
        }

        val codeStr = lastCode?.toString() ?: "ERR"
        RouterResult.Error("الراوتر مقبلش التعديل (HTTP $codeStr) — جرب الصفحة الأصلية")
    }

    override suspend fun getConnectedDevices(): RouterResult<List<ConnectedDevice>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")

        fun fetchAndParse(): List<ConnectedDevice>? {
            val candidateUrls = listOf(
                "$baseUrl/getpage.gch?pid=1002&nextpage=net_dhcp_dynamic_t.gch",
                "$baseUrl/getpage.gch?pid=1002&nextpage=status_lan_info_t.gch"
            )
            var fallbackHtml: String? = null
            for (url in candidateUrls) {
                val html = getString(c, url) ?: continue
                if (isLoginPage(html)) continue
                fallbackHtml = html

                val ips = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b""").findAll(html).map { it.value }.distinct().toList()
                val macs = Regex("""\b([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b""").findAll(html).map { it.value }.distinct().toList()
                val count = maxOf(ips.size, macs.size)
                if (count > 0) {
                    val raw = (0 until count).map { i ->
                        ConnectedDevice(
                            id = macs.getOrElse(i) { "$i" },
                            name = "جهاز متصل ${i + 1}",
                            ipAddress = ips.getOrElse(i) { "—" },
                            macAddress = macs.getOrElse(i) { "—" },
                            connectionType = ConnectionType.WIFI_2_4G
                        )
                    }
                    return DriverNetHelper.deduplicateDevices(raw)
                }
            }
            return if (fallbackHtml != null) emptyList() else null
        }

        fetchAndParse()?.let { return@withContext RouterResult.Success(it) }
        if (tryRelogin(c)) {
            fetchAndParse()?.let { return@withContext RouterResult.Success(it) }
        }
        RouterResult.Error("معرفناش نجيب الأجهزة المتصلة")
    }

    override suspend fun setMaxClients(band: WifiBand, maxClients: Int): RouterResult<Unit> {
        val current = getWifiConfigs()
        if (current is RouterResult.Error) return current
        val cfg = (current as RouterResult.Success).data.first()
        return updateWifiConfig(cfg.copy(maxClients = maxClients))
    }

    override suspend fun reboot(): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val targetUrl = "$baseUrl/getpage.gch?pid=1002&nextpage=manager_dev_conf_t.gch"
        var lastCode: Int? = null

        for (attempt in 0 until 2) {
            val form = FormBody.Builder()
                .add("IF_ACTION", "devrestart")
                .add("IF_ERRORSTR", "SUCC")
                .add("IF_ERRORPARAM", "SUCC")
                .add("IF_ERRORTYPE", "-1")
                .add("flag", "1")
                .build()

            val (code, body) = try {
                c.newCall(
                    Request.Builder()
                        .url(targetUrl)
                        .header("Referer", targetUrl)
                        .post(form)
                        .build()
                ).execute().use { resp ->
                    val b = resp.body?.string().orEmpty()
                    logTrace("POST /getpage.gch (reboot) -> HTTP ${resp.code} (${b.length} chars)")
                    resp.code to b
                }
            } catch (e: IOException) {
                logTrace("POST /getpage.gch (reboot) -> IOException (rebooting): ${e.message}")
                return@withContext RouterResult.Success(Unit)
            }

            lastCode = code
            val authFail = code == 401 || code == 403 || isLoginPage(body)
            if (code in 200..399 && !authFail) {
                return@withContext RouterResult.Success(Unit)
            }
            if (attempt == 0 && authFail && tryRelogin(c)) {
                continue
            }
            break
        }

        val codeStr = lastCode?.toString() ?: "ERR"
        RouterResult.Error("الراوتر رفض أمر الريستارت (HTTP $codeStr) — جرب الصفحة الأصلية")
    }

    override suspend fun logout() {
        lastUsername = ""
        lastPassword = ""
    }

    private fun extractLoginToken(html: String): String {
        val getObjMatch = Regex("""getObj\(\s*["']Frm_Logintoken["']\s*\)\.value\s*=\s*["'](\d+)["']""")
            .find(html)?.groupValues?.getOrNull(1)
        if (!getObjMatch.isNullOrBlank()) return getObjMatch
        return Regex("""Frm_Logintoken["']?\s*(?:value=|[:=])\s*["']?(\d+)""")
            .find(html)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun isLoginPage(body: String): Boolean {
        return body.contains("Frm_Logintoken", ignoreCase = true) ||
            (body.contains("Password", ignoreCase = true) && body.contains("Username", ignoreCase = true))
    }

    private fun logTrace(entry: String) {
        DriverNetHelper.trace("GemeliZteLegacy", debugLog, entry)
    }

    companion object {
        internal const val LOGIN_PAGE_UNREACHABLE = "ZTE legacy login page unavailable"
    }

    private data class PageResult(val finalBaseUrl: String, val body: String)

    private fun fetchPage(c: OkHttpClient, url: String): PageResult? = runCatching {
        c.newCall(
            Request.Builder()
                .url(url)
                .header("Referer", "$baseUrl/")
                .get()
                .build()
        ).execute().use { resp ->
            val body = if (resp.isSuccessful) resp.body?.string() else null
            logTrace("GET ${url.removePrefix(baseUrl)} -> HTTP ${resp.code} (${body?.length ?: 0} chars)")
            if (body == null) {
                null
            } else {
                val u = resp.request.url
                val portSuffix = if ((u.scheme == "http" && u.port != 80) || (u.scheme == "https" && u.port != 443)) {
                    ":${u.port}"
                } else {
                    ""
                }
                PageResult("${u.scheme}://${u.host}$portSuffix", body)
            }
        }
    }.getOrNull()

    private fun getString(c: OkHttpClient, url: String): String? = fetchPage(c, url)?.body

    private fun extractJsAssign(html: String, key: String): String? {
        val escaped = Regex.escape(key)
        val patterns = listOf(
            Regex("""Transfer_meaning\(\s*["']$escaped["']\s*,\s*["']([^"']*)["']\s*\)"""),
            Regex("""getObj\(\s*["']$escaped["']\s*\)\.value\s*=\s*["']([^"']*)["']"""),
            Regex("""$escaped["']?\s*[,:=]\s*["']([^"']*)["']""")
        )
        return patterns.firstNotNullOfOrNull { it.find(html)?.groupValues?.getOrNull(1) }
    }
}
