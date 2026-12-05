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

/**
 * Native driver for older Huawei routers widely used in Egypt (HG630 V2, HG633, HG658 V2, HG531 V1).
 */
class HuaweiLegacyDriver : RouterDriver {

    override val id: String = "huawei_legacy"
    override val displayName: String = "Huawei Legacy (HG630 / HG633 / HG658 / HG531)"
    override val manufacturer: String = "Huawei"
    override val capabilities = RouterCapabilities(
        supportsDualBand = false,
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
    private val debugLog = mutableListOf<String>()

    override fun getDebugSummary(): String = debugLog.takeLast(16).joinToString("\n")

    override fun matches(probe: ProbeSnapshot): Boolean {
        val combined = "${probe.title}\n${probe.bodySnippet}\n${probe.hostInfoBody.orEmpty()}"
        return combined.contains("HG630", ignoreCase = true) ||
            combined.contains("HG633", ignoreCase = true) ||
            combined.contains("HG658", ignoreCase = true) ||
            combined.contains("HG531", ignoreCase = true) ||
            combined.contains("HG532", ignoreCase = true)
    }

    override fun extractModelName(probe: ProbeSnapshot): String {
        val combined = "${probe.title}\n${probe.bodySnippet}\n${probe.hostInfoBody.orEmpty()}"
        val match = Regex("(HG630\\s*V?\\d*|HG633|HG658\\s*V?\\d*|HG531\\s*V?\\d*|HG532\\w*)", RegexOption.IGNORE_CASE)
            .find(combined)
        return if (match != null) "Huawei ${match.value.uppercase()}" else "Huawei HG Series"
    }

    override suspend fun login(
        baseUrl: String,
        client: OkHttpClient,
        username: String,
        password: String
    ): RouterResult<Unit> = withContext(Dispatchers.IO) {
        this@HuaweiLegacyDriver.baseUrl = baseUrl.trimEnd('/')
        this@HuaweiLegacyDriver.client = client

        val html = getString(client, "${this@HuaweiLegacyDriver.baseUrl}/") ?: ""
        csrfParam = extractMeta(html, "csrf_param").orEmpty()
        csrfToken = extractMeta(html, "csrf_token").orEmpty()

        val hash = sha256Hex(username + sha256Base64(password) + csrfParam + csrfToken)
        val payload = JSONObject().apply {
            put("csrf", JSONObject().apply {
                put("csrf_param", csrfParam)
                put("csrf_token", csrfToken)
            })
            put("data", JSONObject().apply {
                put("UserName", username)
                put("Password", hash)
            })
        }

        val result = runCatching {
            executePostJson(client, "${this@HuaweiLegacyDriver.baseUrl}/api/system/user_login", payload)
        }.getOrNull() ?: return@withContext RouterResult.Error("الراوتر ماردش — جرب افتح الصفحة الأصلية")

        val resp = result.json
            ?: return@withContext RouterResult.Error("الراوتر ماردش بشكل صحيح — جرب افتح الصفحة الأصلية")

        resp.optJSONObject("csrf")?.let { c ->
            csrfParam = c.optString("csrf_param", csrfParam)
            csrfToken = c.optString("csrf_token", csrfToken)
        }

        val err = resp.optInt("err", -1)
        val category = resp.optString("errorCategory", "")
        val ok = err == 0 && (category.isBlank() || category.equals("ok", ignoreCase = true) || category == "0")

        if (ok) {
            lastUsername = username
            lastPassword = password
            RouterResult.Success(Unit)
        } else {
            RouterResult.Error("اليوزر أو الباسورد غلط، راجعهم من ضهر الراوتر")
        }
    }

    private suspend fun tryRelogin(c: OkHttpClient): Boolean {
        if (lastUsername.isBlank() || baseUrl.isBlank()) return false
        logTrace("Session expired -> attempting auto-relogin")
        return login(baseUrl, c, lastUsername, lastPassword) is RouterResult.Success
    }

    override suspend fun getWifiConfigs(): RouterResult<List<WifiBandConfig>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")

        fun fetchAndParse(): RouterResult<List<WifiBandConfig>>? {
            val body = getString(c, "$baseUrl/api/ntwk/wlanconfig") ?: return null
            return runCatching {
                val cleaned = stripJsonPrefix(body)
                val arr = if (cleaned.startsWith("[")) JSONArray(cleaned) else JSONArray().put(JSONObject(cleaned))
                val first = arr.getJSONObject(0)
                listOf(
                    WifiBandConfig(
                        band = WifiBand.BAND_2_4GHZ,
                        enabled = first.optBoolean("Enable", true),
                        ssid = first.optString("Ssid", first.optString("SSID", "Wi-Fi")),
                        password = first.optString("Key", first.optString("PreSharedKey", "")),
                        isHidden = !first.optBoolean("SsidAdvertisementEnabled", true),
                        maxClients = first.optInt("MaxAssociateNum", 16).coerceIn(1, 32),
                        maxClientsLimit = 32
                    )
                )
            }.fold(
                onSuccess = { RouterResult.Success(it) },
                onFailure = { RouterResult.Error("معرفناش نقرا بيانات الواي فاي", it.message.orEmpty()) }
            )
        }

        fetchAndParse()?.let { if (it is RouterResult.Success) return@withContext it }
        if (tryRelogin(c)) {
            fetchAndParse()?.let { return@withContext it }
        }
        RouterResult.Error("معرفناش نقرا إعدادات الواي فاي")
    }

