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
    private var activeWifiTag: String = "wlan_basic_lua.lua"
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
        val resolvedBase = baseUrl.trimEnd('/')
        this@ZteModernDriver.baseUrl = resolvedBase
        this@ZteModernDriver.client = client

        val tokenPage = getString(client, "$resolvedBase/common_page/login.lp")
            ?: getString(client, "$resolvedBase/")
            ?: return@withContext RouterResult.Error("مش قادرين نوصل لصفحة الراوتر")

        val loginToken = extractLoginToken(tokenPage)
        val randToken = getString(client, "$resolvedBase/?_type=loginData&_tag=login_token")
            ?.let { extractAllXmlTags(it, "ajax_response_xml_root").firstOrNull() }
            .orEmpty()

        val encodedPass = if (randToken.isNotBlank()) sha256Hex(password + randToken) else password
        val form = FormBody.Builder()
            .add("action", "login")
            .add("Username", username)
            .add("Password", encodedPass)
            .apply { if (loginToken.isNotBlank()) add("Frm_Logintoken", loginToken) }
            .build()

        val loginTargets = listOf(
            "$resolvedBase/?_type=loginData&_tag=login_entry",
            "$resolvedBase/"
        )

        var authenticated = false
        for (target in loginTargets) {
            val (code, respBody) = runCatching {
                client.newCall(
                    Request.Builder()
                        .url(target)
                        .header("Referer", "$resolvedBase/")
                        .post(form)
                        .build()
                ).execute().use { resp ->
                    val b = resp.body?.string().orEmpty()
                    logTrace("POST ${target.removePrefix(resolvedBase).ifBlank { "/" }} -> HTTP ${resp.code} (${b.length} chars)")
                    resp.code to b
                }
            }.getOrNull() ?: continue

            if (code == 404 || code == 405) continue

            val extractedToken = extractSessionToken(respBody)
            if (extractedToken.isNotBlank()) {
                sessionToken = extractedToken
                authenticated = true
                break
            }

            val rejected = respBody.contains("login_error", ignoreCase = true) ||
                respBody.contains("login_error_msg", ignoreCase = true) ||
                respBody.contains("Frm_Logintoken", ignoreCase = true)
            if (rejected) {
                if (target.contains("login_entry")) continue
                break
            }

            val shellMarkers = respBody.contains("login_need_refresh", ignoreCase = true) ||
                respBody.contains("menu_tree", ignoreCase = true) ||
                respBody.contains("wlan_basic", ignoreCase = true)

            if (code in 200..399 && shellMarkers) {
                if (sessionToken.isBlank()) {
                    val shellHtml = getString(client, "$resolvedBase/").orEmpty()
                    val shellTok = extractSessionToken(shellHtml)
                    if (shellTok.isNotBlank()) sessionToken = shellTok
                }
                authenticated = true
                break
            }
        }

        if (!authenticated) {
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
            val candidateTags = listOf(
                activeWifiTag,
                "wlan_basic_lua.lua",
                "wlan_wlanbasicadconf_lua.lua"
            ).distinct()

            for (tag in candidateTags) {
                val xml = getString(c, "$baseUrl/?_type=menuData&_tag=$tag") ?: continue
                if (isLoginPage(xml)) continue
                val ssids = extractAllXmlTags(xml, "ESSID").ifEmpty { extractAllXmlTags(xml, "SSID") }
                if (ssids.isEmpty()) continue

                activeWifiTag = tag
                val passes = extractAllXmlTags(xml, "KeyPassphrase")
                    .ifEmpty { extractAllXmlTags(xml, "PreSharedKey") }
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
            return null
        }

        fetchAndParse()?.let { return@withContext RouterResult.Success(it) }
        if (tryRelogin(c)) {
            fetchAndParse()?.let { return@withContext RouterResult.Success(it) }
        }
        RouterResult.Error("معرفناش نقرا إعدادات الواي فاي من راوتر ZTE — جرب الصفحة الأصلية")
    }

    override suspend fun updateWifiConfig(config: WifiBandConfig): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val candidateTags = listOf(
            activeWifiTag,
            "wlan_basic_lua.lua",
            "wlan_wlanbasicadconf_lua.lua"
        ).distinct()
        var lastCode: Int? = null

        for (tag in candidateTags) {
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
                    c.newCall(
                        Request.Builder()
                            .url("$baseUrl/?_type=menuData&_tag=$tag")
                            .header("Referer", "$baseUrl/")
                            .post(form)
                            .build()
                    ).execute().use { resp ->
                        val b = resp.body?.string().orEmpty()
                        logTrace("POST /?_type=menuData&_tag=$tag -> HTTP ${resp.code} (${b.length} chars)")
                        resp.code to b
                    }
                } catch (e: IOException) {
                    logTrace("POST /?_type=menuData&_tag=$tag -> IOException (Wi-Fi reconnecting): ${e.message}")
                    return@withContext RouterResult.Success(Unit)
                }

                lastCode = code
                val authFail = code == 401 || code == 403 || isLoginPage(body)
                if (code in 200..399 && !authFail && !isZteXmlError(body)) {
                    activeWifiTag = tag
                    return@withContext RouterResult.Success(Unit)
                }
                if (attempt == 0 && authFail && tryRelogin(c)) {
                    continue
                }
                if (code == 404 || code == 405) break
                val codeStr = lastCode?.toString() ?: "ERR"
                return@withContext RouterResult.Error("الراوتر مقبلش التعديل (HTTP $codeStr) — جرب من الصفحة الأصلية")
            }
        }

        val codeStr = lastCode?.toString() ?: "ERR"
        RouterResult.Error("الراوتر مقبلش التعديل (HTTP $codeStr) — جرب من الصفحة الأصلية")
    }

    override suspend fun getConnectedDevices(): RouterResult<List<ConnectedDevice>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")

        fun fetchAndParse(): List<ConnectedDevice>? {
            val candidateTags = listOf(
                "lan_clients_lua.lua",
                "home_associatedevice_lua.lua",
                "wlan_assoc_lua.lua"
            )
            for (tag in candidateTags) {
                val xml = getString(c, "$baseUrl/?_type=menuData&_tag=$tag") ?: continue
                if (isLoginPage(xml)) continue

                val names = extractAllXmlTags(xml, "HostName")
                val ips = extractAllXmlTags(xml, "IPAddress").ifEmpty { extractAllXmlTags(xml, "IpAddr") }
                val macs = extractAllXmlTags(xml, "MACAddress").ifEmpty { extractAllXmlTags(xml, "MacAddr") }
                val count = maxOf(names.size, ips.size, macs.size)
                if (count == 0) continue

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
            return null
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
        val candidateTags = listOf(
            "dev_mgt_lua.lua",
            "devmgr_restart_lua.lua"
        )
        var lastCode: Int? = null

        for (tag in candidateTags) {
            for (attempt in 0 until 2) {
                val form = FormBody.Builder()
                    .add("IF_ACTION", "devrestart")
                    .add("IF_ERRORSTR", "SUCC")
                    .add("IF_ERRORPARAM", "SUCC")
                    .add("IF_ERRORTYPE", "-1")
                    .add("flag", "1")
                    .apply { if (sessionToken.isNotBlank()) add("_sessionTOKEN", sessionToken) }
                    .build()

                val (code, body) = try {
                    c.newCall(
                        Request.Builder()
                            .url("$baseUrl/?_type=menuData&_tag=$tag")
                            .header("Referer", "$baseUrl/")
                            .post(form)
                            .build()
                    ).execute().use { resp ->
                        val b = resp.body?.string().orEmpty()
                        logTrace("POST /?_type=menuData&_tag=$tag -> HTTP ${resp.code} (${b.length} chars)")
                        resp.code to b
                    }
                } catch (e: IOException) {
                    logTrace("POST /?_type=menuData&_tag=$tag -> IOException (rebooting): ${e.message}")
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
                if (code == 404 || code == 405) break
                val codeStr = lastCode?.toString() ?: "ERR"
                return@withContext RouterResult.Error("الراوتر رفض أمر الريستارت (HTTP $codeStr) — جرب الصفحة الأصلية")
            }
        }

        val codeStr = lastCode?.toString() ?: "ERR"
        RouterResult.Error("الراوتر رفض أمر الريستارت (HTTP $codeStr) — جرب الصفحة الأصلية")
    }

    override suspend fun logout() {
        lastUsername = ""
        lastPassword = ""
        sessionToken = ""
    }

    private fun extractLoginToken(html: String): String {
        val getObjMatch = Regex("""getObj\(\s*["']Frm_Logintoken["']\s*\)\.value\s*=\s*["'](\d+)["']""")
            .find(html)?.groupValues?.getOrNull(1)
        if (!getObjMatch.isNullOrBlank()) return getObjMatch
        return Regex("""Frm_Logintoken["']?\s*(?:value=|[:=])\s*["']?(\d+)""")
            .find(html)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun extractSessionToken(body: String): String {
        val direct = Regex("""_sessionTOKEN\s*=\s*["']([^"']+)["']""")
            .find(body)?.groupValues?.getOrNull(1)
        if (!direct.isNullOrBlank()) return direct
        return Regex("""sessionToken\s*=\s*["']([^"']+)["']""")
            .find(body)?.groupValues?.getOrNull(1).orEmpty()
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
        c.newCall(
            Request.Builder()
                .url(url)
                .header("Referer", "$baseUrl/")
                .get()
                .build()
        ).execute().use { resp ->
            val body = if (resp.isSuccessful) resp.body?.string() else null
            logTrace("GET ${url.removePrefix(baseUrl)} -> HTTP ${resp.code} (${body?.length ?: 0} chars)")
            body
        }
    }.getOrNull()

    private fun extractAllXmlTags(xml: String, tag: String): List<String> {
        val escaped = Regex.escape(tag)
        val flags = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        val direct = Regex("<$escaped>(.*?)</$escaped>", flags)
            .findAll(xml)
            .map { it.groupValues[1].trim() }
            .toList()
        if (direct.isNotEmpty()) return direct

        return Regex("""<ParaName>\s*$escaped\s*</ParaName>\s*<ParaValue>(.*?)</ParaValue>""", flags)
            .findAll(xml)
            .map { it.groupValues[1].trim() }
            .toList()
    }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
