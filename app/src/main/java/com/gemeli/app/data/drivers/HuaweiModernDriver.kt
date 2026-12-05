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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Native driver for modern Huawei home gateways (WE DN8245V-56 purple UI & DG8045)
 * using Huawei JSON REST API + CSRF token + SCRAM-SHA256 / SHA256 authentication.
 */
class HuaweiModernDriver : RouterDriver {

    override val id: String = "huawei_modern"
    override val displayName: String = "Huawei Modern (DN8245V-56 / DG8045)"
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
    private var csrfParam: String = ""
    private var csrfToken: String = ""
    private var lastUsername: String = ""
    private var lastPassword: String = ""
    private val rawWlanEntries = mutableListOf<JSONObject>()
    private val debugLog = mutableListOf<String>()

    override fun getDebugSummary(): String = debugLog.takeLast(16).joinToString("\n")

    override fun matches(probe: ProbeSnapshot): Boolean {
        val hostInfo = probe.hostInfoBody.orEmpty()
        val body = probe.bodySnippet
        val combined = "$hostInfo\n$body\n${probe.title}"
        if (probe.extraProbes.containsKey("/asp/GetRandCount.asp")) {
            return false
        }
        return combined.contains("DG8045", ignoreCase = true) ||
            combined.contains("DN8245V", ignoreCase = true) ||
            (hostInfo.contains("ProductName", ignoreCase = true) &&
                (hostInfo.contains("Huawei", ignoreCase = true) || body.contains("csrf_token", ignoreCase = true)))
    }

    override fun extractModelName(probe: ProbeSnapshot): String {
        val hostInfo = probe.hostInfoBody.orEmpty()
        val product = runCatching {
            val json = JSONObject(stripJsonPrefix(hostInfo))
            json.optString("ProductName").ifBlank { json.optString("DeviceName") }
        }.getOrNull().orEmpty()
        if (product.isNotBlank()) return "Huawei $product"

        val match = Regex("(DN8245V-?\\d*|DG8045|EG8145V\\d*|HG8245\\w*)", RegexOption.IGNORE_CASE)
            .find("${probe.title}\n${probe.bodySnippet}\n$hostInfo")
        return if (match != null) "Huawei ${match.value.uppercase()}" else "Huawei DN8245V-56"
    }

    override suspend fun login(
        baseUrl: String,
        client: OkHttpClient,
        username: String,
        password: String
    ): RouterResult<Unit> = withContext(Dispatchers.IO) {
        this@HuaweiModernDriver.baseUrl = baseUrl.trimEnd('/')
        this@HuaweiModernDriver.client = client

        refreshCsrfFromHtml()

        val scramResult = tryScramLogin(client, username, password, retryOnCsrf = true)
        if (scramResult is RouterResult.Success) {
            lastUsername = username
            lastPassword = password
            return@withContext scramResult
        }

        val classicResult = tryClassicJsonLogin(client, username, password)
        if (classicResult is RouterResult.Success) {
            lastUsername = username
            lastPassword = password
            return@withContext classicResult
        }

        scramResult
    }

    private suspend fun tryRelogin(c: OkHttpClient): Boolean {
        if (lastUsername.isBlank() || baseUrl.isBlank()) return false
        logTrace("Session expired -> attempting auto-relogin")
        return login(baseUrl, c, lastUsername, lastPassword) is RouterResult.Success
    }

    private fun refreshCsrfFromHtml() {
        val c = client ?: return
        val html = getString(c, "$baseUrl/html/index.html")
            ?: getString(c, "$baseUrl/")
            ?: return

        val paramRegexes = listOf(
            Regex("""name=["']csrf_param["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""content=["']([^"']+)["'][^>]*name=["']csrf_param["']""", RegexOption.IGNORE_CASE)
        )
        val tokenRegexes = listOf(
            Regex("""name=["']csrf_token["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""content=["']([^"']+)["'][^>]*name=["']csrf_token["']""", RegexOption.IGNORE_CASE)
        )

        csrfParam = paramRegexes.firstNotNullOfOrNull { it.find(html)?.groupValues?.getOrNull(1) }.orEmpty()
        csrfToken = tokenRegexes.firstNotNullOfOrNull { it.find(html)?.groupValues?.getOrNull(1) }.orEmpty()
    }

