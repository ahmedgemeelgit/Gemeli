package com.gemeli.app

import com.gemeli.app.domain.router.WifiValidation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiValidationTest {

    @Test
    fun `validates SSID boundaries`() {
        assertFalse(WifiValidation.validateSsid("").isValid)
        assertFalse(WifiValidation.validateSsid("   ").isValid)
        assertTrue(WifiValidation.validateSsid("Gemeli_Home").isValid)
        assertFalse(WifiValidation.validateSsid("A".repeat(33)).isValid)
    }

    @Test
    fun `validates WPA2 password length and characters`() {
        assertFalse(WifiValidation.validatePassword("1234567").isValid)
        assertTrue(WifiValidation.validatePassword("12345678").isValid)
        assertTrue(WifiValidation.validatePassword("Gemeli@2026").isValid)
        assertFalse(WifiValidation.validatePassword("A".repeat(64)).isValid)
    }

    @Test
    fun `validates max clients range`() {
        assertFalse(WifiValidation.validateMaxClients(0, 32).isValid)
        assertTrue(WifiValidation.validateMaxClients(1, 32).isValid)
        assertTrue(WifiValidation.validateMaxClients(16, 32).isValid)
        assertFalse(WifiValidation.validateMaxClients(33, 32).isValid)
    }

    @Test
    fun `builds properly escaped Wi-Fi QR payload`() {
        val payload = WifiValidation.buildWifiQrPayload(
            ssid = "Gemeli;Home:1",
            password = "Pass\\Word,2026",
            isHidden = true
        )
        assertEquals(
            "WIFI:T:WPA;S:Gemeli\\;Home\\:1;P:Pass\\\\Word\\,2026;H:true;;",
            payload
        )
    }
}
