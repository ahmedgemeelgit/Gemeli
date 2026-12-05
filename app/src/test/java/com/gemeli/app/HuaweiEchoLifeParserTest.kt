package com.gemeli.app

import com.gemeli.app.data.drivers.HuaweiEchoLifeDriver
import com.gemeli.app.domain.router.ConnectionType
import com.gemeli.app.domain.router.WifiBand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HuaweiEchoLifeParserTest {

    @Test
    fun `parses comma-separated stWlan and stPreSharedKey arrays with hex escapes`() {
        val html = """
            <script>
            function stWlan(domain,name,enable,ssid,wlHide,DeviceNum,wmmEnable,BeaconType,BasicEncryptionModes,BasicAuthenticationMode,WPAEncryptionModes,WPAAuthenticationMode,IEEE11iEncryptionModes,IEEE11iAuthenticationMode,X_HW_WPAand11iEncryptionModes,X_HW_WPAand11iAuthenticationMode,WPARekey,RadiusServer,RadiusPort,RadiusKey,X_HW_ServiceEnable,LowerLayers,X_HW_RFBand,X_HW_AssociateNum) {
                this.domain = domain;
            }
            function stPreSharedKey(domain, value) {
                this.domain = domain;
                this.value = value;
            }
            var Wlan = new Array(
                new stWlan("InternetGatewayDevice.LANDevice.1.WLANConfiguration.1","ath0","1","My\x20Home","0","12","1","11i","NONE","None","TKIPEncryption","PSKAuthentication","AESEncryption","PSKAuthentication","TKIPandAESEncryption","PSKAuthentication","3600","0.0.0.0","1812","","1","Device.WiFi.Radio.1","2.4GHz","12"),
                new stWlan("InternetGatewayDevice.LANDevice.1.WLANConfiguration.5","ath4","1","My\x20Home\x2d5G","1","16","1","11i","NONE","None","TKIPEncryption","PSKAuthentication","AESEncryption","PSKAuthentication","TKIPandAESEncryption","PSKAuthentication","3600","0.0.0.0","1812","","1","Device.WiFi.Radio.2","5GHz","16"),
                null
            );
            var wpaPskKey = new Array(
                new stPreSharedKey("InternetGatewayDevice.LANDevice.1.WLANConfiguration.1.PreSharedKey.1","Pass\x402026"),
                new stPreSharedKey("InternetGatewayDevice.LANDevice.1.WLANConfiguration.5.PreSharedKey.1","Pass5G\x402026"),
                null
            );
            </script>
        """.trimIndent()

        val configs = HuaweiEchoLifeDriver.parseWlanConfigsFromHtml(html)
        assertEquals(2, configs.size)

        val (_, band24) = configs[0]
        assertEquals(WifiBand.BAND_2_4GHZ, band24.band)
        assertEquals("My Home", band24.ssid)
        assertEquals("Pass@2026", band24.password)
        assertFalse(band24.isHidden)
        assertEquals(12, band24.maxClients)

        val (_, band5) = configs[1]
        assertEquals(WifiBand.BAND_5GHZ, band5.band)
        assertEquals("My Home-5G", band5.ssid)
        assertEquals("Pass5G@2026", band5.password)
        assertTrue(band5.isHidden)
        assertEquals(16, band5.maxClients)
    }

    @Test
    fun `parses comma-separated USERDevice array and filters offline devices`() {
        val html = """
            <script>
            function USERDevice(Domain,IpAddr,MacAddr,Port,IpType,DevType,DevStatus,PortType,Time,HostName) {
                this.Domain = Domain;
            }
            var UserDevinfo = new Array(
                new USERDevice("InternetGatewayDevice.LANDevice.1.Hosts.Host.1","192.168.1.4","A4:50:46:1B:92:10","SSID5","DHCP","Phone","Online","WIFI","100","Galaxy\x20S24"),
                new USERDevice("InternetGatewayDevice.LANDevice.1.Hosts.Host.2","192.168.1.9","3C:22:FB:84:11:0A","LAN1","DHCP","PC","Online","ETH","200","My\x2dPC"),
                new USERDevice("InternetGatewayDevice.LANDevice.1.Hosts.Host.3","192.168.1.15","F0:99:B6:61:33:C2","SSID1","DHCP","Phone","Offline","WIFI","0","OldPhone"),
                null
            );
            </script>
        """.trimIndent()

        val devices = HuaweiEchoLifeDriver.parseUserDevicesFromHtml(html)
        assertEquals(2, devices.size)
        assertEquals("Galaxy S24", devices[0].name)
        assertEquals("192.168.1.4", devices[0].ipAddress)
        assertEquals(ConnectionType.WIFI_5G, devices[0].connectionType)
        assertEquals("My-PC", devices[1].name)
        assertEquals(ConnectionType.LAN, devices[1].connectionType)
    }

    @Test
    fun `deduplicates duplicate USERDevice entries sharing the same MAC address`() {
        val html = """
            <script>
            function USERDevice(Domain,IpAddr,MacAddr,Port,IpType,DevType,DevStatus,PortType,Time,HostName) {
                this.Domain = Domain;
            }
            var UserDevinfo = new Array(
                new USERDevice("InternetGatewayDevice.LANDevice.1.Hosts.Host.1","192.168.1.23","fa:eb:2e:b4:7f:41","SSID1","DHCP","Phone","Online","WIFI","100",""),
                new USERDevice("InternetGatewayDevice.LANDevice.1.Hosts.Host.2","192.168.1.23","FA:EB:2E:B4:7F:41","SSID1","DHCP","Phone","Online","WIFI","100","MyPhone"),
                null
            );
            </script>
        """.trimIndent()

        val devices = HuaweiEchoLifeDriver.parseUserDevicesFromHtml(html)
        assertEquals(1, devices.size)
        assertEquals("192.168.1.23", devices[0].ipAddress)
        assertEquals("MyPhone", devices[0].name)
    }

    @Test
    fun extractOntTokenHandlesCommonHuaweiFormAndJsVariants() {
        assertEquals(
            "abc123token45678",
            HuaweiEchoLifeDriver.extractOntToken("""<input type="hidden" name="hwonttoken" value="abc123token45678" />""")
        )
        assertEquals(
            "xyz987token65432",
            HuaweiEchoLifeDriver.extractOntToken("""<input type="hidden" id="hwonttoken" value="xyz987token65432">""")
        )
        assertEquals(
            "revToken1234567890",
            HuaweiEchoLifeDriver.extractOntToken("""<input type="hidden" value="revToken1234567890" name="onttoken" />""")
        )
        assertEquals(
            "jsToken9988776655",
            HuaweiEchoLifeDriver.extractOntToken("""<script>var hwonttoken = "jsToken9988776655";</script>""")
        )
    }

    @Test
    fun resolveWifiRequestFileNormalizesPaths() {
        assertEquals(
            "html/amp/wlanbasic/WlanBasic.asp",
            HuaweiEchoLifeDriver.resolveWifiRequestFile("/html/amp/wlanbasic/WlanBasic.asp?2G")
        )
        assertEquals(
            "html/amp/wlanbasic/simplewificfg.asp",
            HuaweiEchoLifeDriver.resolveWifiRequestFile("/html/amp/wlanbasic/simplewificfg.asp")
        )
        assertEquals(
            "html/amp/wlanbasic/WlanBasic.asp",
            HuaweiEchoLifeDriver.resolveWifiRequestFile("/html/amp/common/wlan_list.asp")
        )
    }
}
