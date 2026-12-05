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
import java.security.MessageDigest

/**
 * Native driver for modern ZTE routers in Egypt (ZXHN H168N v3.5, H188A, H267A, H298A, F670L)
 * using common_page/login.lp + _sessionTOKEN + SHA256 challenge.
 */
class ZteModernDriver : RouterDriver {

    override val id: String = "zte_modern"
    override val displayName: String = "ZTE Modern (H168N v3.5 / H188A)"
    override val manufacturer: String = "ZTE"
    override val capabilities = RouterCapabilities(
        supportsDualBand = true,
        supportsHideSsid = true,
        supportsMaxClients = true,
        supportsConnectedDevices = true,
        supportsReboot = true
    )

    private var baseUrl: String = ""
    private var client: OkHttpClient? = null
    private var sessionToken: String = ""
    private var lastUsername: String = ""
    private var lastPassword: String = ""
    private val debugLog = mutableListOf<String>()

    override fun getDebugSummary(): String = debugLog.takeLast(16).joinToString("\n")

    override fun matches(probe: ProbeSnapshot): Boolean {
        val lp = probe.extraProbes["/common_page/login.lp"].orEmpty()
        val combined = "${probe.title}\n${probe.bodySnippet}\n$lp"
        if (combined.contains("DN8245", ignoreCase = true) ||
            combined.contains("Huawei", ignoreCase = true) ||
            combined.contains("EchoLife", ignoreCase = true)
        ) {
            return false
        }
        val hasLpMarkers = lp.contains("_sessionTOKEN", ignoreCase = true) ||
            lp.contains("Frm_Logintoken", ignoreCase = true) ||
            lp.contains("ZXHN", ignoreCase = true) ||
            lp.contains("ZTE", ignoreCase = true)
        return hasLpMarkers ||
            combined.contains("H188A", ignoreCase = true) ||
            combined.contains("H267A", ignoreCase = true) ||
            combined.contains("H298A", ignoreCase = true) ||
            combined.contains("F670L", ignoreCase = true) ||
            combined.contains("F660", ignoreCase = true) ||
            (combined.contains("H168N", ignoreCase = true) && combined.contains("_sessionTOKEN", ignoreCase = true))
    }

    override fun extractModelName(probe: ProbeSnapshot): String {
        val combined = "${probe.title}\n${probe.bodySnippet}\n${probe.extraProbes.values.joinToString("\n")}"
        val match = Regex(
            "(ZXHN\\s*(?:H188A|H168N|H267A|H298A|F670L|F660)|H188A|H168N|H267A|H298A|F670L|F660)",
            RegexOption.IGNORE_CASE
        ).find(combined)
        return if (match != null) "ZTE ${match.value.uppercase()}" else "ZTE Modern Router"
    }

