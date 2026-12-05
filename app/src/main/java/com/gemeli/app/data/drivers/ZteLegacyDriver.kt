package com.gemeli.app.data.drivers

import com.gemeli.app.domain.router.ConnectedDevice
import com.gemeli.app.domain.router.ConnectionType
import com.gemeli.app.domain.router.ProbeSnapshot
import com.gemeli.app.domain.router.RouterCapabilities
import com.gemeli.app.domain.router.RouterDetector
import com.gemeli.app.domain.router.RouterDriver
import com.gemeli.app.domain.router.RouterResult
import com.gemeli.app.domain.router.WifiBand
import com.gemeli.app.domain.router.WifiBandConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
    internal var loginProbe: ProbeSnapshot? = null
        private set
    internal var legacyLoginUrl: HttpUrl? = null
        private set

    override fun getDebugSummary(): String = synchronized(debugLog) {
        debugLog.takeLast(16).joinToString("\n")
    }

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
        loginProbe = null
        legacyLoginUrl = null
        val startUrl = baseUrl.toHttpUrlOrNull()
        val loginPage = startUrl?.let { findLoginPage(client, it) }
            ?: return@withContext RouterResult.Error(
                "مش قادرين نوصل لصفحة تسجيل دخول الراوتر",
                technicalDetail = LOGIN_PAGE_UNREACHABLE
            )
        val target = loginFormTarget(loginPage)
            ?: return@withContext RouterResult.Error("عنوان تسجيل الدخول اللي رجّعه الراوتر غير مدعوم")
        val token = extractLoginToken(loginPage.body)

        val form = FormBody.Builder()
            .add("Username", username)
            .add("Password", password)
            .add("action", "login")
            .apply { if (token.isNotBlank()) add("Frm_Logintoken", token) }
            .build()

        val loginClient = client.newBuilder().followSslRedirects(false).build()
        val response = try {
            loginClient.newCall(
                Request.Builder()
                    .url(target)
                    .header("Referer", loginPage.url.toString())
                    .post(form)
                    .build()
            ).execute().use { response ->
                logTrace("POST login ${target.redact()} -> HTTP ${response.code}")
                PageResult(response.request.url, response.code, response.body?.string().orEmpty(), response.header("Location"))
            }
        } catch (error: IOException) {
            logTrace("POST login ${target.redact()} -> ${error.javaClass.simpleName}")
            return@withContext RouterResult.Error("الاتصال بالراوتر انقطع أثناء تسجيل الدخول")
        }

        val landed = if (response.code in 200..299 && !isLoginPage(response.body) && !hasSessionPage(response.body)) {
            RouterDetector.extractClientRedirectTarget(response.body, response.url.toString())
                ?.let { sameRouterUrl(response.url, it) }
                ?.let { fetchPage(loginClient, it.toString()) }
                ?: response
        } else {
            response
        }
        val status = landed.code
        val body = landed.body
        when {
            status in listOf(401, 403) || isLoginPage(body) ->
                RouterResult.Error("الراوتر رفض تسجيل الدخول. راجع اليوزر والباسورد")
            status !in 200..299 || !hasSessionPage(body) ->
                RouterResult.Error("الراوتر ما أكدش تسجيل الدخول (HTTP $status)")
            else -> {
                this@ZteLegacyDriver.baseUrl = loginPage.origin
                this@ZteLegacyDriver.client = client
                lastUsername = username
                lastPassword = password
                RouterResult.Success(Unit)
            }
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
            val ssid = (readField(html, "ESSID") ?: readField(html, "SSID"))
                ?.takeIf(String::isNotBlank) ?: return null
            val pass = readWifiKey(html) ?: readSeparateWifiKey(c, html, ssid)
            logTrace("WLAN reply: SSID field present, password field readable=${pass != null}")
            val hidden = readField(html, "ESSIDHideEnable") == "1"
            val maxClients = readField(html, "MaxUserNum")?.toIntOrNull()?.coerceIn(1, 32) ?: 16
            return listOf(
                WifiBandConfig(
                    band = WifiBand.BAND_2_4GHZ,
                    enabled = true,
                    ssid = ssid,
                    password = pass.orEmpty(),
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
            for (url in candidateUrls) {
                val html = getString(c, url) ?: continue
                if (isLoginPage(html)) continue
                val rows = Regex("""<tr\b[^>]*>(.*?)</tr>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                val ipAddress = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b""")
                val macAddress = Regex("""\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b""")
                val devices = rows.findAll(html).mapNotNull { row ->
                    val ip = ipAddress.find(row.groupValues[1])?.value ?: return@mapNotNull null
                    val mac = macAddress.find(row.groupValues[1])?.value ?: return@mapNotNull null
                    ConnectedDevice(
                        id = mac,
                        name = "جهاز متصل",
                        ipAddress = ip,
                        macAddress = mac,
                        connectionType = ConnectionType.UNKNOWN
                    )
                }.toList()
                if (devices.isNotEmpty()) return DriverNetHelper.deduplicateDevices(devices)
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
        val cfg = (current as RouterResult.Success).data.first()
        if (cfg.password.isBlank()) {
            return RouterResult.Error("الراوتر ما رجعش باسورد الشبكة. دخّله في إعدادات الواي فاي قبل الحفظ")
        }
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
        readInput(html, "Frm_Logintoken")?.takeIf(String::isNotBlank)?.let { return it }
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

    private fun logTrace(entry: String) = synchronized(debugLog) {
        DriverNetHelper.trace("GemeliZteLegacy", debugLog, entry)
    }

    companion object {
        internal const val LOGIN_PAGE_UNREACHABLE = "ZTE legacy login page unavailable"
    }

    private data class PageResult(
        val url: HttpUrl,
        val code: Int,
        val body: String,
        val location: String?
    ) {
        val origin: String
            get() = url.newBuilder().encodedPath("/").query(null).fragment(null)
                .username("").password("").build().toString().removeSuffix("/")
    }

    private fun findLoginPage(client: OkHttpClient, start: HttpUrl): PageResult? {
        val probeClient = client.newBuilder().followRedirects(false).build()
        var url = start
        val visited = mutableSetOf<HttpUrl>()
        repeat(4) {
            if (!visited.add(url)) return null
            if (url.isHttps) legacyLoginUrl = url
            val page = fetchPage(probeClient, url.toString())
            if (page != null) {
                loginProbe = ProbeSnapshot(
                    gatewayIp = start.host,
                    baseUrl = page.origin,
                    statusCode = page.code,
                    headers = emptyMap(),
                    title = "",
                    bodySnippet = ""
                )
                if (page.code in 200..299 && isLoginPage(page.body)) return page
            }

            val redirect = page?.let {
                it.location?.takeIf { _ -> it.code in 300..399 }
                    ?: RouterDetector.extractClientRedirectTarget(it.body, it.url.toString())
                    ?: if (!it.url.isHttps) RouterDetector.extractJsHttpsUpgradeBase(it.body, start.host) else null
            }

            url = when {
                redirect != null -> sameRouterUrl(url, redirect) ?: return null
                !url.isHttps && (page == null || page.code < 500) -> url.newBuilder().scheme("https").build()
                else -> return null
            }
        }
        return null
    }

    private fun sameRouterUrl(from: HttpUrl, target: String): HttpUrl? =
        from.resolve(target)?.takeIf { url ->
            url.host == from.host && (!from.isHttps || url.isHttps) &&
                url.username.isEmpty() && url.password.isEmpty()
        }

    private fun loginFormTarget(page: PageResult): HttpUrl? {
        val form = Regex("""<form\b([^>]*)>(.*?)</form>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(page.body).firstOrNull { isLoginPage(it.groupValues[2]) }
        val action = form?.let { attribute(it.groupValues[1], "action") }
        return if (action.isNullOrBlank()) page.url else sameRouterUrl(page.url, action)
    }

    private fun hasSessionPage(body: String): Boolean = listOf("top_menu", "status_dev", "net_wlan")
        .any { body.contains(it, ignoreCase = true) }

    private fun fetchPage(client: OkHttpClient, url: String): PageResult? {
        val requestUrl = url.toHttpUrlOrNull() ?: return null
        return try {
            val request = Request.Builder().url(requestUrl).apply {
                if (baseUrl.isNotBlank()) header("Referer", "$baseUrl/")
            }.get().build()
            client.newCall(request).execute().use { response ->
                val transport = response.handshake?.let { " ${it.tlsVersion.javaName}/${it.cipherSuite.javaName}" }.orEmpty()
                logTrace("GET ${requestUrl.redact()} -> HTTP ${response.code}$transport")
                PageResult(response.request.url, response.code, response.body?.string().orEmpty(), response.header("Location"))
            }
        } catch (error: IOException) {
            logTrace("GET ${requestUrl.redact()} -> ${error.javaClass.simpleName}")
            null
        }
    }

    private fun getString(client: OkHttpClient, url: String): String? =
        fetchPage(client, url)?.takeIf { it.code in 200..299 }?.body

    private fun readWifiKey(html: String): String? =
        sequenceOf("KeyPassphrase", "PreSharedKey", "WPAKey")
            .mapNotNull { readField(html, it) }
            .firstOrNull { it.isNotBlank() && !it.all { ch -> ch == '*' || ch == '•' } }

    private fun readSeparateWifiKey(client: OkHttpClient, configPage: String, ssid: String): String? {
        // Accept a separate security page only when it explicitly identifies the same SSID.
        val link = Regex("""getpage\.gch\?pid=1002(?:&amp;|&)nextpage=(net_wlan_(?:security|secrity)_t\.gch)""", RegexOption.IGNORE_CASE)
            .find(configPage)?.groupValues?.get(1) ?: return null
        val security = getString(client, "$baseUrl/getpage.gch?pid=1002&nextpage=$link") ?: return null
        if (isLoginPage(security) || (readField(security, "ESSID") ?: readField(security, "SSID")) != ssid) return null
        return readWifiKey(security)
    }

    private fun readField(html: String, key: String): String? = extractJsAssign(html, key) ?: readInput(html, key)

    private fun readInput(html: String, key: String): String? =
        Regex("""<input\b[^>]*>""", RegexOption.IGNORE_CASE).findAll(html).firstNotNullOfOrNull { input ->
            val tag = input.value
            val field = attribute(tag, "name") ?: attribute(tag, "id")
            if (field.equals(key, ignoreCase = true)) attribute(tag, "value") else null
        }

    private fun attribute(tag: String, name: String): String? =
        Regex("""\s${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
            .find(tag)?.groups?.let { groups -> (1..3).firstNotNullOfOrNull { groups[it]?.value } }
            ?.replace("&quot;", "\"")?.replace("&#39;", "'")?.replace("&lt;", "<")
            ?.replace("&gt;", ">")?.replace("&amp;", "&")

    private fun extractJsAssign(html: String, key: String): String? {
        val escaped = Regex.escape(key)
        val literal = """(?:"([^"]*)"|'([^']*)')"""
        val patterns = listOf(
            Regex("""Transfer_meaning\(\s*["']$escaped["']\s*,\s*$literal\s*\)"""),
            Regex("""getObj\(\s*["']$escaped["']\s*\)\.value\s*=\s*$literal"""),
            Regex("""(?<![\w$])["']?$escaped["']?\s*[,:=]\s*$literal""")
        )
        return patterns.firstNotNullOfOrNull { regex ->
            regex.find(html)?.groups?.let { groups -> groups[1]?.value ?: groups[2]?.value }
        }
    }
}