    private fun tryScramLogin(
        c: OkHttpClient,
        username: String,
        password: String,
        retryOnCsrf: Boolean
    ): RouterResult<Unit> {
        val firstNonce = generateHexNonce(16)
        val noncePayload = JSONObject().apply {
            put("csrf", buildCsrfObj())
            put("data", JSONObject().apply {
                put("UserName", username)
                put("firstnonce", firstNonce)
            })
        }

        val nonceResp = postJson(c, "$baseUrl/api/system/user_login_nonce", noncePayload)
            ?: return RouterResult.Error("الراوتر ماردش على طلب الدخول")

        updateCsrfFromResponse(nonceResp)

        if (isCsrfError(nonceResp) && retryOnCsrf) {
            return tryScramLogin(c, username, password, retryOnCsrf = false)
        }

        val dataObj = nonceResp.optJSONObject("data") ?: nonceResp
        val err = nonceResp.optInt("err", dataObj.optInt("err", 0))
        val saltHex = dataObj.optString("salt", nonceResp.optString("salt", ""))
        val serverNonce = dataObj.optString("servernonce", nonceResp.optString("servernonce", ""))
        val iterations = dataObj.optInt("iterations", nonceResp.optInt("iterations", 10000)).coerceIn(1, 50000)

        if (saltHex.isBlank() || serverNonce.isBlank()) {
            return if (err != 0) {
                RouterResult.Error("اليوزر أو الباسورد غلط")
            } else {
                RouterResult.Error("بيانات المصادقة مش كاملة من الراوتر")
            }
        }

        val proofHex = computeScramClientProof(password, saltHex, iterations, firstNonce, serverNonce)
        val proofPayload = JSONObject().apply {
            put("csrf", buildCsrfObj())
            put("data", JSONObject().apply {
                put("clientproof", proofHex)
                put("finalnonce", serverNonce)
            })
        }

        val proofResp = postJson(c, "$baseUrl/api/system/user_login_proof", proofPayload)
            ?: return RouterResult.Error("فشل تأكيد الدخول للراوتر")

        updateCsrfFromResponse(proofResp)
        val proofData = proofResp.optJSONObject("data") ?: proofResp
        val proofErr = proofResp.optInt("err", proofData.optInt("err", 0))
        val errCategory = proofResp.optString("errorCategory", "ok")
        val isSuccess = proofErr == 0 && (errCategory.equals("ok", ignoreCase = true) || errCategory == "0" || errCategory.isBlank())

        return if (isSuccess) {
            RouterResult.Success(Unit)
        } else {
            RouterResult.Error("اليوزر أو الباسورد غلط، راجعهم في ضهر الراوتر")
        }
    }

    private fun tryClassicJsonLogin(
        c: OkHttpClient,
        username: String,
        password: String
    ): RouterResult<Unit> {
        val passHash = sha256Hex(username + sha256Base64(password) + csrfParam + csrfToken)
        val payload = JSONObject().apply {
            put("csrf", buildCsrfObj())
            put("data", JSONObject().apply {
                put("UserName", username)
                put("Password", passHash)
            })
        }
        val resp = postJson(c, "$baseUrl/api/system/user_login", payload)
            ?: return RouterResult.Error("مش قادرين نوصل لصفحة الدخول بتاعة الراوتر")
        updateCsrfFromResponse(resp)

        val err = resp.optInt("err", 0)
        val category = resp.optString("errorCategory", "ok")
        return if (err == 0 && (category.equals("ok", ignoreCase = true) || category == "0")) {
            RouterResult.Success(Unit)
        } else {
            RouterResult.Error("اليوزر أو الباسورد غلط، اتأكد منهم وجرب تاني")
        }
    }

    override suspend fun getWifiConfigs(): RouterResult<List<WifiBandConfig>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")

