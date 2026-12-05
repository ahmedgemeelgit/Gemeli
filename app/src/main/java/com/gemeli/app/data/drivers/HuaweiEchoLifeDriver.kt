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
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Native driver for Huawei EchoLife ONT/VDSL gateways (including DN8245V-56, HG8245, EG8145, HG8145V5)
 * using /asp/GetRandCount.asp + /login.cgi + WlanBasic.asp + GetLanUserDevInfo.asp + set.cgi.
 */
class HuaweiEchoLifeDriver : RouterDriver {

    override val id: String = "huawei_echolife"
    override val displayName: String = "Huawei EchoLife (DN8245V-56)"
    override val manufacturer: String = "Huawei"
    override val capabilities = RouterCapabilities(
        supportsDualBand = true,
        supportsHideSsid = true,
        supportsMaxClients = true,
        supportsConnectedDevices = true,
        supportsReboot = true
    )

    private var baseUrl: String = ""
    private var client: OkHttpClient? = null
    private var cachedLoginPageHtml: String = ""
    private var lastUsername: String = ""
    private var lastPassword: String = ""
    private val bandDomains = mutableMapOf<WifiBand, String>()
    private val bandPagePaths = mutableMapOf<WifiBand, String>()
    private var lastWifiConfigs: List<WifiBandConfig> = emptyList()
    private val debugLog = mutableListOf<String>()

    override fun getDebugSummary(): String = debugLog.takeLast(16).joinToString("\n")

    override fun matches(probe: ProbeSnapshot): Boolean {
        val randToken = probe.extraProbes["/asp/GetRandCount.asp"].orEmpty()
        val combined = "${probe.title}\n${probe.bodySnippet}"
        return randToken.isNotBlank() ||
            combined.contains("DN8245V", ignoreCase = true) ||
            combined.contains("EchoLife", ignoreCase = true) ||
            combined.contains("GetRandCount.asp", ignoreCase = true) ||
            combined.contains("X_HW_Token", ignoreCase = true) ||
            combined.contains("HG8245", ignoreCase = true) ||
            combined.contains("EG8145", ignoreCase = true) ||
            combined.contains("HG8145", ignoreCase = true)
    }

    override fun extractModelName(probe: ProbeSnapshot): String {
        val combined = "${probe.title}\n${probe.bodySnippet}"
        val match = Regex("(DN8245V-?\\d*|HG8245\\w*|EG8145\\w*|HG8145\\w*)", RegexOption.IGNORE_CASE).find(combined)
        return if (match != null) "Huawei ${match.value.uppercase()}" else "Huawei EchoLife"
    }

