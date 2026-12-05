package com.gemeli.app.domain.router

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Probes the local gateway IP (following HTTP/Meta/JS redirects) to fingerprint
 * the exact router model directly from its gateway page without user selection.
 */
class RouterDetector(
    private val drivers: List<RouterDriver>
) {

    suspend fun detect(
        gatewayIp: String,
        client: OkHttpClient
    ): RouterResult<DetectedRouter> = withContext(Dispatchers.IO) {
        val candidateUrls = listOf("http://$gatewayIp", "https://$gatewayIp")
        var chosenBaseUrl: String? = null
        var statusCode = 0
        var headersMap = emptyMap<String, String>()
        var rootBody = ""

        for (base in candidateUrls) {
            val res = safeGetFollowRedirects(client, "$base/")
            if (res != null) {
                val isBetterCandidate = chosenBaseUrl == null ||
                    (statusCode !in 200..399 && res.code in 200..399 && res.body.isNotBlank()) ||
                    (rootBody.isBlank() && res.body.isNotBlank())

                if (isBetterCandidate) {
                    chosenBaseUrl = res.finalBaseUrl
                    statusCode = res.code
                    headersMap = res.headers
                    rootBody = res.body

                    // Upgrade HTTP -> HTTPS if router serves Huawei's JS SSLPort redirector
                    if (chosenBaseUrl.startsWith("http://")) {
                        val httpsUpgradeBase = extractJsHttpsUpgradeBase(rootBody, gatewayIp)
                        if (httpsUpgradeBase != null) {
                            val httpsRes = safeGetFollowRedirects(client, "$httpsUpgradeBase/")
                            if (httpsRes != null && httpsRes.body.isNotBlank()) {
                                chosenBaseUrl = httpsRes.finalBaseUrl
                                statusCode = httpsRes.code
                                headersMap = httpsRes.headers
                                rootBody = httpsRes.body
                            }
                        }
                    }

                    // Follow HTML <meta http-equiv="refresh"> or JS location redirects on root page
                    val clientRedirectTarget = extractClientRedirectTarget(rootBody, "$chosenBaseUrl/")
                    if (clientRedirectTarget != null) {
                        val redirectedRes = safeGetFollowRedirects(client, clientRedirectTarget)
                        if (redirectedRes != null && redirectedRes.code in 200..299 && redirectedRes.body.isNotBlank()) {
                            chosenBaseUrl = redirectedRes.finalBaseUrl
                            statusCode = redirectedRes.code
                            headersMap = redirectedRes.headers
                            rootBody = "$rootBody\n<!-- redirected:$clientRedirectTarget -->\n${redirectedRes.body}"
                        }
                    }
                }
                if (statusCode in 200..399 && rootBody.isNotBlank()) {
                    break
                }
            }
        }

        if (chosenBaseUrl == null) {
            return@withContext RouterResult.Error(
                userMessageAr = "مش قادر أوصل للراوتر على $gatewayIp — اتأكد إنك على الواي فاي بتاع البيت",
                technicalDetail = "Unreachable HTTP/HTTPS on $gatewayIp"
            )
        }

        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        // 1. Huawei JSON API probe (only accept valid JSON object/array)
        val rawHostInfo = safeGetNoRedirect(noRedirectClient, "$chosenBaseUrl/api/system/HostInfo")
            ?.takeIf { it.code == 200 }
            ?: safeGetNoRedirect(noRedirectClient, "$chosenBaseUrl/api/system/deviceinfo")
        val hostInfo = rawHostInfo
            ?.takeIf { it.code == 200 }
            ?.body
            ?.let(::stripJsonPrefix)
            ?.takeIf { it.startsWith("{") || it.startsWith("[") }

        val extraProbes = mutableMapOf<String, String>()

        // 2. Huawei EchoLife probe (/asp/GetRandCount.asp returns a plain token string)
        val echoProbe = safePostEmptyNoRedirect(noRedirectClient, "$chosenBaseUrl/asp/GetRandCount.asp")
            ?: safeGetNoRedirect(noRedirectClient, "$chosenBaseUrl/asp/GetRandCount.asp")
        if (echoProbe != null && echoProbe.code == 200) {
            val cleanedToken = echoProbe.body.trim().removePrefix("\uFEFF").trim()
            if (cleanedToken.length in 8..128 &&
                !cleanedToken.contains("<html", ignoreCase = true) &&
                !cleanedToken.contains("<!doctype", ignoreCase = true) &&
                TOKEN_REGEX.matches(cleanedToken)
            ) {
                extraProbes["/asp/GetRandCount.asp"] = cleanedToken
            }
        }

        // 3. ZTE probes (strictly no redirect + must differ from root & contain explicit ZTE markers)
        val zteModernProbe = safeGetNoRedirect(noRedirectClient, "$chosenBaseUrl/common_page/login.lp")
        if (zteModernProbe != null &&
            zteModernProbe.code == 200 &&
            zteModernProbe.body.isNotBlank() &&
            zteModernProbe.body != rootBody &&
            ZTE_MODERN_MARKERS.any { zteModernProbe.body.contains(it, ignoreCase = true) }
        ) {
            extraProbes["/common_page/login.lp"] = zteModernProbe.body.take(2048)
        }

        val zteLegacyProbe = safeGetNoRedirect(noRedirectClient, "$chosenBaseUrl/getpage.gch")
        if (zteLegacyProbe != null &&
            zteLegacyProbe.code == 200 &&
            zteLegacyProbe.body.isNotBlank() &&
            zteLegacyProbe.body != rootBody &&
            ZTE_LEGACY_MARKERS.any { zteLegacyProbe.body.contains(it, ignoreCase = true) }
        ) {
            extraProbes["/getpage.gch"] = zteLegacyProbe.body.take(2048)
        }

        val title = extractTitle(rootBody)
        val fullBody = rootBody.take(65536)
        val snapshot = ProbeSnapshot(
            gatewayIp = gatewayIp,
            baseUrl = chosenBaseUrl,
            statusCode = statusCode,
            headers = headersMap,
            title = title,
            bodySnippet = fullBody,
            hostInfoBody = hostInfo?.take(2048),
            extraProbes = extraProbes
        )

        val matchedDriver = drivers.firstOrNull { it.matches(snapshot) }
        val pageModel = extractModelNameFromHtml(title, fullBody, hostInfo)

        val detected = if (matchedDriver != null) {
            val driverModel = matchedDriver.extractModelName(snapshot)
            val bestModel = if (pageModel != null && (driverModel.endsWith("EchoLife") || driverModel.endsWith("Router") || driverModel.endsWith("Series"))) {
                pageModel
            } else {
                driverModel
            }
            DetectedRouter(
                gatewayIp = gatewayIp,
                baseUrl = chosenBaseUrl,
                modelName = bestModel,
                manufacturer = matchedDriver.manufacturer,
                driverId = matchedDriver.id,
                isFallback = false,
                probeSnapshot = snapshot
            )
        } else {
            DetectedRouter(
                gatewayIp = gatewayIp,
                baseUrl = chosenBaseUrl,
                modelName = pageModel ?: title.ifBlank { "راوتر ($gatewayIp)" },
                manufacturer = headersMap["server"] ?: "غير محدد",
                driverId = FALLBACK_DRIVER_ID,
                isFallback = true,
                probeSnapshot = snapshot
            )
        }

        RouterResult.Success(detected)
    }

    private fun extractClientRedirectTarget(html: String, currentUrl: String): String? {
        val base = currentUrl.toHttpUrlOrNull() ?: return null
        val metaMatch = META_REFRESH_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
        val jsMatch = JS_REDIRECT_REGEX.find(html)?.groupValues?.getOrNull(3)?.trim()
            ?: JS_REPLACE_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()

        val rawTarget = (metaMatch ?: jsMatch)?.takeIf { it.isNotBlank() && it != "/" && it != "#" } ?: return null
        val resolved = base.resolve(rawTarget) ?: return null
        return if (resolved.host == base.host) resolved.toString() else null
    }

    private data class HttpProbeResponse(
        val code: Int,
        val headers: Map<String, String>,
        val body: String,
        val finalBaseUrl: String
    )

    private fun safeGetFollowRedirects(client: OkHttpClient, url: String): HttpProbeResponse? {
        return runCatching {
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).execute().use { response ->
                val headers = response.headers.toMultimap()
                    .mapKeys { it.key.lowercase() }
                    .mapValues { it.value.joinToString("; ") }
                val finalUrl = response.request.url
                val base = "${finalUrl.scheme}://${finalUrl.host}" +
                    if ((finalUrl.scheme == "http" && finalUrl.port != 80) || (finalUrl.scheme == "https" && finalUrl.port != 443)) {
                        ":${finalUrl.port}"
                    } else {
                        ""
                    }
                HttpProbeResponse(response.code, headers, response.body?.string().orEmpty(), base)
            }
        }.getOrNull()
    }

    private fun safeGetNoRedirect(client: OkHttpClient, url: String): HttpProbeResponse? {
        return runCatching {
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).execute().use { response ->
                val headers = response.headers.toMultimap()
                    .mapKeys { it.key.lowercase() }
                    .mapValues { it.value.joinToString("; ") }
                HttpProbeResponse(response.code, headers, response.body?.string().orEmpty(), url)
            }
        }.getOrNull()
    }

    private fun safePostEmptyNoRedirect(client: OkHttpClient, url: String): HttpProbeResponse? {
        return runCatching {
            val request = Request.Builder().url(url).post(ByteArray(0).toRequestBody(null)).build()
            client.newCall(request).execute().use { response ->
                val headers = response.headers.toMultimap()
                    .mapKeys { it.key.lowercase() }
                    .mapValues { it.value.joinToString("; ") }
                HttpProbeResponse(response.code, headers, response.body?.string().orEmpty(), url)
            }
        }.getOrNull()
    }

    private fun stripJsonPrefix(raw: String): String {
        return raw.trim()
            .removePrefix("while(1);")
            .removePrefix("/*")
            .removeSuffix("*/")
            .trim()
    }

    private fun extractTitle(html: String): String {
        val matches = TITLE_REGEX.findAll(html).map { it.groupValues[1].trim() }.filter { it.isNotBlank() }.toList()
        return matches.lastOrNull().orEmpty()
    }

    companion object {
        const val FALLBACK_DRIVER_ID = "fallback_webview"
        private val TITLE_REGEX = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val META_REFRESH_REGEX = Regex("""<meta[^>]*http-equiv=["']?refresh["']?[^>]*content=["'][^"']*url=([^"'>\s]+)""", RegexOption.IGNORE_CASE)
        private val JS_REDIRECT_REGEX = Regex("""(window|top|self|document)\.location(\.href)?\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val JS_REPLACE_REGEX = Regex("""location\.replace\(\s*["']([^"']+)["']\s*\)""", RegexOption.IGNORE_CASE)
        private val TOKEN_REGEX = Regex("^[A-Za-z0-9+/=._-]+$")
        private val ZTE_MODERN_MARKERS = listOf("_sessionTOKEN", "Frm_Logintoken", "login_token", "ZXHN", "H188A", "ajax_response_xml_root")
        private val ZTE_LEGACY_MARKERS = listOf("Frm_Logintoken", "getpage.gch", "ZXHN", "H108N", "H168N")
        private val JS_MODEL_VAR_REGEX = Regex("""(?:var\s+)?(?:ProductName|ModelName|DevType|DeviceName|g_szDeviceName)\s*[:=]\s*["']([^"'\r\n]{3,40})["']""", RegexOption.IGNORE_CASE)
        private val KNOWN_MODEL_REGEX = Regex("""(DN8245V-?\d*|DG8045|HG630\s*V?\d*|HG633|HG531\s*V?\d*|HG8245\w*|EG8145\w*|HG8145\w*|ZXHN\s*H\d+\w*|H168N|H188A|H108N|Archer\s*[\w-]+|TD-W\w+|VMG\d+\w*|DSL-\w+)""", RegexOption.IGNORE_CASE)
        private val GENERIC_TITLES = setOf("login", "router", "index", "home", "welcome", "gateway", "web")
        private val SSL_PORT_REGEX = Regex("""var\s+SSLPort\s*=\s*['"](\d+)['"]""", RegexOption.IGNORE_CASE)

        fun extractJsHttpsUpgradeBase(html: String, gatewayIp: String): String? {
            if (!html.contains("SSLPort", ignoreCase = true) ||
                (!html.contains("SSLHostIp", ignoreCase = true) && !html.contains("https://", ignoreCase = true))
            ) {
                return null
            }
            val port = SSL_PORT_REGEX.find(html)?.groupValues?.getOrNull(1) ?: "443"
            val hostOnly = gatewayIp.substringBefore(':')
            return if (port == "443") "https://$hostOnly" else "https://$hostOnly:$port"
        }

        fun extractModelNameFromHtml(title: String, html: String, hostInfo: String? = null): String? {
            val combined = "$title\n$html\n${hostInfo.orEmpty()}"
            val knownMatch = KNOWN_MODEL_REGEX.find(combined)?.value?.trim()
            if (!knownMatch.isNullOrBlank()) {
                return when {
                    knownMatch.startsWith("DN", true) || knownMatch.startsWith("DG", true) ||
                        knownMatch.startsWith("HG", true) || knownMatch.startsWith("EG", true) -> "Huawei ${knownMatch.uppercase()}"
                    knownMatch.startsWith("H1", true) || knownMatch.startsWith("ZXHN", true) -> "ZTE ${knownMatch.uppercase()}"
                    knownMatch.startsWith("Archer", true) || knownMatch.startsWith("TD-", true) -> "TP-Link $knownMatch"
                    else -> knownMatch
                }
            }

            val jsVar = JS_MODEL_VAR_REGEX.find(combined)?.groupValues?.getOrNull(1)?.trim()
            if (!jsVar.isNullOrBlank() && jsVar.lowercase() !in GENERIC_TITLES) {
                return jsVar
            }

            val cleanTitle = title.trim()
            if (cleanTitle.isNotBlank() && cleanTitle.lowercase() !in GENERIC_TITLES) {
                return cleanTitle
            }
            return null
        }

        /**
         * Produces a sanitized diagnostic report (zero passwords/tokens/cookies)
         * so friends with unsupported older routers can share fingerprints for adding native drivers.
         */
        fun buildSanitizedDiagnosticReport(
            detected: DetectedRouter,
            driverDebugTrace: String? = null
        ): String {
            val p = detected.probeSnapshot
            val safeHeaders = p.headers
                .filterKeys { it !in setOf("set-cookie", "cookie", "authorization") }
                .entries
                .joinToString("\n") { "  ${it.key}: ${it.value}" }

            return buildString {
                appendLine("=== Gemeli Router Diagnostic (No Credentials) ===")
                appendLine("Gateway: ${detected.gatewayIp}")
                appendLine("BaseUrl: ${detected.baseUrl}")
                appendLine("MatchedDriver: ${detected.driverId} (fallback=${detected.isFallback})")
                appendLine("DetectedModel: ${detected.modelName}")
                appendLine("StatusCode: ${p.statusCode}")
                appendLine("Title: ${p.title}")
                appendLine("SafeHeaders:")
                appendLine(safeHeaders)
                if (!p.hostInfoBody.isNullOrBlank()) {
                    appendLine("HostInfoSnippet:")
                    appendLine(p.hostInfoBody.take(600))
                }
                if (p.extraProbes.isNotEmpty()) {
                    appendLine("ExtraPaths: ${p.extraProbes.keys.joinToString(", ")}")
                }
                if (!driverDebugTrace.isNullOrBlank()) {
                    appendLine("DriverTrace:")
                    appendLine(driverDebugTrace)
                }
                appendLine("BodyMarkersSnippet:")
                appendLine(p.bodySnippet.take(1200))
            }
        }
    }
}