        fun fetchAndParse(): RouterResult<List<WifiBandConfig>>? {
            val body = getString(c, "$baseUrl/api/ntwk/wlanconfig")
                ?: getString(c, "$baseUrl/api/ntwk/wlanconfig?type=notshow")
                ?: getString(c, "$baseUrl/api/ntwk/WlanBasic")
                ?: return null

            val parsed = runCatching {
                val cleaned = stripJsonPrefix(body)
                val entries = extractJsonArray(cleaned, listOf("wlans", "WlanList", "data"))
                rawWlanEntries.clear()
                val configs = mutableListOf<WifiBandConfig>()
                for (i in 0 until entries.length()) {
                    val item = entries.getJSONObject(i)
                    rawWlanEntries.add(item)
                    val freq = item.optString("Frequency", item.optString("Band", if (i == 0) "2.4GHz" else "5GHz"))
                    val idStr = item.optString("ID", "")
                    val band = if (freq.contains("5", ignoreCase = true) || idStr.contains("5G", ignoreCase = true) || i == 1) {
                        WifiBand.BAND_5GHZ
                    } else {
                        WifiBand.BAND_2_4GHZ
                    }
                    val ssid = item.optString("Ssid", item.optString("SSID", item.optString("WifiSsid", ""))).ifBlank { "Wi-Fi" }
                    val password = item.optString("Key", item.optString("PreSharedKey", item.optString("WpaPreSharedKey", "")))
                    val hidden = if (item.has("SsidAdvertisementEnabled")) {
                        !item.optBoolean("SsidAdvertisementEnabled", true)
                    } else if (item.has("WifiHide")) {
                        item.optBoolean("WifiHide", false) || item.optInt("WifiHide", 0) == 1
                    } else {
                        item.optInt("WlanHide", 0) == 1
                    }
                    val maxAssoc = item.optInt("MaxAssociateNum", item.optInt("MaxAssociatedDevices", 16)).coerceIn(1, 64)
                    val enabled = item.optBoolean("Enable", item.optBoolean("WifiEnable", true))
                    configs.add(
                        WifiBandConfig(
                            band = band,
                            enabled = enabled,
                            ssid = ssid,
                            password = password,
                            isHidden = hidden,
                            maxClients = maxAssoc,
                            maxClientsLimit = 32
                        )
                    )
                }
                configs
            }

            return parsed.fold(
                onSuccess = { list -> if (list.isEmpty()) null else RouterResult.Success(list) },
                onFailure = { err -> RouterResult.Error("معرفناش نفهم بيانات الواي فاي", err.message.orEmpty()) }
            )
        }

