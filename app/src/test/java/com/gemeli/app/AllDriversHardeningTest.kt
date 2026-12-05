package com.gemeli.app

import com.gemeli.app.core.network.RouterHttpClientFactory
import com.gemeli.app.data.drivers.DriverRegistry
import com.gemeli.app.data.drivers.HuaweiEchoLifeDriver
import com.gemeli.app.data.drivers.HuaweiLegacyDriver
import com.gemeli.app.data.drivers.HuaweiModernDriver
import com.gemeli.app.data.drivers.TpLinkDriver
import com.gemeli.app.data.drivers.ZteLegacyDriver
import com.gemeli.app.data.drivers.ZteModernDriver
import com.gemeli.app.domain.router.ModelSupportTier
import com.gemeli.app.domain.router.RouterCatalog
import com.gemeli.app.domain.router.RouterResult
import com.gemeli.app.domain.router.WifiBand
import com.gemeli.app.domain.router.WifiBandConfig
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class AllDriversHardeningTest {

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

    private fun baseUrl(): String = "http://127.0.0.1:${server.port}"

    private fun testClient() =
        RouterHttpClientFactory.create(allowedGatewayHost = "127.0.0.1", allowLoopbackForTest = true)

    @Test
    fun echoLife_readsSimpleWifi_reloginsOnExpiredUpdate_andDistinguishesRebootStatus() = runTest {
        var sessionValid = false
        var expireNextWlanGet = false
        var dropNextReboot = false

        val simpleWifiHtml = """
            <html><head><script>
            function stWlan(domain,ssid,enable,X_HW_ServeType,SsidAdvertisementEnabled,AssociateNum,RFBand){
                this.domain=domain;this.ssid=ssid;this.enable=enable;this.SsidAdvertisementEnabled=SsidAdvertisementEnabled;this.AssociateNum=AssociateNum;this.RFBand=RFBand;
            }
            function stPreSharedKey(domain,idx,PreSharedKey){this.domain=domain;this.PreSharedKey=PreSharedKey;}
            var WlanInfo = new Array(new stWlan('InternetGatewayDevice.LANDevice.1.WLANConfiguration.1','HomeNet','1','0','1','16','2.4GHz'), null);
            var wpaPskKey = new Array(new stPreSharedKey('InternetGatewayDevice.LANDevice.1.WLANConfiguration.1.PreSharedKey.1','1','pass1234'), null);
            </script></head>
            <body><input type="hidden" name="hwonttoken" value="tok1234567890abcd" /></body></html>
        """.trimIndent()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/" -> MockResponse().setResponseCode(200).setBody("<html>EchoLife</html>")
                    p.startsWith("/asp/GetRandCount.asp") -> MockResponse().setResponseCode(200).setBody("rand12345")
                    p == "/login.cgi" -> {
                        sessionValid = true
                        MockResponse().setResponseCode(200).setBody("ok")
                    }
                    p == "/html/amp/wlanbasic/simplewificfg.asp" -> {
                        if (!sessionValid || expireNextWlanGet) {
                            expireNextWlanGet = false
                            sessionValid = false
                            MockResponse().setResponseCode(403).setBody("GetRandCount.asp login.cgi")
                        } else {
                            MockResponse().setResponseCode(200).setBody(simpleWifiHtml)
                        }
                    }
                    p.startsWith("/html/amp/wlanbasic/WlanBasic.asp") -> MockResponse().setResponseCode(404)
                    p.startsWith("/html/amp/wlanbasic/set.cgi") -> {
                        if (!sessionValid) MockResponse().setResponseCode(403)
                        else MockResponse().setResponseCode(200).setBody("ErrCode=0")
                    }
                    p == "/html/ssmp/reset/reset.asp" -> {
                        if (!sessionValid) MockResponse().setResponseCode(403)
                        else MockResponse().setResponseCode(200).setBody("""<input type="hidden" id="hwonttoken" value="resetTok12345678" />""")
                    }
                    p.startsWith("/html/ssmp/reset/set.cgi") -> {
                        if (dropNextReboot) {
                            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                        } else {
                            MockResponse().setResponseCode(403).setBody("denied")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val driver = HuaweiEchoLifeDriver()
        val client = testClient()
        assertTrue(driver.login(baseUrl(), client, "admin", "secret") is RouterResult.Success)

        val wifiRes = driver.getWifiConfigs()
        assertTrue("Expected Success but got $wifiRes", wifiRes is RouterResult.Success)
        val cfg = (wifiRes as RouterResult.Success).data.first()
        assertEquals("HomeNet", cfg.ssid)

        // Simulate session expiration before saving updated SSID
        expireNextWlanGet = true
        val saveRes = driver.updateWifiConfig(cfg.copy(ssid = "NewHome"))
        assertTrue("Expected auto-relogin save Success but got $saveRes", saveRes is RouterResult.Success)

        // HTTP 403 on reboot must return Error, not fake Success
        val rebootRejected = driver.reboot()
        assertTrue("Expected Error on HTTP 403 reboot, got $rebootRejected", rebootRejected is RouterResult.Error)

        // Socket drop mid-reboot means router began rebooting
        dropNextReboot = true
        val rebootDisconnect = driver.reboot()
        assertTrue("Expected Success on reboot disconnect, got $rebootDisconnect", rebootDisconnect is RouterResult.Success)
    }

    @Test
    fun huaweiModern_reloginsOn403_dedupsMacs_andValidatesReboot() = runTest {
        var expired = false
        var allowReboot = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/html/index.html", "/" -> MockResponse().setResponseCode(200)
                        .setBody("""<meta name="csrf_param" content="p1" /><meta name="csrf_token" content="t1" />""")
                    "/api/system/user_login_nonce" -> MockResponse().setResponseCode(404)
                    "/api/system/user_login" -> {
                        expired = false
                        MockResponse().setResponseCode(200)
                            .setBody("""{"err":0,"errorCategory":"ok","csrf":{"csrf_param":"p2","csrf_token":"t2"}}""")
                    }
                    "/api/ntwk/wlanconfig" -> {
                        if (request.method == "GET") {
                            MockResponse().setResponseCode(200).setBody(
                                """{"wlans":[{"Frequency":"2.4GHz","Ssid":"ModernNet","Key":"pass9999","SsidAdvertisementEnabled":true,"MaxAssociateNum":12,"Enable":true}]}"""
                            )
                        } else if (expired) {
                            MockResponse().setResponseCode(403).setBody("""{"err":100001,"errorCategory":"csrf"}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"err":0,"errorCategory":"ok"}""")
                        }
                    }
                    "/api/system/HostInfo" -> MockResponse().setResponseCode(200).setBody(
                        """{"hosts":[{"Active":true,"HostName":"PhoneA","IPAddress":"192.168.1.5","MACAddress":"aa:bb:cc:11:22:33"},{"Active":true,"HostName":"","IPAddress":"—","MACAddress":"AA:BB:CC:11:22:33"}]}"""
                    )
                    "/api/service/reboot.cgi" -> {
                        if (allowReboot) MockResponse().setResponseCode(200).setBody("""{"err":0}""")
                        else MockResponse().setResponseCode(403).setBody("""{"err":1}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val driver = HuaweiModernDriver()
        val client = testClient()
        assertTrue(driver.login(baseUrl(), client, "admin", "secret") is RouterResult.Success)

        val wifi = driver.getWifiConfigs() as RouterResult.Success
        assertEquals("ModernNet", wifi.data.first().ssid)

        val devices = driver.getConnectedDevices() as RouterResult.Success
        assertEquals(1, devices.data.size)
        assertEquals("PhoneA", devices.data[0].name)

        expired = true
        val save = driver.updateWifiConfig(wifi.data.first().copy(ssid = "ModernNet2"))
        assertTrue("Expected auto-relogin save Success but got $save", save is RouterResult.Success)

        assertTrue(driver.reboot() is RouterResult.Error)
        allowReboot = true
        assertTrue(driver.reboot() is RouterResult.Success)
    }

    @Test
    fun huaweiLegacy_rejectsErrNonZeroLogin_handlesDisconnectSave_andRejects403Reboot() = runTest {
        var rejectLogin = true

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/" -> MockResponse().setResponseCode(200)
                        .setBody("""<meta name="csrf_param" content="cp" /><meta name="csrf_token" content="ct" />""")
                    "/api/system/user_login" -> {
                        if (rejectLogin) {
                            MockResponse().setResponseCode(200).setBody("""{"err":1}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"err":0,"errorCategory":"ok"}""")
                        }
                    }
                    "/api/ntwk/wlanconfig" -> {
                        if (request.method == "GET") {
                            MockResponse().setResponseCode(200)
                                .setBody("""[{"Enable":true,"Ssid":"LegacyNet","Key":"pass1234","SsidAdvertisementEnabled":true,"MaxAssociateNum":8}]""")
                        } else {
                            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                        }
                    }
                    "/api/system/reboot", "/api/service/reboot.cgi" ->
                        MockResponse().setResponseCode(403).setBody("""{"err":1}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val driver = HuaweiLegacyDriver()
        val client = testClient()

        // Regression check for fixed login validation bug
        assertTrue(driver.login(baseUrl(), client, "admin", "wrong") is RouterResult.Error)

        rejectLogin = false
        assertTrue(driver.login(baseUrl(), client, "admin", "secret") is RouterResult.Success)

        val wifi = driver.getWifiConfigs() as RouterResult.Success
        assertEquals("LegacyNet", wifi.data.first().ssid)

        // Disconnect during Wi-Fi change POST should succeed
        assertTrue(driver.updateWifiConfig(wifi.data.first().copy(ssid = "LegacyNet2")) is RouterResult.Success)
        assertTrue(driver.reboot() is RouterResult.Error)
    }

    @Test
    fun zteModern_reloginsOnSessionExpiry_dedupsDevices_andRejects403Reboot() = runTest {
        var authed = false
        var expireNextPost = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/common_page/login.lp" -> MockResponse().setResponseCode(200).setBody("Frm_Logintoken='12'")
                    p == "/?_type=loginData&_tag=login_token" -> MockResponse().setResponseCode(200).setBody("<ajax_response_xml_root>rand9</ajax_response_xml_root>")
                    p == "/" && request.method == "POST" -> {
                        authed = true
                        MockResponse().setResponseCode(200).setBody("var _sessionTOKEN = 'zteTok123';")
                    }
                    p == "/?_type=menuData&_tag=wlan_basic_lua.lua" && request.method == "GET" -> {
                        MockResponse().setResponseCode(200).setBody(
                            "<ajax_response_xml_root><ESSID>ZteHome</ESSID><KeyPassphrase>ztepass1</KeyPassphrase><ESSIDHideEnable>0</ESSIDHideEnable><MaxUserNum>16</MaxUserNum></ajax_response_xml_root>"
                        )
                    }
                    p == "/?_type=menuData&_tag=wlan_basic_lua.lua" && request.method == "POST" -> {
                        if (!authed || expireNextPost) {
                            expireNextPost = false
                            authed = false
                            MockResponse().setResponseCode(200).setBody("Frm_Logintoken='99'")
                        } else {
                            MockResponse().setResponseCode(200).setBody("<IF_ERRORID>0</IF_ERRORID>")
                        }
                    }
                    p == "/?_type=menuData&_tag=lan_clients_lua.lua" -> MockResponse().setResponseCode(200).setBody(
                        "<root><HostName>Laptop</HostName><IPAddress>192.168.1.10</IPAddress><MACAddress>11:22:33:44:55:66</MACAddress>" +
                            "<HostName></HostName><IPAddress>—</IPAddress><MACAddress>11:22:33:44:55:66</MACAddress></root>"
                    )
                    p == "/?_type=menuData&_tag=dev_mgt_lua.lua" -> MockResponse().setResponseCode(403)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val driver = ZteModernDriver()
        val client = testClient()
        assertTrue(driver.login(baseUrl(), client, "admin", "secret") is RouterResult.Success)

        val wifi = driver.getWifiConfigs() as RouterResult.Success
        assertEquals("ZteHome", wifi.data.first().ssid)

        val devices = driver.getConnectedDevices() as RouterResult.Success
        assertEquals(1, devices.data.size)

        expireNextPost = true
        assertTrue(driver.updateWifiConfig(wifi.data.first().copy(ssid = "ZteHome2")) is RouterResult.Success)
        assertTrue(driver.reboot() is RouterResult.Error)
    }

    @Test
    fun zteLegacy_reloginsOnExpiredPage_andRejects403Reboot() = runTest {
        var expireNextSave = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/" && request.method == "GET" -> MockResponse().setResponseCode(200).setBody("Frm_Logintoken='55'")
                    p == "/" && request.method == "POST" -> MockResponse().setResponseCode(200).setBody("top_menu getpage.gch")
                    p == "/getpage.gch?pid=1002&nextpage=net_wlan_conf_t.gch" && request.method == "GET" ->
                        MockResponse().setResponseCode(200).setBody("""ESSID="ZteOld";KeyPassphrase="oldpass1";ESSIDHideEnable="0";MaxUserNum="10";""")
                    p == "/getpage.gch?pid=1002&nextpage=net_wlan_conf_t.gch" && request.method == "POST" -> {
                        if (expireNextSave) {
                            expireNextSave = false
                            MockResponse().setResponseCode(200).setBody("Frm_Logintoken='77'")
                        } else {
                            MockResponse().setResponseCode(200).setBody("saved_ok")
                        }
                    }
                    p == "/getpage.gch?pid=1002&nextpage=manager_dev_conf_t.gch" ->
                        MockResponse().setResponseCode(403)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val driver = ZteLegacyDriver()
        val client = testClient()
        assertTrue(driver.login(baseUrl(), client, "admin", "secret") is RouterResult.Success)

        val wifi = driver.getWifiConfigs() as RouterResult.Success
        assertEquals("ZteOld", wifi.data.first().ssid)

        expireNextSave = true
        assertTrue(driver.updateWifiConfig(wifi.data.first().copy(ssid = "ZteOld2")) is RouterResult.Success)
        assertTrue(driver.reboot() is RouterResult.Error)
    }

    @Test
    fun zteLegacy_doesNotSendCredentialsWhenLoginPageIsUnavailable() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))

        val result = ZteLegacyDriver().login(baseUrl(), testClient(), "admin", "secret")

        assertEquals(ZteLegacyDriver.LOGIN_PAGE_UNREACHABLE, (result as RouterResult.Error).technicalDetail)
        assertEquals(1, server.requestCount)
        assertEquals("GET", server.takeRequest().method)
    }

    @Test
    fun zteLegacy_followsLoginPageAndReadsTheAuthenticatedWifiFields() = runTest {
        server.enqueue(MockResponse().setBody("""<script>location.replace('/login.gch')</script>"""))
        server.enqueue(MockResponse().setBody("""
            <form action="/authenticate.gch" method="post">
                <input value="55" name="Frm_Logintoken">
                <input name="Username">
                <input name="Password" type="password">
            </form>
        """.trimIndent()))
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=fixture; Path=/")
            .setBody("""<script>location.replace('/home.gch')</script>"""))
        server.enqueue(MockResponse().setBody("top_menu"))
        server.enqueue(MockResponse().setBody("""
            <input name="BackupESSID" value="Wrong network">
            <input value="True &amp; Active" name="ESSID">
            <input name="KeyPassphrase" value="********">
            <a href="getpage.gch?pid=1002&amp;nextpage=net_wlan_security_t.gch">Security</a>
        """.trimIndent()))
        server.enqueue(MockResponse().setBody("""
            <input name="ESSID" value="True &amp; Active">
            <input name="PreSharedKey" value="fixture'key">
        """.trimIndent()))
        server.enqueue(MockResponse().setBody("""
            <p>The gateway is 192.168.1.1</p>
            <tr><td>192.168.1.12</td><td>12:23:34:45:56:67</td></tr>
            <tr><td>192.168.1.24</td><td>12:23:34:45:56:68</td></tr>
        """.trimIndent()))

        val driver = ZteLegacyDriver()
        assertTrue(driver.login(baseUrl(), testClient(), "admin", "fixture-admin") is RouterResult.Success)
        val wifi = driver.getWifiConfigs() as RouterResult.Success
        assertEquals("True & Active", wifi.data.single().ssid)
        assertEquals("fixture'key", wifi.data.single().password)
        val devices = driver.getConnectedDevices() as RouterResult.Success
        assertEquals(listOf("192.168.1.12", "192.168.1.24"), devices.data.map { it.ipAddress })

        assertEquals("/", server.takeRequest().path)
        assertEquals("/login.gch", server.takeRequest().path)
        val login = server.takeRequest()
        assertEquals("/authenticate.gch", login.path)
        assertEquals("POST", login.method)
        assertTrue(login.body.readUtf8().contains("Frm_Logintoken=55"))
        assertEquals("/home.gch", server.takeRequest().path)
        val wlan = server.takeRequest()
        assertEquals("session=fixture", wlan.getHeader("Cookie"))
        assertTrue(wlan.path.orEmpty().contains("net_wlan_conf_t.gch"))
        assertTrue(server.takeRequest().path.orEmpty().contains("net_wlan_security_t.gch"))
        assertTrue(driver.getDebugSummary().contains("HTTP 200"))
        assertTrue(!driver.getDebugSummary().contains("fixture"))
    }

    @Test
    fun zteLegacy_rejectsAnUnconfirmedLoginEvenWhenTheBodyMentionsGetpage() = runTest {
        server.enqueue(MockResponse().setBody("Frm_Logintoken='55'"))
        server.enqueue(MockResponse().setBody("Public error page for getpage.gch"))

        val result = ZteLegacyDriver().login(baseUrl(), testClient(), "admin", "fixture-admin")

        assertTrue(result is RouterResult.Error)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun tpLink_dedupsDevices_andValidatesRebootHttpCode() = runTest {
        var allowReboot = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/userRpm/StatusRpm.htm" -> MockResponse().setResponseCode(200).setBody("status")
                    "/userRpm/WlanNetworkRpm.htm" -> MockResponse().setResponseCode(200)
                        .setBody("""var wlanPara = new Array(1, "TpHome", 6);""")
                    "/userRpm/AssignedIpAddrListRpm.htm" -> MockResponse().setResponseCode(200)
                        .setBody("AA-BB-CC-DD-EE-01 192.168.0.100 aa-bb-cc-dd-ee-01 192.168.0.100")
                    "/userRpm/SysRebootRpm.htm?Reboot=Reboot" -> {
                        if (allowReboot) MockResponse().setResponseCode(200).setBody("rebooting")
                        else MockResponse().setResponseCode(401)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val driver = TpLinkDriver()
        val client = testClient()
        assertTrue(driver.login(baseUrl(), client, "admin", "admin") is RouterResult.Success)

        val wifi = driver.getWifiConfigs() as RouterResult.Success
        assertEquals("TpHome", wifi.data.first().ssid)

        val devices = driver.getConnectedDevices() as RouterResult.Success
        assertEquals(1, devices.data.size)

        assertTrue(driver.reboot() is RouterResult.Error)
        allowReboot = true
        assertTrue(driver.reboot() is RouterResult.Success)
    }

    @Test
    fun routerCatalog_mapsEveryNativeDriverAndMarksVerifiedModel() {
        val nativeIds = DriverRegistry.createNativeDrivers().map { it.id }.toSet()
        for (option in RouterCatalog.allModels) {
            if (!option.isFallback) {
                assertTrue(
                    "Model ${option.modelId} references unknown driver ${option.driverId}",
                    option.driverId in nativeIds
                )
            }
        }
        val dn8245 = RouterCatalog.findByModelId("huawei_dn8245v56")
        assertNotNull(dn8245)
        assertEquals(ModelSupportTier.VERIFIED, dn8245?.supportTier)
    }

    @Test
    fun echoLife_setMaxClientsUsesCachedConfigAndPostsAssociateNum() = runTest {
        var getCountAfterInitial = 0
        var postedBody = ""

        val html = """
            <html><head><script>
            function stWlan(domain,ssid,enable,X_HW_ServeType,SsidAdvertisementEnabled,AssociateNum,RFBand){
                this.domain=domain;this.ssid=ssid;this.enable=enable;this.SsidAdvertisementEnabled=SsidAdvertisementEnabled;this.AssociateNum=AssociateNum;this.RFBand=RFBand;
            }
            function stPreSharedKey(domain,idx,PreSharedKey){this.domain=domain;this.PreSharedKey=PreSharedKey;}
            var WlanInfo = new Array(new stWlan('InternetGatewayDevice.LANDevice.1.WLANConfiguration.1','MaxNet','1','0','1','10','2.4GHz'), null);
            var wpaPskKey = new Array(new stPreSharedKey('InternetGatewayDevice.LANDevice.1.WLANConfiguration.1.PreSharedKey.1','1','pass1234'), null);
            </script></head>
            <body><input type="hidden" name="hwonttoken" value="tokMax1234567890" /></body></html>
        """.trimIndent()

        var counting = false
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/" -> MockResponse().setResponseCode(200).setBody("<html>EchoLife</html>")
                    p.startsWith("/asp/GetRandCount.asp") -> MockResponse().setResponseCode(200).setBody("rand99")
                    p == "/login.cgi" -> MockResponse().setResponseCode(200).setBody("ok")
                    p == "/html/amp/wlanbasic/simplewificfg.asp" -> {
                        if (counting) getCountAfterInitial++
                        MockResponse().setResponseCode(200).setBody(html)
                    }
                    p.startsWith("/html/amp/wlanbasic/set.cgi") -> {
                        postedBody = request.body.readUtf8()
                        MockResponse().setResponseCode(200).setBody("ErrCode=0")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val driver = HuaweiEchoLifeDriver()
        val client = testClient()
        assertTrue(driver.login(baseUrl(), client, "admin", "secret") is RouterResult.Success)
        val initial = driver.getWifiConfigs() as RouterResult.Success
        assertEquals(10, initial.data.first().maxClients)

        counting = true
        val res = driver.setMaxClients(WifiBand.BAND_2_4GHZ, 22)
        assertTrue("Expected Success but got $res", res is RouterResult.Success)
        // Cached config only triggers the single token GET inside updateWifiConfig
        assertEquals(1, getCountAfterInitial)
        assertTrue(postedBody.contains("x.X_HW_AssociateNum=22"))
    }

    @Test
    fun zteModern_handlesLoginEntry_paraNameXml_andAlternateLuaTags() = runTest {
        var rebootTagHit = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/common_page/login.lp" -> MockResponse().setResponseCode(200)
                        .setBody("""<script>getObj("Frm_Logintoken").value = "42";</script>""")
                    p == "/?_type=loginData&_tag=login_token" -> MockResponse().setResponseCode(200)
                        .setBody("<ajax_response_xml_root>rand99</ajax_response_xml_root>")
                    p == "/?_type=loginData&_tag=login_entry" && request.method == "POST" ->
                        MockResponse().setResponseCode(200).setBody("""{"login_need_refresh":1}""")
                    p == "/" && request.method == "GET" ->
                        MockResponse().setResponseCode(200).setBody("""<script>var _sessionTOKEN = "shellTok55";</script>""")
                    p == "/?_type=menuData&_tag=wlan_basic_lua.lua" -> MockResponse().setResponseCode(404)
                    p == "/?_type=menuData&_tag=wlan_wlanbasicadconf_lua.lua" && request.method == "GET" ->
                        MockResponse().setResponseCode(200).setBody(
                            "<Instance><ParaName>ESSID</ParaName><ParaValue>WeZte5G</ParaValue>" +
                                "<ParaName>KeyPassphrase</ParaName><ParaValue>passZte123</ParaValue>" +
                                "<ParaName>ESSIDHideEnable</ParaName><ParaValue>0</ParaValue>" +
                                "<ParaName>MaxUserNum</ParaName><ParaValue>20</ParaValue></Instance>"
                        )
                    p == "/?_type=menuData&_tag=wlan_wlanbasicadconf_lua.lua" && request.method == "POST" ->
                        MockResponse().setResponseCode(200).setBody("<IF_ERRORID>0</IF_ERRORID>")
                    p == "/?_type=menuData&_tag=lan_clients_lua.lua" -> MockResponse().setResponseCode(404)
                    p == "/?_type=menuData&_tag=home_associatedevice_lua.lua" ->
                        MockResponse().setResponseCode(200).setBody(
                            "<Instance><ParaName>HostName</ParaName><ParaValue>Galaxy</ParaValue>" +
                                "<ParaName>IpAddr</ParaName><ParaValue>192.168.1.15</ParaValue>" +
                                "<ParaName>MacAddr</ParaName><ParaValue>aa:bb:cc:dd:ee:01</ParaValue></Instance>"
                        )
                    p == "/?_type=menuData&_tag=dev_mgt_lua.lua" -> MockResponse().setResponseCode(404)
                    p == "/?_type=menuData&_tag=devmgr_restart_lua.lua" -> {
                        rebootTagHit = request.body.readUtf8()
                        MockResponse().setResponseCode(200).setBody("<IF_ERRORID>0</IF_ERRORID>")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val driver = ZteModernDriver()
        val client = testClient()
        assertTrue(driver.login(baseUrl(), client, "admin", "secret") is RouterResult.Success)

        val wifi = driver.getWifiConfigs() as RouterResult.Success
        assertEquals("WeZte5G", wifi.data.first().ssid)
        assertEquals(20, wifi.data.first().maxClients)

        val devices = driver.getConnectedDevices() as RouterResult.Success
        assertEquals(1, devices.data.size)
        assertEquals("Galaxy", devices.data[0].name)

        assertTrue(driver.updateWifiConfig(wifi.data.first().copy(ssid = "WeZteNew")) is RouterResult.Success)
        assertTrue(driver.reboot() is RouterResult.Success)
        assertTrue(rebootTagHit.contains("IF_ACTION=devrestart"))
        assertTrue(rebootTagHit.contains("_sessionTOKEN=shellTok55"))
    }

    @Test
    fun zteLegacy_handlesGetObjToken_transferMeaning_andFullRebootFields() = runTest {
        var rebootBody = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p == "/" && request.method == "GET" ->
                        MockResponse().setResponseCode(200).setBody("""getObj("Frm_Logintoken").value = "77";""")
                    p == "/" && request.method == "POST" ->
                        MockResponse().setResponseCode(200).setBody("top_menu getpage.gch")
                    p == "/getpage.gch?pid=1002&nextpage=net_wlan_conf_t.gch" && request.method == "GET" ->
                        MockResponse().setResponseCode(200).setBody(
                            """Transfer_meaning('ESSID','OldZte');Transfer_meaning('KeyPassphrase','oldpass9');"""
                        )
                    p == "/getpage.gch?pid=1002&nextpage=net_wlan_conf_t.gch" && request.method == "POST" ->
                        MockResponse().setResponseCode(200).setBody("saved_ok")
                    p == "/getpage.gch?pid=1002&nextpage=manager_dev_conf_t.gch" -> {
                        rebootBody = request.body.readUtf8()
                        MockResponse().setResponseCode(200).setBody("restarting")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val driver = ZteLegacyDriver()
        val client = testClient()
        assertTrue(driver.login(baseUrl(), client, "admin", "secret") is RouterResult.Success)

        val wifi = driver.getWifiConfigs() as RouterResult.Success
        assertEquals("OldZte", wifi.data.first().ssid)

        assertTrue(driver.reboot() is RouterResult.Success)
        assertTrue(rebootBody.contains("IF_ACTION=devrestart"))
        assertTrue(rebootBody.contains("flag=1"))
    }
}
