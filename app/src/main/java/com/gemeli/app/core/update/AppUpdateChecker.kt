package com.gemeli.app.core.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AppUpdateInfo(
    val versionName: String,
    val versionCode: Int? = null,
    val releaseNotes: String = "",
    val downloadUrl: String,
    val isForced: Boolean = false
)

/**
 * 100% free update source configuration:
 * - Set [GITHUB_REPO] to `"<username>/<repo>"` to check GitHub Releases automatically for free.
 * - Or set [CUSTOM_MANIFEST_URL] to a static `update.json` HTTPS URL (e.g. GitHub Pages / Raw).
 */
object UpdateConfig {
    const val GITHUB_REPO: String = "ahmedgemeelgit/Gemeli"
    const val CUSTOM_MANIFEST_URL: String = ""

    fun resolvedEndpoint(): String? {
        val custom = CUSTOM_MANIFEST_URL.trim()
        if (custom.isNotBlank()) return custom
        val repo = GITHUB_REPO.trim().trim('/').removeSuffix(".git")
        return repo.takeIf { it.isNotBlank() }?.let {
            "https://api.github.com/repos/$it/releases/latest"
        }
    }
}

/**
 * Isolated update checker using its own OkHttpClient (no router cookies or credentials).
 */
class AppUpdateChecker(
    private val client: OkHttpClient = defaultClient()
) {

    fun hasInternet(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    suspend fun checkForUpdate(
        currentVersionName: String,
        currentVersionCode: Int,
        endpointUrl: String? = UpdateConfig.resolvedEndpoint()
    ): AppUpdateInfo? = withContext(Dispatchers.IO) {
        val targetUrl = endpointUrl?.trim()?.takeIf { it.isNotBlank() } ?: return@withContext null
        val body = runCatching {
            val req = Request.Builder()
                .url(targetUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Gemeli-Android")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        }.getOrNull() ?: return@withContext null

        val info = parseUpdateResponse(body) ?: return@withContext null
        if (isNewerVersion(info.versionName, info.versionCode, currentVersionName, currentVersionCode)) {
            info
        } else {
            null
        }
    }

    companion object {
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()

        internal fun parseUpdateResponse(rawJson: String): AppUpdateInfo? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val obj = JSONObject(rawJson)
                if (obj.has("tag_name")) {
                    val tag = obj.optString("tag_name", "").trim()
                    val cleanVersion = tag.removePrefix("v").removePrefix("V").ifBlank { return@runCatching null }
                    val notes = obj.optString("body", "").trim()
                    val htmlUrl = obj.optString("html_url", "").trim()
                    var apkUrl: String? = null
                    val assets = obj.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val assetName = asset.optString("name", "")
                            val dl = asset.optString("browser_download_url", "").trim()
                            if (assetName.endsWith(".apk", ignoreCase = true) &&
                                dl.startsWith("https://", ignoreCase = true)
                            ) {
                                apkUrl = dl
                                break
                            }
                        }
                    }
                    val finalUrl = apkUrl ?: htmlUrl.takeIf { it.startsWith("https://", ignoreCase = true) }
                        ?: return@runCatching null
                    AppUpdateInfo(
                        versionName = cleanVersion,
                        versionCode = null,
                        releaseNotes = notes,
                        downloadUrl = finalUrl,
                        isForced = false
                    )
                } else {
                    val verName = obj.optString("versionName", "")
                        .trim()
                        .removePrefix("v")
                        .removePrefix("V")
                        .ifBlank { return@runCatching null }
                    val verCode = if (obj.has("versionCode")) obj.optInt("versionCode") else null
                    val notes = obj.optString("releaseNotes", "").trim()
                    val dl = obj.optString("downloadUrl", "").trim()
                    if (!dl.startsWith("https://", ignoreCase = true)) return@runCatching null
                    val forced = obj.optBoolean("isForced", false)
                    AppUpdateInfo(
                        versionName = verName,
                        versionCode = verCode,
                        releaseNotes = notes,
                        downloadUrl = dl,
                        isForced = forced
                    )
                }
            }.getOrNull()
        }

        internal fun isNewerVersion(
            remoteVersionName: String,
            remoteVersionCode: Int?,
            currentVersionName: String,
            currentVersionCode: Int
        ): Boolean {
            if (remoteVersionCode != null) {
                return remoteVersionCode > currentVersionCode
            }
            val remoteParts = normalizeSemver(remoteVersionName)
            val currentParts = normalizeSemver(currentVersionName)
            if (remoteParts.isEmpty() || currentParts.isEmpty()) return false
            val maxLen = maxOf(remoteParts.size, currentParts.size)
            for (i in 0 until maxLen) {
                val r = remoteParts.getOrElse(i) { 0 }
                val c = currentParts.getOrElse(i) { 0 }
                if (r != c) return r > c
            }
            return false
        }

        private fun normalizeSemver(version: String): List<Int> {
            val cleaned = version.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore('-')
                .substringBefore('+')
            return cleaned.split('.')
                .mapNotNull { part -> part.trim().toIntOrNull() }
        }
    }
}
