package com.gemeli.app

import com.gemeli.app.core.network.RouterHttpClientFactory
import com.gemeli.app.data.drivers.DriverRegistry
import com.gemeli.app.domain.router.RouterDetector
import com.gemeli.app.domain.router.RouterResult
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class RouterDetectorTest {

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
    fun `detects Huawei EchoLife DN8245V-56 and ignores ZTE redirect`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/" -> MockResponse().setResponseCode(200)
                        .setBody("""<html><script>window.location="/login.asp";</script></html>""")
                    "/login.asp" -> MockResponse().setResponseCode(200)
                        .setBody("""<html><title>DN8245V-56</title><script>var ProductName='DN8245V-56';</script></html>""")
                    "/asp/GetRandCount.asp" -> MockResponse().setResponseCode(200)
                        .setBody("a1b2c3d4e5f6g7h8i9j0")
                    "/common_page/login.lp" -> MockResponse().setResponseCode(302)
                        .addHeader("Location", "/")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val detector = createDetectorWithLoopback()
        val client = RouterHttpClientFactory.create(allowedGatewayHost = "127.0.0.1", allowLoopbackForTest = true)
        val probe = detector.detect("127.0.0.1:${server.port}", client)
        assertTrue("Expected Success but got $probe", probe is RouterResult.Success)
        val detected = (probe as RouterResult.Success).data
        assertFalse(detected.isFallback)
        assertEquals("huawei_echolife", detected.driverId)
        assertEquals("Huawei DN8245V-56", detected.modelName)
    }

    @Test
    fun `detects Huawei DG8045 via HostInfo endpoint`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/" -> MockResponse().setResponseCode(200).setBody("<html><title>Huawei Home Gateway</title></html>")
                    "/api/system/HostInfo" -> MockResponse().setResponseCode(200).setBody("""{"ProductName":"DG8045","Manufacturer":"Huawei"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val detector = createDetectorWithLoopback()
        val client = RouterHttpClientFactory.create(allowedGatewayHost = "127.0.0.1", allowLoopbackForTest = true)
        val probe = detector.detect("127.0.0.1:${server.port}", client)
        assertTrue("Expected Success but got $probe", probe is RouterResult.Success)
        val detected = (probe as RouterResult.Success).data
        assertFalse(detected.isFallback)
        assertEquals("huawei_modern", detected.driverId)
        assertEquals("Huawei DG8045", detected.modelName)
    }

    @Test
    fun `detects Huawei legacy HG630 V2`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/" -> MockResponse().setResponseCode(200).setBody("<html><title>HG630 V2</title></html>")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val detector = createDetectorWithLoopback()
        val client = RouterHttpClientFactory.create(allowedGatewayHost = "127.0.0.1", allowLoopbackForTest = true)
        val probe = detector.detect("127.0.0.1:${server.port}", client)
        assertTrue("Expected Success but got $probe", probe is RouterResult.Success)
        val detected = (probe as RouterResult.Success).data
        assertFalse(detected.isFallback)
        assertEquals("huawei_legacy", detected.driverId)
    }

    @Test
    fun `detects ZTE modern via common_page login lp`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/" -> MockResponse().setResponseCode(200).setBody("<html><title>ZXHN H168N</title></html>")
                    "/common_page/login.lp" -> MockResponse().setResponseCode(200).setBody("var _sessionTOKEN='abc';")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val detector = createDetectorWithLoopback()
        val client = RouterHttpClientFactory.create(allowedGatewayHost = "127.0.0.1", allowLoopbackForTest = true)
        val probe = detector.detect("127.0.0.1:${server.port}", client)
        assertTrue("Expected Success but got $probe", probe is RouterResult.Success)
        val detected = (probe as RouterResult.Success).data
        assertFalse(detected.isFallback)
        assertEquals("zte_modern", detected.driverId)
    }

    @Test
    fun `falls back to smart webview when router is unrecognized`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/" -> MockResponse().setResponseCode(200).setBody("<html><title>Custom Unknown Router</title></html>")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val detector = createDetectorWithLoopback()
        val client = RouterHttpClientFactory.create(allowedGatewayHost = "127.0.0.1", allowLoopbackForTest = true)
        val probe = detector.detect("127.0.0.1:${server.port}", client)
        assertTrue("Expected Success but got $probe", probe is RouterResult.Success)
        val detected = (probe as RouterResult.Success).data
        assertTrue(detected.isFallback)
        assertEquals(RouterDetector.FALLBACK_DRIVER_ID, detected.driverId)
    }

    @Test
    fun `extracts HTTPS upgrade URL from Huawei SSLPort redirector`() {
        val html = """
            <script>
            var SSLPort ='443';
            var SSLHostIp ='192\x2e168\x2e1\x2e1';
            </script>
        """.trimIndent()
        assertEquals(
            "https://192.168.1.1",
            RouterDetector.extractJsHttpsUpgradeBase(html, "192.168.1.1")
        )
    }

    @Test
    fun `prefers healthy HTTPS when HTTP returns 403 error`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/" -> MockResponse().setResponseCode(403).setBody("")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val detector = createDetectorWithLoopback()
        val client = RouterHttpClientFactory.create(allowedGatewayHost = "127.0.0.1", allowLoopbackForTest = true)
        val probe = detector.detect("127.0.0.1:${server.port}", client)
        assertTrue("Expected Success fallback even on 403 HTTP, got $probe", probe is RouterResult.Success)
        val detected = (probe as RouterResult.Success).data
        assertTrue(detected.isFallback)
    }

    private fun createDetectorWithLoopback(): RouterDetector {
        return RouterDetector(DriverRegistry.createNativeDrivers())
    }
}