    override suspend fun updateWifiConfig(config: WifiBandConfig): RouterResult<Unit> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext RouterResult.Error("لازم تدخل على الراوتر الأول")
        var lastCode: Int? = null

        for (attempt in 0 until 2) {
            val payload = JSONObject().apply {
                put("csrf", JSONObject().apply {
                    put("csrf_param", csrfParam)
                    put("csrf_token", csrfToken)
                })
                put("data", JSONObject().apply {
                    put("Ssid", config.ssid)
                    put("Key", config.password)
                    put("SsidAdvertisementEnabled", !config.isHidden)
                    put("MaxAssociateNum", config.maxClients)
                })
            }

            val result = try {
                executePostJson(c, "$baseUrl/api/ntwk/wlanconfig", payload)
            } catch (e: IOException) {
                logTrace("POST /api/ntwk/wlanconfig -> IOException (Wi-Fi reconnecting): ${e.message}")
                return@withContext RouterResult.Success(Unit)
            }

            lastCode = result.code
            result.json?.optJSONObject("csrf")?.let { cs ->
                csrfParam = cs.optString("csrf_param", csrfParam)
                csrfToken = cs.optString("csrf_token", csrfToken)
            }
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
            val body = getString(c, "$baseUrl/api/ntwk/lanhost") ?: return null
            return runCatching {
                val cleaned = stripJsonPrefix(body)
                val arr = if (cleaned.startsWith("[")) JSONArray(cleaned) else JSONObject(cleaned).optJSONArray("hosts") ?: JSONArray()
                val raw = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        if (!obj.optBoolean("Active", true)) continue
                        val mac = obj.optString("MACAddress", "—")
                        add(
                            ConnectedDevice(
                                id = mac.ifBlank { "$i" },
                                name = obj.optString("HostName", "").ifBlank { "جهاز متصل" },
                                ipAddress = obj.optString("IPAddress", "—"),
                                macAddress = mac,
                                connectionType = ConnectionType.WIFI_2_4G
                            )
                        )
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
        val endpoints = listOf(
            "$baseUrl/api/system/reboot",
            "$baseUrl/api/service/reboot.cgi"
        )
        var lastCode: Int? = null

        for (url in endpoints) {
            for (attempt in 0 until 2) {
                val payload = JSONObject().apply {
                    put("csrf", JSONObject().apply {
                        put("csrf_param", csrfParam)
                        put("csrf_token", csrfToken)
                    })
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
        val payload = JSONObject().apply {
            put("csrf", JSONObject().apply {
                put("csrf_param", csrfParam)
                put("csrf_token", csrfToken)
            })
        }
        runCatching { executePostJson(c, "$baseUrl/api/system/user_logout", payload) }
        Unit
    }

    private data class PostResult(val code: Int, val json: JSONObject?, val rawBody: String)

    private fun extractMeta(html: String, name: String): String? {
        val patterns = listOf(
            Regex("""name=["']$name["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""content=["']([^"']+)["'][^>]*name=["']$name["']""", RegexOption.IGNORE_CASE)
        )
        return patterns.firstNotNullOfOrNull { it.find(html)?.groupValues?.getOrNull(1) }
    }

    private fun isAuthOrCsrfFailure(code: Int, json: JSONObject?): Boolean {
        if (code == 401 || code == 403) return true
        if (json == null) return false
        val category = json.optString("errorCategory", "")
        return json.optInt("err", 0) == 100001 ||
            category.contains("csrf", ignoreCase = true) ||
            category.contains("auth", ignoreCase = true) ||
            category.contains("login", ignoreCase = true) ||
            category.contains("session", ignoreCase = true)
    }

    private fun logTrace(entry: String) {
        DriverNetHelper.trace("GemeliHuaweiLegacy", debugLog, entry)
    }

    private fun getString(c: OkHttpClient, url: String): String? = runCatching {
        c.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
            val body = if (resp.isSuccessful) resp.body?.string() else null
            logTrace("GET ${url.removePrefix(baseUrl)} -> HTTP ${resp.code} (${body?.length ?: 0} chars)")
            body
        }
    }.getOrNull()

    private fun executePostJson(c: OkHttpClient, url: String, json: JSONObject): PostResult {
        val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url(url)
            .post(body)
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

    private fun stripJsonPrefix(raw: String): String =
        raw.trim().removePrefix("while(1);").removePrefix("/*").removeSuffix("*/").trim()

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun sha256Base64(input: String): String =
        DriverNetHelper.base64Encode(sha256Hex(input).toByteArray(Charsets.UTF_8))
}