        fetchAndParse()?.let { if (it is RouterResult.Success) return@withContext it }
        if (tryRelogin(c)) {
            fetchAndParse()?.let { return@withContext it }
        }
        RouterResult.Error("معرفناش نقرا إعدادات الواي فاي من الراوتر")
    }

    override suspend fun updateWifiConfig(config: WifiBandConfig): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        if (csrfToken.isBlank()) refreshCsrfFromHtml()

        val targetIndex = if (config.band == WifiBand.BAND_5GHZ) 1 else 0
        val baseEntry = rawWlanEntries.getOrNull(targetIndex)?.let { JSONObject(it.toString()) } ?: JSONObject()

        if (baseEntry.has("SSID") && !baseEntry.has("Ssid")) {
            baseEntry.put("SSID", config.ssid)
        } else {
            baseEntry.put("Ssid", config.ssid)
        }
        if (baseEntry.has("PreSharedKey") && !baseEntry.has("Key")) {
            baseEntry.put("PreSharedKey", config.password)
        } else {
            baseEntry.put("Key", config.password)
        }
        if (baseEntry.has("WifiHide") && !baseEntry.has("SsidAdvertisementEnabled")) {
            baseEntry.put("WifiHide", config.isHidden)
        } else {
            baseEntry.put("SsidAdvertisementEnabled", !config.isHidden)
        }
        baseEntry.put("MaxAssociateNum", config.maxClients)

        var lastCode: Int? = null
        for (attempt in 0 until 2) {
            val payload = JSONObject().apply {
                put("csrf", buildCsrfObj())
                put("data", baseEntry)
            }
            val result = try {
                executePostJson(c, "$baseUrl/api/ntwk/wlanconfig", payload)
            } catch (e: IOException) {
                logTrace("POST /api/ntwk/wlanconfig -> IOException (Wi-Fi reconnecting): ${e.message}")
                return@withContext RouterResult.Success(Unit)
            }

            lastCode = result.code
            result.json?.let(::updateCsrfFromResponse)
            val errZero = result.json == null || result.json.optInt("err", 0) == 0
            val authFail = isAuthOrCsrfFailure(result.code, result.json)

            if (result.code in 200..399 && errZero && !authFail) {
                return@withContext RouterResult.Success(Unit)
            }
            if (attempt == 0 && authFail && tryRelogin(c)) {
                continue
            }
            break
        }

        val codeStr = lastCode?.toString() ?: "ERR"
        RouterResult.Error("الراوتر رفض التعديل (HTTP $codeStr) — جرب الصفحة الأصلية")
    }

    override suspend fun getConnectedDevices(): RouterResult<List<ConnectedDevice>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")

        fun fetchAndParse(): RouterResult<List<ConnectedDevice>>? {
            val body = getString(c, "$baseUrl/api/system/HostInfo")
                ?: getString(c, "$baseUrl/api/ntwk/lanhost")
                ?: return null

            return runCatching {
                val cleaned = stripJsonPrefix(body)
                val array = extractJsonArray(cleaned, listOf("hosts", "LanHosts", "HostList", "data"))
                val raw = buildList {
                    for (i in 0 until array.length()) {
                        val host = array.getJSONObject(i)
                        val active = host.optBoolean("Active", true) && host.optInt("Active", 1) != 0
                        if (!active) continue
                        val name = host.optString("HostName", host.optString("ActualName", "")).ifBlank { "جهاز متصل" }
                        val ip = host.optString("IPAddress", host.optString("IpAddress", "—"))
                        val mac = host.optString("MACAddress", host.optString("MacAddress", "—"))
                        val iface = host.optString(
                            "InterfaceType",
                            host.optString("Layer2Interface", host.optString("AccessType", ""))
                        )
                        val type = when {
                            iface.contains("5G", ignoreCase = true) || iface.contains("SSID5", ignoreCase = true) -> ConnectionType.WIFI_5G
                            iface.contains("802.11", ignoreCase = true) || iface.contains("WLAN", ignoreCase = true) || iface.contains("Wi-Fi", ignoreCase = true) -> ConnectionType.WIFI_2_4G
                            iface.contains("Ethernet", ignoreCase = true) || iface.contains("LAN", ignoreCase = true) -> ConnectionType.LAN
                            else -> ConnectionType.WIFI_2_4G
                        }
                        add(ConnectedDevice(id = mac.ifBlank { "$i" }, name = name, ipAddress = ip, macAddress = mac, connectionType = type, isActive = true))
                    }
                }
                DriverNetHelper.deduplicateDevices(raw)
            }.fold(
                onSuccess = { RouterResult.Success(it) },
                onFailure = { null }
            )
        }

        fetchAndParse()?.let { return@withContext it }
        if (tryRelogin(c)) {
            fetchAndParse()?.let { return@withContext it }
        }
        RouterResult.Error("معرفناش نجيب قائمة الأجهزة المتصلة")
    }

    override suspend fun setMaxClients(band: WifiBand, maxClients: Int): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val configsResult = getWifiConfigs()
        if (configsResult is RouterResult.Error) return@withContext configsResult
        val target = (configsResult as RouterResult.Success).data.firstOrNull { it.band == band }
            ?: configsResult.data.firstOrNull()
            ?: return@withContext RouterResult.Error("مفيش إعدادات واي فاي متاحة")
        updateWifiConfig(target.copy(maxClients = maxClients))
    }

    override suspend fun reboot(): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        val endpoints = listOf(
            "$baseUrl/api/service/reboot.cgi",
            "$baseUrl/api/system/reboot"
        )
        var lastCode: Int? = null

        for (url in endpoints) {
            for (attempt in 0 until 2) {
                val payload = JSONObject().apply {
                    put("csrf", buildCsrfObj())
                    put("data", JSONObject().apply { put("action", "reboot") })
                }
                val result = try {
                    executePostJson(c, url, payload)
                } catch (e: IOException) {
                    logTrace("POST ${url.removePrefix(baseUrl)} -> IOException (rebooting): ${e.message}")
                    return@withContext RouterResult.Success(Unit)
                }

                lastCode = result.code
                val errZero = result.json == null || result.json.optInt("err", 0) == 0
                val authFail = isAuthOrCsrfFailure(result.code, result.json)

                if (result.code in 200..399 && errZero && !authFail) {
                    return@withContext RouterResult.Success(Unit)
                }
                if (attempt == 0 && authFail && tryRelogin(c)) {
                    continue
                }
                if (result.code == 404 || result.code == 405) break
                val codeStr = lastCode?.toString() ?: "ERR"
                return@withContext RouterResult.Error("الراوتر رفض أمر الريستارت (HTTP $codeStr) — جرب الصفحة الأصلية")
            }
        }

        val codeStr = lastCode?.toString() ?: "ERR"
        RouterResult.Error("الراوتر رفض أمر الريستارت (HTTP $codeStr) — جرب الصفحة الأصلية")
    }

    override suspend fun logout() = withContext(Dispatchers.IO) {
        lastUsername = ""
        lastPassword = ""
        val c = client ?: return@withContext
        val payload = JSONObject().apply { put("csrf", buildCsrfObj()) }
        runCatching { postJson(c, "$baseUrl/api/system/user_logout", payload) }
        Unit
    }

    private fun isAuthOrCsrfFailure(code: Int, json: JSONObject?): Boolean {
        if (code == 401 || code == 403) return true
        if (json == null) return false
        if (isCsrfError(json)) return true
        val category = json.optString("errorCategory", "")
        return category.contains("auth", ignoreCase = true) ||
            category.contains("login", ignoreCase = true) ||
            category.contains("session", ignoreCase = true)
    }

    private fun logTrace(entry: String) {
        DriverNetHelper.trace("GemeliHuaweiModern", debugLog, entry)
    }

    private fun isCsrfError(obj: JSONObject): Boolean {
        val category = obj.optString("errorCategory", "")
        return category.contains("csrf", ignoreCase = true) || obj.optInt("err", 0) == 100001
    }

    private fun extractJsonArray(cleaned: String, keys: List<String>): JSONArray {
        if (cleaned.trimStart().startsWith("[")) {
            return JSONArray(cleaned)
        }
        val obj = JSONObject(cleaned)
        for (k in keys) {
            obj.optJSONArray(k)?.let { return it }
        }
        return JSONArray().put(obj)
    }

    private fun buildCsrfObj(): JSONObject = JSONObject().apply {
        put("csrf_param", csrfParam)
        put("csrf_token", csrfToken)
    }

    private fun updateCsrfFromResponse(obj: JSONObject) {
        val csrf = obj.optJSONObject("csrf") ?: obj
        val p = csrf.optString("csrf_param", "")
        val t = csrf.optString("csrf_token", "")
        if (p.isNotBlank()) csrfParam = p
        if (t.isNotBlank()) csrfToken = t
    }

    private data class PostResult(val code: Int, val json: JSONObject?, val rawBody: String)

    private fun getString(c: OkHttpClient, url: String): String? {
        return runCatching {
            val req = Request.Builder().url(url).get().build()
            c.newCall(req).execute().use { resp ->
                val body = if (resp.isSuccessful) resp.body?.string() else null
                logTrace("GET ${url.removePrefix(baseUrl)} -> HTTP ${resp.code} (${body?.length ?: 0} chars)")
                body
            }
        }.getOrNull()
    }

    private fun postJson(c: OkHttpClient, url: String, payload: JSONObject): JSONObject? =
        runCatching { executePostJson(c, url, payload).json }.getOrNull()

    private fun executePostJson(c: OkHttpClient, url: String, payload: JSONObject): PostResult {
        val reqBody = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url(url)
            .post(reqBody)
            .header("X-Requested-With", "XMLHttpRequest")
            .apply {
                if (csrfToken.isNotBlank()) header("__RequestVerificationToken", csrfToken)
            }
            .build()
        return c.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            logTrace("POST ${url.removePrefix(baseUrl)} -> HTTP ${resp.code} (${raw.length} chars)")
            val parsed = runCatching {
                val cleaned = stripJsonPrefix(raw)
                if (cleaned.isBlank()) null else JSONObject(cleaned)
            }.getOrNull()
            PostResult(resp.code, parsed, raw)
        }
    }

    private fun stripJsonPrefix(raw: String): String {
        return raw.trim()
            .removePrefix("while(1);")
            .removePrefix("/*")
            .removeSuffix("*/")
            .trim()
    }

    private fun generateHexNonce(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun computeScramClientProof(
        password: String,
        saltHex: String,
        iterations: Int,
        firstNonce: String,
        serverNonce: String
    ): String {
        val salt = hexToBytes(saltHex)
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        val saltedPassword = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val clientKey = hmacSha256(saltedPassword, "Client Key".toByteArray(Charsets.UTF_8))
        val storedKey = MessageDigest.getInstance("SHA-256").digest(clientKey)
        val authMessage = "$firstNonce,$serverNonce,$serverNonce".toByteArray(Charsets.UTF_8)
        val clientSig = hmacSha256(storedKey, authMessage)
        val proof = ByteArray(clientKey.size) { i -> (clientKey[i].toInt() xor clientSig[i].toInt()).toByte() }
        return proof.joinToString("") { "%02x".format(it) }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return clean.toByteArray(Charsets.UTF_8)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun sha256Base64(input: String): String {
        val hex = sha256Hex(input)
        return DriverNetHelper.base64Encode(hex.toByteArray(Charsets.UTF_8))
    }
}