    override suspend fun login(
        baseUrl: String,
        client: OkHttpClient,
        username: String,
        password: String
    ): RouterResult<Unit> = withContext(Dispatchers.IO) {
        debugLog.clear()
        var resolvedBase = baseUrl.trimEnd('/')
        this@HuaweiEchoLifeDriver.client = client

        val initialResp = fetchPage(client, resolvedBase, "$resolvedBase/")
        val initialHtml = initialResp?.body.orEmpty()
        if (resolvedBase.startsWith("http://") && initialHtml.contains("SSLPort", ignoreCase = true) &&
            (initialHtml.contains("SSLHostIp", ignoreCase = true) || initialHtml.contains("https://", ignoreCase = true))
        ) {
            val port = Regex("""var\s+SSLPort\s*=\s*['"](\d+)['"]""", RegexOption.IGNORE_CASE)
                .find(initialHtml)?.groupValues?.getOrNull(1) ?: "443"
            val hostPart = resolvedBase.removePrefix("http://").substringBefore('/')
            val hostOnly = hostPart.substringBefore(':')
            resolvedBase = if (port == "443") "https://$hostOnly" else "https://$hostOnly:$port"
            logTrace("SSL upgrade -> $resolvedBase")
        }

        this@HuaweiEchoLifeDriver.baseUrl = resolvedBase
        cachedLoginPageHtml = fetchPage(client, resolvedBase, "$resolvedBase/")?.body ?: initialHtml

        val randToken = fetchRandToken(client)
            ?: return@withContext RouterResult.Error("معرفناش ناخد كود الدخول من الراوتر (GetRandCount)")

        val encodedPassword = DriverNetHelper.base64Encode(password.toByteArray(Charsets.UTF_8))

        val form = FormBody.Builder()
            .add("UserName", username)
            .add("PassWord", encodedPassword)
            .add("x.X_HW_Token", randToken)
            .build()

        val loginReq = Request.Builder()
            .url("$resolvedBase/login.cgi")
            .header("Referer", "$resolvedBase/")
            .header("Cookie", "body:Language:english:id=-1")
            .header("Connection", "keep-alive")
            .post(form)
            .build()

        val loginResult = runCatching {
            client.newCall(loginReq).execute().use { it.code to it.body?.string().orEmpty() }
        }.getOrNull() ?: return@withContext RouterResult.Error("فشل الاتصال بصفحة الدخول")

        val loginCode = loginResult.first
        val loginRespBody = loginResult.second
        logTrace("POST /login.cgi -> HTTP $loginCode (${loginRespBody.length} chars)")

        val rejectedExplicitly = (loginRespBody.contains("ErrCode", ignoreCase = true) &&
            !loginRespBody.contains("ErrCode=0", ignoreCase = true)) ||
            loginRespBody.contains("LoginFail", ignoreCase = true) ||
            (loginRespBody.contains("GetRandCount.asp", ignoreCase = true) &&
                loginRespBody.contains("login.cgi", ignoreCase = true))

        if (rejectedExplicitly) {
            return@withContext RouterResult.Error("اليوزر أو الباسورد غلط، راجعهم من ضهر الراوتر")
        }

        val verifyPaths = listOf(
            "/html/amp/wlanbasic/WlanBasic.asp",
            "/html/amp/wlanbasic/WlanBasic.asp?2G",
            "/html/amp/wlanbasic/simplewificfg.asp",
            "/html/bbsp/common/GetLanUserDevInfo.asp",
            "/CustomApp/mainpage.asp",
            "/index.asp"
        )

        var verifiedOk = false
        for (path in verifyPaths) {
            val res = fetchPage(client, resolvedBase, "$resolvedBase$path") ?: continue
            if (res.code == 200 && isAuthenticatedPage(res.body)) {
                verifiedOk = true
                logTrace("Verified auth via $path")
                break
            }
        }

        if (!verifiedOk) {
            RouterResult.Error("اليوزر أو الباسورد غلط أو الراوتر محتاج تفتح الصفحة الأصلية")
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

        val candidatePaths = listOf(
            "/html/amp/wlanbasic/WlanBasic.asp?2G",
            "/html/amp/wlanbasic/WlanBasic.asp?5G",
            "/html/amp/wlanbasic/WlanBasic.asp",
            "/html/amp/wlanbasic/simplewificfg.asp",
            "/html/amp/wlanbasic/e8cWlanBasic.asp",
            "/html/amp/common/wlan_list.asp"
        )
        val orderedPaths = (bandPagePaths.values + candidatePaths).distinct()

        fun scanConfigs(): Pair<Boolean, Map<WifiBand, WifiBandConfig>> {
            val parsedConfigs = linkedMapOf<WifiBand, WifiBandConfig>()
            var anyAuthPage = false
            bandDomains.clear()
            bandPagePaths.clear()

            for (path in orderedPaths) {
                val res = fetchPage(c, baseUrl, "$baseUrl$path") ?: continue
                if (res.code == 200 && isAuthenticatedPage(res.body)) {
                    anyAuthPage = true
                    val parsedList = parseWlanConfigsFromHtml(res.body)
                    for ((domain, cfg) in parsedList) {
                        if (!parsedConfigs.containsKey(cfg.band)) {
                            bandDomains[cfg.band] = domain
                            bandPagePaths[cfg.band] = path
                            parsedConfigs[cfg.band] = cfg
                        }
                    }
                    val hasBothBands = parsedConfigs.containsKey(WifiBand.BAND_2_4GHZ) &&
                        parsedConfigs.containsKey(WifiBand.BAND_5GHZ)
                    val isCompleteSinglePage = parsedConfigs.isNotEmpty() && (
                        path.equals("/html/amp/wlanbasic/WlanBasic.asp", ignoreCase = true) ||
                            path.contains("simplewificfg", ignoreCase = true) ||
                            path.contains("?5G", ignoreCase = true)
                        )
                    if (hasBothBands || isCompleteSinglePage) {
                        break
                    }
                }
            }
            return anyAuthPage to parsedConfigs
        }

        var (anyAuthPage, parsedConfigs) = scanConfigs()
        if (!anyAuthPage && tryRelogin(c)) {
            val retry = scanConfigs()
            anyAuthPage = retry.first
            parsedConfigs = retry.second
        }

        if (!anyAuthPage) {
            return@withContext RouterResult.Error("معرفناش نقرا صفحة الواي فاي — جرب افتح الصفحة الأصلية")
        }

        logTrace("Parsed Wi-Fi bands: ${parsedConfigs.keys.joinToString()}")
        if (parsedConfigs.isEmpty()) {
            RouterResult.Error("معرفناش نقرا بيانات الواي فاي من الموديل ده — افتح الصفحة الأصلية أو ابعت تقرير التشخيص")
        } else {
            val list = parsedConfigs.values.toList()
            lastWifiConfigs = list
            RouterResult.Success(list)
        }
    }

    override suspend fun updateWifiConfig(config: WifiBandConfig): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val pageSuffix = if (config.band == WifiBand.BAND_5GHZ) "?5G" else "?2G"
        val candidatePaths = listOfNotNull(
            bandPagePaths[config.band],
            "/html/amp/wlanbasic/WlanBasic.asp$pageSuffix",
            "/html/amp/wlanbasic/WlanBasic.asp",
            "/html/amp/wlanbasic/simplewificfg.asp",
            "/html/amp/wlanbasic/e8cWlanBasic.asp",
            "/html/amp/common/wlan_list.asp"
        ).distinct()

        fun findWifiPage(): Triple<String, String, String?>? {
            var fallback: Pair<String, String>? = null
            for (path in candidatePaths) {
                val body = fetchOkBody(c, "$baseUrl$path") ?: continue
                val token = extractOntToken(body)
                if (token != null) {
                    return Triple(path, body, token)
                }
                if (fallback == null) fallback = path to body
            }
            val (fbPath, fbBody) = fallback ?: return null
            val fallbackToken = fetchOkBody(c, "$baseUrl/html/ssmp/reset/reset.asp")?.let(::extractOntToken)
                ?: fetchRandToken(c)
            return Triple(fbPath, fbBody, fallbackToken)
        }

        var matched = findWifiPage()
        if (matched == null && tryRelogin(c)) {
            matched = findWifiPage()
        }
        val (matchedPath, _, ontToken) = matched
            ?: return@withContext RouterResult.Error("معرفناش نوصل لصفحة الواي فاي للحفظ — تأكد إنك متصل بالراوتر")

        if (ontToken.isNullOrBlank()) {
            return@withContext RouterResult.Error("انتهت جلسة الراوتر — ادخل تاني")
        }

        val defaultIdx = if (config.band == WifiBand.BAND_5GHZ) 5 else 1
        val domain = bandDomains[config.band] ?: "InternetGatewayDevice.LANDevice.1.WLANConfiguration.$defaultIdx"
        val requestFile = resolveWifiRequestFile(matchedPath)
        val query = "x=$domain&y=$domain.PreSharedKey.1&RequestFile=$requestFile"
        val candidateUrls = listOf(
            "$baseUrl/html/amp/wlanbasic/set.cgi?$query",
            "$baseUrl/set.cgi?$query"
        )

        val form = FormBody.Builder()
            .add("x.SSID", config.ssid)
            .add("x.SSIDAdvertisementEnabled", if (config.isHidden) "0" else "1")
            .add("x.X_HW_AssociateNum", config.maxClients.toString())
            .add("y.PreSharedKey", config.password)
            .add("x.X_HW_Token", ontToken)
            .build()

        var lastCode: Int? = null
        for (url in candidateUrls) {
            try {
                val (code, respBody) = c.newCall(
                    Request.Builder()
                        .url(url)
                        .header("Referer", "$baseUrl/$requestFile")
                        .header("Connection", "keep-alive")
                        .post(form)
                        .build()
                ).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    logTrace("POST ${url.removePrefix(baseUrl).substringBefore('?')} -> HTTP ${resp.code} (${bodyStr.length} chars)")
                    resp.code to bodyStr
                }

                val rejected = isLoginPage(respBody) ||
                    (respBody.contains("ErrCode", ignoreCase = true) &&
                        !respBody.contains("ErrCode=0", ignoreCase = true))

                if (code in 200..399 && !rejected) {
                    updateCachedConfig(config)
                    return@withContext RouterResult.Success(Unit)
                }
                lastCode = code
                if (code != 404 && code != 405) break
            } catch (e: IOException) {
                // Applying new Wi-Fi credentials immediately disconnects the phone mid-response.
                logTrace("POST ${url.removePrefix(baseUrl).substringBefore('?')} -> IOException (Wi-Fi reconnecting): ${e.message}")
                updateCachedConfig(config)
                return@withContext RouterResult.Success(Unit)
            }
        }