    override suspend fun login(
        baseUrl: String,
        client: OkHttpClient,
        username: String,
        password: String
    ): RouterResult<Unit> = withContext(Dispatchers.IO) {
        this@ZteModernDriver.baseUrl = baseUrl.trimEnd('/')
        this@ZteModernDriver.client = client

        val tokenPage = getString(client, "${this@ZteModernDriver.baseUrl}/common_page/login.lp")
            ?: getString(client, "${this@ZteModernDriver.baseUrl}/")
            ?: return@withContext RouterResult.Error("مش قادرين نوصل لصفحة الراوتر")

        val loginToken = Regex("""Frm_Logintoken["']?\s*[:=]\s*["']?(\d+)""").find(tokenPage)?.groupValues?.getOrNull(1) ?: ""
        val randToken = getString(client, "${this@ZteModernDriver.baseUrl}/?_type=loginData&_tag=login_token")
            ?.let { Regex("<ajax_response_xml_root>(.*?)</ajax_response_xml_root>").find(it)?.groupValues?.getOrNull(1) }
            .orEmpty()

        val encodedPass = if (randToken.isNotBlank()) sha256Hex(password + randToken) else password
        val form = FormBody.Builder()
            .add("action", "login")
            .add("Username", username)
            .add("Password", encodedPass)
            .apply { if (loginToken.isNotBlank()) add("Frm_Logintoken", loginToken) }
            .build()

        val respBody = runCatching {
            client.newCall(Request.Builder().url("${this@ZteModernDriver.baseUrl}/").post(form).build())
                .execute().use { resp ->
                    val b = resp.body?.string().orEmpty()
                    logTrace("POST / (login) -> HTTP ${resp.code} (${b.length} chars)")
                    b
                }
        }.getOrNull() ?: return@withContext RouterResult.Error("فشل الاتصال براوتر ZTE")

        sessionToken = Regex("""_sessionTOKEN\s*=\s*["']([^"']+)["']""").find(respBody)?.groupValues?.getOrNull(1).orEmpty()

        val hasPositiveAuth = sessionToken.isNotBlank() ||
            (!respBody.contains("login_error", ignoreCase = true) &&
                !respBody.contains("Frm_Logintoken", ignoreCase = true) &&
                (respBody.contains("menu_tree", ignoreCase = true) || respBody.contains("wlan_basic", ignoreCase = true)))

        if (!hasPositiveAuth) {
            RouterResult.Error("اليوزر أو الباسورد غلط، راجعهم في ضهر الراوتر")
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
            val xml = getString(c, "$baseUrl/?_type=menuData&_tag=wlan_basic_lua.lua") ?: return null
            if (isLoginPage(xml)) return null
            val ssids = extractAllXmlTags(xml, "ESSID")
            if (ssids.isEmpty()) return null

            val passes = extractAllXmlTags(xml, "KeyPassphrase")
            val hides = extractAllXmlTags(xml, "ESSIDHideEnable")
            val maxUsers = extractAllXmlTags(xml, "MaxUserNum")

            return ssids.take(2).mapIndexed { idx, ssid ->
                WifiBandConfig(
                    band = if (idx == 0) WifiBand.BAND_2_4GHZ else WifiBand.BAND_5GHZ,
                    enabled = true,
                    ssid = ssid.ifBlank { "Wi-Fi" },
                    password = passes.getOrElse(idx) { passes.firstOrNull().orEmpty() },
                    isHidden = hides.getOrElse(idx) { hides.firstOrNull() } == "1",
                    maxClients = maxUsers.getOrElse(idx) { maxUsers.firstOrNull() }?.toIntOrNull()?.coerceIn(1, 32) ?: 16,
                    maxClientsLimit = 32
                )
            }
        }

        fetchAndParse()?.let { return@withContext RouterResult.Success(it) }
        if (tryRelogin(c)) {
            fetchAndParse()?.let { return@withContext RouterResult.Success(it) }
        }
        RouterResult.Error("معرفناش نقرا إعدادات الواي فاي من راوتر ZTE — جرب الصفحة الأصلية")
    }

    override suspend fun updateWifiConfig(config: WifiBandConfig): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        var lastCode: Int? = null

        for (attempt in 0 until 2) {
            val form = FormBody.Builder()
                .add("IF_ACTION", "Apply")
                .add("ESSID", config.ssid)
                .add("KeyPassphrase", config.password)
                .add("ESSIDHideEnable", if (config.isHidden) "1" else "0")
                .add("MaxUserNum", config.maxClients.toString())
                .apply { if (sessionToken.isNotBlank()) add("_sessionTOKEN", sessionToken) }
                .build()

            val (code, body) = try {
                c.newCall(Request.Builder().url("$baseUrl/?_type=menuData&_tag=wlan_basic_lua.lua").post(form).build())
                    .execute().use { resp ->
                        val b = resp.body?.string().orEmpty()
                        logTrace("POST /?_type=menuData&_tag=wlan_basic_lua.lua -> HTTP ${resp.code} (${b.length} chars)")
                        resp.code to b
                    }
            } catch (e: IOException) {
                logTrace("POST /?_type=menuData&_tag=wlan_basic_lua.lua -> IOException (Wi-Fi reconnecting): ${e.message}")
                return@withContext RouterResult.Success(Unit)
            }

            lastCode = code
            val authFail = code == 401 || code == 403 || isLoginPage(body)
            if (code in 200..399 && !authFail && !isZteXmlError(body)) {
                return@withContext RouterResult.Success(Unit)
            }
            if (attempt == 0 && authFail && tryRelogin(c)) {
                continue
            }
            break
        }

