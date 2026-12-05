package com.gemeli.app.domain.router

import com.gemeli.app.domain.router.RouterDetector.Companion.FALLBACK_DRIVER_ID

enum class ModelSupportTier {
    VERIFIED,
    EXPERIMENTAL,
    SMART_WEBVIEW
}

data class RouterModelOption(
    val modelId: String,
    val brand: String,
    val displayName: String,
    val subtitle: String,
    val driverId: String,
    val isFallback: Boolean = false,
    val supportTier: ModelSupportTier = if (isFallback) ModelSupportTier.SMART_WEBVIEW else ModelSupportTier.EXPERIMENTAL
)

/**
 * Curated Router Chef-style catalog of routers widely used in Egypt + universal WebView fallback.
 * Once the user picks their model on first login, it is saved encrypted alongside credentials.
 */
object RouterCatalog {

    val allModels: List<RouterModelOption> = listOf(
        // Huawei
        RouterModelOption(
            modelId = "huawei_dn8245v56",
            brand = "Huawei",
            displayName = "Huawei DN8245V-56 (WE)",
            subtitle = "واجهة WE البنفسجي / HTTPS EchoLife",
            driverId = "huawei_echolife",
            supportTier = ModelSupportTier.VERIFIED
        ),
        RouterModelOption(
            modelId = "huawei_dg8045",
            brand = "Huawei",
            displayName = "Huawei DG8045 (WE / فودافون)",
            subtitle = "VDSL Dual-Band",
            driverId = "huawei_modern"
        ),
        RouterModelOption(
            modelId = "huawei_hg630",
            brand = "Huawei",
            displayName = "Huawei HG630 V2 / HG633",
            subtitle = "راوترات WE و TE Data",
            driverId = "huawei_legacy"
        ),
        RouterModelOption(
            modelId = "huawei_hg531",
            brand = "Huawei",
            displayName = "Huawei HG658 V2 / HG531 V1 / HG532n",
            subtitle = "راوترات ADSL / VDSL الكلاسيكية",
            driverId = "huawei_legacy"
        ),
        RouterModelOption(
            modelId = "huawei_echolife",
            brand = "Huawei",
            displayName = "Huawei EchoLife (HG8245 / HG8145V5 / EG8145)",
            subtitle = "راوترات فايبر ONT",
            driverId = "huawei_echolife"
        ),
        RouterModelOption(
            modelId = "huawei_4g",
            brand = "Huawei",
            displayName = "Huawei 4G Home (B311 / B315 / B535)",
            subtitle = "راوترات 4G الهوائية (الصفحة الذكية)",
            driverId = FALLBACK_DRIVER_ID,
            isFallback = true
        ),

        // ZTE
        RouterModelOption(
            modelId = "zte_h188a",
            brand = "ZTE",
            displayName = "ZTE ZXHN H188A / H168N v3.5",
            subtitle = "راوترات WE / فودافون / أورانج",
            driverId = "zte_modern"
        ),
        RouterModelOption(
            modelId = "zte_h267a_f670l",
            brand = "ZTE",
            displayName = "ZTE ZXHN H267A / H298A / F670L",
            subtitle = "VDSL وFTTH الحديثة",
            driverId = "zte_modern"
        ),
        RouterModelOption(
            modelId = "zte_h168n_old",
            brand = "ZTE",
            displayName = "ZTE ZXHN H168N v3.1 / H108N",
            subtitle = "الموديلات الأقدم",
            driverId = "zte_legacy"
        ),
        RouterModelOption(
            modelId = "zte_4g",
            brand = "ZTE",
            displayName = "ZTE 4G Home (MF286 / MF293N)",
            subtitle = "راوترات 4G الهوائية (الصفحة الذكية)",
            driverId = FALLBACK_DRIVER_ID,
            isFallback = true
        ),

        // TP-Link
        RouterModelOption(
            modelId = "tplink",
            brand = "TP-Link",
            displayName = "TP-Link (TD-W8961N / TD-W9970 / Archer)",
            subtitle = "الراوترات التجارية الكلاسيكية",
            driverId = "tplink_basic"
        ),
        RouterModelOption(
            modelId = "tplink_vr",
            brand = "TP-Link",
            displayName = "TP-Link VDSL (Archer VR300 / VR400 / VR600)",
            subtitle = "واجهة الويب الحديثة (الصفحة الذكية)",
            driverId = FALLBACK_DRIVER_ID,
            isFallback = true
        ),

        // ماركات تانية (الصفحة الذكية)
        RouterModelOption(
            modelId = "vodafone_sercomm",
            brand = "ماركات تانية",
            displayName = "Vodafone / Sercomm (H300s / AD1018)",
            subtitle = "راوتر فودافون VDSL (الصفحة الذكية)",
            driverId = FALLBACK_DRIVER_ID,
            isFallback = true
        ),
        RouterModelOption(
            modelId = "orange_sagemcom",
            brand = "ماركات تانية",
            displayName = "Orange / Sagemcom / Livebox",
            subtitle = "راوترات أورانج (الصفحة الذكية)",
            driverId = FALLBACK_DRIVER_ID,
            isFallback = true
        ),
        RouterModelOption(
            modelId = "dlink_common",
            brand = "ماركات تانية",
            displayName = "D-Link (DSL-2750U / DIR-825)",
            subtitle = "الصفحة الذكية بملء تلقائي",
            driverId = FALLBACK_DRIVER_ID,
            isFallback = true
        ),
        RouterModelOption(
            modelId = "tenda_common",
            brand = "ماركات تانية",
            displayName = "Tenda (AC6 / AC10 / D301 / V300)",
            subtitle = "الصفحة الذكية بملء تلقائي",
            driverId = FALLBACK_DRIVER_ID,
            isFallback = true
        ),
        RouterModelOption(
            modelId = "nokia_ont",
            brand = "ماركات تانية",
            displayName = "Nokia (G-140W / G-240W فايبر)",
            subtitle = "أجهزة الفايبر (الصفحة الذكية)",
            driverId = FALLBACK_DRIVER_ID,
            isFallback = true
        ),

        // Fallback
        RouterModelOption(
            modelId = "universal_webview",
            brand = "أخرى",
            displayName = "أي راوتر تاني (صفحة الراوتر الأصلية)",
            subtitle = "بيفتح صفحة الراوتر ويملى الباسورد لوحده",
            driverId = FALLBACK_DRIVER_ID,
            isFallback = true
        )
    )