        val codeStr = lastCode?.toString() ?: "ERR"
        RouterResult.Error("الراوتر مقبلش التعديل (HTTP $codeStr) — جرب الصفحة الأصلية")
    }

    override suspend fun getConnectedDevices(): RouterResult<List<ConnectedDevice>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val candidatePaths = listOf(
            "/html/bbsp/common/GetLanUserDevInfo.asp",
            "/html/bbsp/userdevinfo/getuserdevinfo.asp",
            "/html/bbsp/common/lanuserinfo.asp",
            "/html/amp/wlaninfo/getassociateddeviceinfo.asp"
        )

        fun scanDevices(): Pair<List<ConnectedDevice>?, String?> {
            var lastHtml: String? = null
            for (path in candidatePaths) {
                val res = fetchPage(c, baseUrl, "$baseUrl$path") ?: continue
                if (res.code == 200 && isAuthenticatedPage(res.body)) {
                    val parsed = parseUserDevicesFromHtml(res.body)
                    if (parsed.isNotEmpty()) {
                        logTrace("Devices from $path -> ${parsed.size}")
                        return parsed to res.body
                    }
                    if (lastHtml == null) lastHtml = res.body
                }
            }
            return null to lastHtml
        }

        var (devices, lastHtml) = scanDevices()
        if (devices != null) return@withContext RouterResult.Success(devices)
        if (lastHtml == null && tryRelogin(c)) {
            val retry = scanDevices()
            devices = retry.first
            lastHtml = retry.second
            if (devices != null) return@withContext RouterResult.Success(devices)
        }

        if (lastHtml != null) {
            RouterResult.Success(emptyList())
        } else {
            RouterResult.Error("معرفناش نجيب الأجهزة المتصلة")
        }
    }

    private fun updateCachedConfig(config: WifiBandConfig) {
        lastWifiConfigs = if (lastWifiConfigs.any { it.band == config.band }) {
            lastWifiConfigs.map { if (it.band == config.band) config else it }
        } else {
            lastWifiConfigs + config
        }
    }

    override suspend fun setMaxClients(band: WifiBand, maxClients: Int): RouterResult<Unit> {
        val cached = lastWifiConfigs.firstOrNull { it.band == band } ?: lastWifiConfigs.firstOrNull()
        val cfg = if (cached != null) {
            cached
        } else {
            val current = getWifiConfigs()
            if (current is RouterResult.Error) return current
            val list = (current as RouterResult.Success).data
            list.firstOrNull { it.band == band }
                ?: list.firstOrNull()
                ?: return RouterResult.Error("مفيش بيانات واي فاي متاحة")
        }
        return updateWifiConfig(cfg.copy(maxClients = maxClients))
    }

    override suspend fun reboot(): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val resetCandidates = listOf(
            "html/ssmp/reset/reset.asp",
            "html/ssmp/reset/e8creset.asp",
            "html/amp/wlanbasic/WlanBasic.asp"
        )
        fun findResetPage(): Pair<String, String>? {
            for (path in resetCandidates) {
                val body = fetchOkBody(c, "$baseUrl/$path")
                if (body != null) {
                    val reqFile = if (path.contains("reset", ignoreCase = true)) path else "html/ssmp/reset/reset.asp"
                    return body to reqFile
                }
            }
            return null
        }

        var resetPage = findResetPage()
        if (resetPage == null && tryRelogin(c)) {
            resetPage = findResetPage()
        }
        val (resetHtml, requestFile) = resetPage
            ?: return@withContext RouterResult.Error("معرفناش نفتح صفحة الريستارت")

        val ontToken = extractOntToken(resetHtml)
            ?: fetchRandToken(c)
            ?: return@withContext RouterResult.Error("انتهت جلسة الراوتر — ادخل تاني")

        val form = FormBody.Builder()
            .add("x.X_HW_Token", ontToken)
            .build()

        val query = "x=InternetGatewayDevice.X_HW_DEBUG.SMP.DM.ResetBoard&RequestFile=$requestFile"
        val postCandidates = listOf(
            "$baseUrl/html/ssmp/reset/set.cgi?$query",
            "$baseUrl/set.cgi?$query"
        )

        var lastCode: Int? = null
        for (postUrl in postCandidates) {
            try {
                val code = c.newCall(
                    Request.Builder()
                        .url(postUrl)
                        .header("Referer", "$baseUrl/$requestFile")
                        .header("Connection", "keep-alive")
                        .post(form)
                        .build()
                ).execute().use { resp ->
                    logTrace("POST ${postUrl.removePrefix(baseUrl).substringBefore('?')} -> HTTP ${resp.code}")
                    resp.code
                }
                if (code in 200..399) {
                    return@withContext RouterResult.Success(Unit)
                }
                lastCode = code
                if (code != 404 && code != 405) break
            } catch (e: IOException) {
                // EchoLife routers frequently drop the TCP socket mid-reboot.
                logTrace("POST ${postUrl.removePrefix(baseUrl).substringBefore('?')} -> IOException (rebooting): ${e.message}")
                return@withContext RouterResult.Success(Unit)
            }
        }

        val codeStr = lastCode?.toString() ?: "ERR"
        RouterResult.Error("الراوتر رفض أمر الريستارت (HTTP $codeStr) — جرب من الصفحة الأصلية")
    }

    override suspend fun logout() = withContext(Dispatchers.IO) {
        lastUsername = ""
        lastPassword = ""
        val c = client ?: return@withContext
        runCatching {
            c.newCall(Request.Builder().url("$baseUrl/logout.cgi").post(ByteArray(0).toRequestBody(null)).build())
                .execute().close()
        }
        Unit
    }

    private fun fetchRandToken(c: OkHttpClient): String? {
        val url = "$baseUrl/asp/GetRandCount.asp"
        val postAttempt = runCatching {
            c.newCall(
                Request.Builder()
                    .url(url)
                    .header("Referer", "$baseUrl/")
                    .header("Connection", "keep-alive")
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
            ).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                logTrace("POST /asp/GetRandCount.asp -> HTTP ${resp.code} (${txt.length} chars)")
                if (resp.isSuccessful) txt else null
            }
        }.getOrNull()

        val raw = postAttempt ?: fetchPage(c, baseUrl, url)?.body ?: return null
        val cleaned = raw.trim().removePrefix("\uFEFF").trim()
        return cleaned.takeIf { it.isNotBlank() && !it.contains("<html", ignoreCase = true) }
    }

    private data class PageFetch(val code: Int, val body: String)

    private fun fetchPage(c: OkHttpClient, refererBase: String, url: String): PageFetch? = runCatching {
        c.newCall(
            Request.Builder()
                .url(url)
                .header("Referer", "$refererBase/")
                .header("Connection", "keep-alive")
                .get()
                .build()
        ).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            val pathOnly = url.removePrefix(refererBase)
            logTrace("GET $pathOnly -> HTTP ${resp.code} (${body.length} chars)")
            PageFetch(resp.code, body)
        }
    }.getOrNull()

    private fun fetchOkBody(c: OkHttpClient, url: String): String? {
        val res = fetchPage(c, baseUrl, url) ?: return null
        return if (res.code == 200 && isAuthenticatedPage(res.body)) res.body else null
    }

    private fun isLoginPage(body: String): Boolean {
        return body.contains("GetRandCount.asp", ignoreCase = true) &&
            body.contains("login.cgi", ignoreCase = true)
    }

    private fun isAuthenticatedPage(body: String): Boolean {
        if (body.isBlank() || isLoginPage(body)) return false
        return AUTH_MARKERS.any { body.contains(it, ignoreCase = true) }
    }

    private fun logTrace(entry: String) {
        DriverNetHelper.trace("GemeliEchoLife", debugLog, entry)
    }

    companion object {
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val MAC_REGEX = Regex("""^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$""")
        private val INTERFACE_NAME_REGEX = Regex("""^(ath\d+|wl\d+|ssid-?\d+|ra\d+)$""", RegexOption.IGNORE_CASE)
        private val AUTH_MARKERS = listOf(
            "stWlan", "stWlanWifi", "USERDevice", "stPreSharedKey", "stWpaPsk",
            "onttoken", "hwonttoken", "ResetBoard", "WLANConfiguration", "MenuName", "mainpage"
        )

        /**
         * Extracts the CSRF token (`hwonttoken` / `onttoken`) from Huawei EchoLife HTML pages.
         */
        internal fun extractOntToken(html: String): String? {
            val patterns = listOf(
                Regex("""name=["'](?:hw)?onttoken["'][^>]*value=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""id=["'](?:hw)?onttoken["'][^>]*value=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                Regex("""value=["']([A-Za-z0-9+/=_-]{8,})["'][^>]*(?:name|id)=["'](?:hw)?onttoken["']""", RegexOption.IGNORE_CASE),
                Regex("""(?:var\s+)?(?:hw)?onttoken\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            )
            for (p in patterns) {
                val found = p.find(html)?.groupValues?.getOrNull(1)
                if (!found.isNullOrBlank()) return found
            }
            return null
        }

        /**
         * Normalizes a matched Wi-Fi ASP path into a relative `RequestFile` value for `set.cgi`.
         */
        internal fun resolveWifiRequestFile(matchedPath: String): String {
            val clean = matchedPath.substringBefore('?').removePrefix("/")
            return if (clean.isBlank() || clean.contains("wlan_list", ignoreCase = true)) {
                "html/amp/wlanbasic/WlanBasic.asp"
            } else {
                clean
            }
        }

        /**
         * Parses Wi-Fi configurations from Huawei EchoLife ASP HTML (supports comma-separated
         * `new Array(new stWlan(...), null)` and dynamic parameter ordering via `function stWlan(...)`).
         */
        internal fun parseWlanConfigsFromHtml(html: String): List<Pair<String, WifiBandConfig>> {
            val wlanParams = extractFunctionParamNames(html, listOf("stWlan", "stWlanWifi"))
            val pskParams = extractFunctionParamNames(html, listOf("stPreSharedKey", "stWpaPsk"))

            val pskCalls = extractConstructorCalls(html, listOf("stPreSharedKey", "stWpaPsk"))
            val pskMap = mutableMapOf<String, String>()
            for (args in pskCalls) {
                val domain = argByParam(args, pskParams, listOf("domain")) ?: args.getOrNull(0) ?: continue
                val keyValue = argByParam(args, pskParams, listOf("presharedkey", "value", "key"))
                    ?: if (args.size >= 3 && args.getOrNull(1)?.length == 1) args.getOrNull(2) else args.getOrNull(1)
                if (keyValue != null) {
                    pskMap[domain] = keyValue
                }
            }

            val wlanCalls = extractConstructorCalls(html, listOf("stWlan", "stWlanWifi"))
            val result = mutableListOf<Pair<String, WifiBandConfig>>()

            for (args in wlanCalls) {
                val domain = argByParam(args, wlanParams, listOf("domain"))
                    ?: args.firstOrNull { it.contains("WLANConfiguration", ignoreCase = true) }
                    ?: continue

                val instanceId = domain.substringAfterLast('.').toIntOrNull() ?: 1

                val ssidFromParam = argByParam(args, wlanParams, listOf("ssid"))
                val ssid = ssidFromParam ?: run {
                    val arg1 = args.getOrNull(1).orEmpty()
                    val arg3 = args.getOrNull(3).orEmpty()
                    when {
                        INTERFACE_NAME_REGEX.matches(arg1) && arg3.isNotBlank() -> arg3
                        arg1.isNotBlank() && arg1 != "0" && arg1 != "1" -> arg1
                        arg3.isNotBlank() -> arg3
                        else -> "Wi-Fi"
                    }
                }

                val enabledStr = argByParam(args, wlanParams, listOf("enable")) ?: args.getOrNull(2)
                val enabled = enabledStr?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: true

                val hideParam = argByParam(args, wlanParams, listOf("wlhide", "hide"))
                val advParam = argByParam(args, wlanParams, listOf("ssidadvertisementenabled", "advertisement", "broadcast"))
                val isHidden = when {
                    hideParam != null -> hideParam == "1" || hideParam.equals("true", ignoreCase = true)
                    advParam != null -> advParam == "0" || advParam.equals("false", ignoreCase = true)
                    else -> {
                        val candidate = args.getOrNull(4) ?: args.getOrNull(3)
                        candidate == "0"
                    }
                }

                val maxClientsStr = argByParam(
                    args,
                    wlanParams,
                    listOf("devicenum", "associatenum", "maxassoc", "maxuser", "maxsta")
                ) ?: args.drop(3).firstOrNull { it.toIntOrNull() in 4..64 }
                val maxClients = maxClientsStr?.toIntOrNull()?.coerceIn(1, 64) ?: 32

                val rfBandHint = argByParam(args, wlanParams, listOf("rfband", "band", "frequency"))
                    ?: args.firstOrNull { it.contains("2.4G", ignoreCase = true) || it.contains("5G", ignoreCase = true) }
                    .orEmpty()

                val band = if (rfBandHint.contains("5G", ignoreCase = true) || instanceId >= 5) {
                    WifiBand.BAND_5GHZ
                } else {
                    WifiBand.BAND_2_4GHZ
                }

                val password = pskMap.entries.firstOrNull { (pskDomain, _) ->
                    pskDomain == "$domain.PreSharedKey.1" || pskDomain.startsWith("$domain.")
                }?.value.orEmpty()

                result.add(
                    domain to WifiBandConfig(
                        band = band,
                        enabled = enabled,
                        ssid = ssid,
                        password = password,
                        isHidden = isHidden,
                        maxClients = maxClients,
                        maxClientsLimit = 32
                    )
                )
            }
            return result
        }

        /**
         * Parses connected devices from Huawei EchoLife `USERDevice(...)` JS arrays.
         */
        internal fun parseUserDevicesFromHtml(html: String): List<ConnectedDevice> {
            val devParams = extractFunctionParamNames(html, listOf("USERDevice", "stLanDevice"))
            val calls = extractConstructorCalls(html, listOf("USERDevice", "stLanDevice"))

            val rawDevices = calls.mapIndexedNotNull { idx, args ->
                if (args.size < 3) return@mapIndexedNotNull null

                val status = argByParam(args, devParams, listOf("devstatus", "status", "state"))
                    ?: args.firstOrNull { it.equals("Online", ignoreCase = true) || it.equals("Offline", ignoreCase = true) }
                if (status != null && status.equals("Offline", ignoreCase = true)) return@mapIndexedNotNull null

                val ip = argByParam(args, devParams, listOf("ipaddr", "ip"))?.takeIf { it.isNotBlank() }
                    ?: args.firstOrNull { IPV4_REGEX.matches(it) }
                    ?: "—"

                val mac = argByParam(args, devParams, listOf("macaddr", "mac"))?.takeIf { it.isNotBlank() }
                    ?: args.firstOrNull { MAC_REGEX.matches(it) }
                    ?: "—"

                val port = argByParam(args, devParams, listOf("port", "porttype", "interfacetype"))
                    ?: args.firstOrNull {
                        it.contains("SSID", ignoreCase = true) || it.contains("LAN", ignoreCase = true) || it.contains("WIFI", ignoreCase = true)
                    }.orEmpty()
                val portType = argByParam(args, devParams, listOf("porttype")) ?: ""

                val hostNameParam = argByParam(args, devParams, listOf("hostname", "name"))
                val hostName = if (devParams.any { it == "hostname" || it.contains("hostname") }) {
                    hostNameParam?.takeIf { it.isNotBlank() } ?: "جهاز متصل"
                } else {
                    hostNameParam?.takeIf { it.isNotBlank() }
                        ?: args.drop(1).firstOrNull { candidate ->
                            candidate.isNotBlank() &&
                                !IPV4_REGEX.matches(candidate) &&
                                !MAC_REGEX.matches(candidate) &&
                                !candidate.equals("Online", ignoreCase = true) &&
                                !candidate.equals("Offline", ignoreCase = true) &&
                                !candidate.startsWith("SSID", ignoreCase = true) &&
                                !candidate.startsWith("LAN", ignoreCase = true) &&
                                !candidate.equals("WIFI", ignoreCase = true) &&
                                !candidate.equals("ETH", ignoreCase = true) &&
                                !candidate.equals("DHCP", ignoreCase = true) &&
                                !candidate.equals("Static", ignoreCase = true) &&
                                candidate.length > 1 &&
                                candidate.any { it.isLetter() }
                        }
                        ?: "جهاز متصل"
                }

                val combinedPort = "$port $portType"
                val connType = when {
                    combinedPort.contains("SSID5", ignoreCase = true) ||
                        combinedPort.contains("SSID6", ignoreCase = true) ||
                        combinedPort.contains("5G", ignoreCase = true) -> ConnectionType.WIFI_5G
                    combinedPort.contains("LAN", ignoreCase = true) ||
                        combinedPort.contains("ETH", ignoreCase = true) -> ConnectionType.LAN
                    else -> ConnectionType.WIFI_2_4G
                }

                ConnectedDevice(
                    id = if (mac != "—") mac.lowercase() else "dev_$idx",
                    name = hostName,
                    ipAddress = ip,
                    macAddress = mac,
                    connectionType = connType,
                    isActive = true
                )
            }

            // Deduplicate devices reported multiple times (e.g. IPv4 + IPv6 or dual DHCP entries)
            val deduped = linkedMapOf<String, ConnectedDevice>()
            for ((idx, dev) in rawDevices.withIndex()) {
                val key = if (dev.macAddress != "—") dev.macAddress.lowercase() else "nomac_$idx"
                val existing = deduped[key]
                if (existing == null) {
                    deduped[key] = dev
                } else {
                    val betterIp = if (existing.ipAddress == "—" && dev.ipAddress != "—") dev.ipAddress else existing.ipAddress
                    val betterName = if (existing.name == "جهاز متصل" && dev.name != "جهاز متصل") dev.name else existing.name
                    deduped[key] = existing.copy(ipAddress = betterIp, name = betterName)
                }
            }
            return deduped.values.toList()
        }

        private fun extractFunctionParamNames(html: String, names: List<String>): List<String> {
            val joined = names.joinToString("|") { Regex.escape(it) }
            val regex = Regex("""function\s+(?:$joined)\s*\(([^)]*)\)""")
            val match = regex.find(html) ?: return emptyList()
            return match.groupValues[1].split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        }

        private fun argByParam(
            args: List<String>,
            paramNames: List<String>,
            candidates: List<String>
        ): String? {
            if (paramNames.isEmpty()) return null
            for (cand in candidates) {
                val idx = paramNames.indexOfFirst { it == cand || it.contains(cand) }
                if (idx in args.indices) {
                    return args[idx]
                }
            }
            return null
        }

        /**
         * Quote-aware scanner extracting arguments for every `new <Name>(...)` call
         * regardless of whether it ends with `,`, `)`, or `;`.
         */
        internal fun extractConstructorCalls(html: String, names: List<String>): List<List<String>> {
            val joined = names.joinToString("|") { Regex.escape(it) }
            val startRegex = Regex("""new\s+(?:$joined)\s*\(""")
            val calls = mutableListOf<List<String>>()
            var searchFrom = 0

            while (searchFrom < html.length) {
                val match = startRegex.find(html, searchFrom) ?: break
                var i = match.range.last + 1
                var depth = 1
                var inQuote: Char? = null
                var escaped = false

                while (i < html.length && depth > 0) {
                    val ch = html[i]
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\' && inQuote != null) {
                        escaped = true
                    } else if (ch == '"' || ch == '\'') {
                        if (inQuote == null) inQuote = ch else if (inQuote == ch) inQuote = null
                    } else if (inQuote == null) {
                        if (ch == '(') depth++ else if (ch == ')') depth--
                    }
                    i++
                }

                if (depth == 0) {
                    val insideArgs = html.substring(match.range.last + 1, i - 1)
                    calls.add(splitJsArgs(insideArgs))
                }
                searchFrom = i.coerceAtLeast(match.range.last + 1)
            }
            return calls
        }

        private fun splitJsArgs(rawArgs: String): List<String> {
            val result = mutableListOf<String>()
            val current = StringBuilder()
            var inQuote: Char? = null
            var escaped = false

            for (ch in rawArgs) {
                if (escaped) {
                    current.append(ch)
                    escaped = false
                    continue
                }
                if (ch == '\\' && inQuote != null) {
                    current.append(ch)
                    escaped = true
                    continue
                }
                if (ch == '"' || ch == '\'') {
                    if (inQuote == null) {
                        inQuote = ch
                    } else if (inQuote == ch) {
                        inQuote = null
                    } else {
                        current.append(ch)
                    }
                    continue
                }
                if (ch == ',' && inQuote == null) {
                    result.add(unescapeHuaweiHex(current.toString().trim()))
                    current.clear()
                    continue
                }
                current.append(ch)
            }
            if (current.isNotEmpty()) {
                result.add(unescapeHuaweiHex(current.toString().trim()))
            }
            return result
        }

        private fun unescapeHuaweiHex(value: String): String {
            return Regex("""\\x([0-9A-Fa-f]{2})""").replace(value) { m ->
                m.groupValues[1].toInt(16).toChar().toString()
            }
        }
    }
}