        val codeStr = lastCode?.toString() ?: "ERR"
        RouterResult.Error("الراوتر مقبلش التعديل (HTTP $codeStr) — جرب من الصفحة الأصلية")
    }

    override suspend fun getConnectedDevices(): RouterResult<List<ConnectedDevice>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")

        fun fetchAndParse(): List<ConnectedDevice>? {
            val xml = getString(c, "$baseUrl/?_type=menuData&_tag=lan_clients_lua.lua") ?: return null
            if (isLoginPage(xml)) return null

            val names = extractAllXmlTags(xml, "HostName")
            val ips = extractAllXmlTags(xml, "IPAddress")
            val macs = extractAllXmlTags(xml, "MACAddress")

            val count = maxOf(names.size, ips.size, macs.size)
            val raw = (0 until count).map { i ->
                ConnectedDevice(
                    id = macs.getOrElse(i) { "$i" },
                    name = names.getOrElse(i) { "" }.ifBlank { "جهاز متصل" },
                    ipAddress = ips.getOrElse(i) { "—" },
                    macAddress = macs.getOrElse(i) { "—" },
                    connectionType = ConnectionType.WIFI_2_4G
                )
            }
            return DriverNetHelper.deduplicateDevices(raw)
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
        val cfg = (current as RouterResult.Success).data.firstOrNull { it.band == band }
            ?: current.data.first()
        return updateWifiConfig(cfg.copy(maxClients = maxClients))
    }

    override suspend fun reboot(): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        var lastCode: Int? = null

        for (attempt in 0 until 2) {
            val form = FormBody.Builder()
                .add("IF_ACTION", "devrestart")
                .apply { if (sessionToken.isNotBlank()) add("_sessionTOKEN", sessionToken) }
                .build()

            val (code, body) = try {
                c.newCall(Request.Builder().url("$baseUrl/?_type=menuData&_tag=dev_mgt_lua.lua").post(form).build())
                    .execute().use { resp ->
                        val b = resp.body?.string().orEmpty()
                        logTrace("POST /?_type=menuData&_tag=dev_mgt_lua.lua -> HTTP ${resp.code} (${b.length} chars)")
                        resp.code to b
                    }
            } catch (e: IOException) {
                logTrace("POST /?_type=menuData&_tag=dev_mgt_lua.lua -> IOException (rebooting): ${e.message}")
                return@withContext RouterResult.Success(Unit)
            }

            lastCode = code
            val authFail = code == 401 || code == 403 || isLoginPage(body)
            if (code in 200..399 && !authFail && !isZteXmlError(body)) {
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
        sessionToken = ""
    }

    private fun isLoginPage(body: String): Boolean {
        return body.contains("Frm_Logintoken", ignoreCase = true) ||
            body.contains("login_error", ignoreCase = true) ||
            body.contains("<title>Login", ignoreCase = true)
    }

    private fun isZteXmlError(body: String): Boolean {
        val errId = extractAllXmlTags(body, "IF_ERRORID").firstOrNull() ?: return false
        return errId.isNotBlank() && errId != "0" && !errId.equals("SUCC", ignoreCase = true)
    }

    private fun logTrace(entry: String) {
        DriverNetHelper.trace("GemeliZteModern", debugLog, entry)
    }

    private fun getString(c: OkHttpClient, url: String): String? = runCatching {
        c.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
            val body = if (resp.isSuccessful) resp.body?.string() else null
            logTrace("GET ${url.removePrefix(baseUrl)} -> HTTP ${resp.code} (${body?.length ?: 0} chars)")
            body
        }
    }.getOrNull()

    private fun extractAllXmlTags(xml: String, tag: String): List<String> =
        Regex("<$tag>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml)
            .map { it.groupValues[1].trim() }
            .toList()

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