    fun findByModelId(modelId: String): RouterModelOption? =
        allModels.firstOrNull { it.modelId == modelId }

    fun findBestMatch(driverId: String, modelName: String): RouterModelOption {
        val byName = allModels.firstOrNull { opt ->
            opt.displayName.equals(modelName, ignoreCase = true) ||
                (modelName.contains("DN8245V", ignoreCase = true) && opt.modelId == "huawei_dn8245v56") ||
                (modelName.contains("DG8045", ignoreCase = true) && opt.modelId == "huawei_dg8045") ||
                ((modelName.contains("HG630", ignoreCase = true) || modelName.contains("HG633", ignoreCase = true)) && opt.modelId == "huawei_hg630") ||
                ((modelName.contains("HG658", ignoreCase = true) || modelName.contains("HG531", ignoreCase = true) || modelName.contains("HG532", ignoreCase = true)) && opt.modelId == "huawei_hg531") ||
                ((modelName.contains("HG8245", ignoreCase = true) || modelName.contains("HG8145", ignoreCase = true) || modelName.contains("EG8145", ignoreCase = true)) && opt.modelId == "huawei_echolife") ||
                (modelName.contains("H188A", ignoreCase = true) && opt.modelId == "zte_h188a") ||
                ((modelName.contains("H267A", ignoreCase = true) || modelName.contains("H298A", ignoreCase = true) || modelName.contains("F670L", ignoreCase = true) || modelName.contains("F660", ignoreCase = true)) && opt.modelId == "zte_h267a_f670l") ||
                (modelName.contains("H108N", ignoreCase = true) && opt.modelId == "zte_h168n_old") ||
                ((modelName.contains("VR300", ignoreCase = true) || modelName.contains("VR400", ignoreCase = true) || modelName.contains("VR600", ignoreCase = true)) && opt.modelId == "tplink_vr")
        }
        if (byName != null) return byName

        val byDriver = allModels.firstOrNull { it.driverId == driverId }
        return byDriver ?: allModels.last()
    }
}
