package com.gemeli.app.data.drivers

import com.gemeli.app.domain.router.RouterDriver

/**
 * Central registry of native router drivers ordered by detection priority.
 */
object DriverRegistry {

    fun createNativeDrivers(): List<RouterDriver> = listOf(
        HuaweiEchoLifeDriver(),
        HuaweiModernDriver(),
        HuaweiLegacyDriver(),
        ZteModernDriver(),
        ZteLegacyDriver(),
        TpLinkDriver()
    )

    fun findById(driverId: String): RouterDriver? {
        if (driverId == DemoPreviewDriver.DEMO_DRIVER_ID) {
            return DemoPreviewDriver()
        }
        return createNativeDrivers().firstOrNull { it.id == driverId }
    }
}
