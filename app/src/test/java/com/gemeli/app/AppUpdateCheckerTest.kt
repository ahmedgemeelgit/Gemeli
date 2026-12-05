package com.gemeli.app

import com.gemeli.app.core.update.AppUpdateChecker
import com.gemeli.app.core.update.UpdateConfig
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class AppUpdateCheckerTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun isNewerVersion_handlesSemverAndVersionCode() {
        assertTrue(AppUpdateChecker.isNewerVersion("1.1.0", null, "1.0.0", 1))
        assertTrue(AppUpdateChecker.isNewerVersion("v1.0.2", null, "1.0.0", 1))
        assertFalse(AppUpdateChecker.isNewerVersion("1.0.0", null, "1.0.0", 1))
        assertFalse(AppUpdateChecker.isNewerVersion("0.9.9", null, "1.0.0", 1))
        assertTrue(AppUpdateChecker.isNewerVersion("1.0.0", 2, "1.0.0", 1))
        assertFalse(AppUpdateChecker.isNewerVersion("1.2.0", 1, "1.0.0", 1))
    }

    @Test
    fun parseUpdateResponse_picksApkAssetFromGithubRelease() {
        val githubJson = """
            {
              "tag_name": "v1.2.0",
              "body": "تحسين دعم راوترات WE",
              "html_url": "https://github.com/user/gemeli/releases/tag/v1.2.0",
              "assets": [
                {
                  "name": "Gemeli-v1.2.0.apk",
                  "browser_download_url": "https://github.com/user/gemeli/releases/download/v1.2.0/Gemeli-v1.2.0.apk"
                }
              ]
            }
        """.trimIndent()

        val parsed = AppUpdateChecker.parseUpdateResponse(githubJson)
        assertNotNull(parsed)
        assertEquals("1.2.0", parsed?.versionName)
        assertEquals("تحسين دعم راوترات WE", parsed?.releaseNotes)
        assertEquals(
            "https://github.com/user/gemeli/releases/download/v1.2.0/Gemeli-v1.2.0.apk",
            parsed?.downloadUrl
        )
        assertFalse(parsed?.isForced ?: true)
    }

    @Test
    fun parseUpdateResponse_parsesCustomManifestAndRejectsInsecureHttp() {
        val customHttps = """
            {
              "versionName": "1.3.0",
              "versionCode": 4,
              "releaseNotes": "تحديث جديد",
              "downloadUrl": "https://example.com/gemeli.apk",
              "isForced": true
            }
        """.trimIndent()
        val parsed = AppUpdateChecker.parseUpdateResponse(customHttps)
        assertNotNull(parsed)
        assertEquals("1.3.0", parsed?.versionName)
        assertEquals(4, parsed?.versionCode)
        assertTrue(parsed?.isForced ?: false)

        val insecureHttp = customHttps.replace("https://example.com", "http://example.com")
        assertNull(AppUpdateChecker.parseUpdateResponse(insecureHttp))
    }

    @Test
    fun checkForUpdate_fetchesFromEndpointAndFiltersOlderOrEqualVersions() = runTest {
        val githubJson = """
            {
              "tag_name": "v1.1.0",
              "body": "إصلاح عدد المستخدمين",
              "html_url": "https://github.com/user/gemeli/releases/tag/v1.1.0",
              "assets": [
                {
                  "name": "app-release.apk",
                  "browser_download_url": "https://github.com/user/gemeli/releases/download/v1.1.0/app-release.apk"
                }
              ]
            }
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(githubJson))
        server.enqueue(MockResponse().setResponseCode(200).setBody(githubJson))

        val checker = AppUpdateChecker(OkHttpClient())
        val endpoint = "http://127.0.0.1:${server.port}/releases/latest"

        val newer = checker.checkForUpdate("1.0.0", 1, endpoint)
        assertNotNull(newer)
        assertEquals("1.1.0", newer?.versionName)

        val same = checker.checkForUpdate("1.1.0", 2, endpoint)
        assertNull(same)
    }

    @Test
    fun updateConfig_resolvesConfiguredGithubReleasesEndpoint() {
        assertEquals(
            "https://api.github.com/repos/ahmedgemeelgit/Gemeli/releases/latest",
            UpdateConfig.resolvedEndpoint()
        )
    }
}
