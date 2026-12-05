package com.gemeli.app.domain.router

data class ValidationResult(
    val isValid: Boolean,
    val errorMessageAr: String? = null
)

/**
 * Pure validation helpers for Wi-Fi settings & QR payload generation.
 */
object WifiValidation {

    fun validateSsid(ssid: String): ValidationResult {
        val trimmed = ssid.trim()
        if (trimmed.isEmpty()) {
            return ValidationResult(false, "لازم تكتب اسم الشبكة")
        }
        val bytes = trimmed.toByteArray(Charsets.UTF_8).size
        if (bytes > 32) {
            return ValidationResult(false, "اسم الشبكة طويل أوي (أقصى حاجة 32 حرف)")
        }
        return ValidationResult(true)
    }

    fun validatePassword(password: String): ValidationResult {
        if (password.length < 8) {
            return ValidationResult(false, "الباسورد لازم يكون 8 حروف على الأقل")
        }
        if (password.length > 63) {
            return ValidationResult(false, "الباسورد طويل أوي (أقصى حاجة 63 حرف)")
        }
        if (password.any { it.code < 32 || it.code > 126 }) {
            return ValidationResult(false, "استخدم حروف إنجليزي وأرقام ورموز عادية بس في الباسورد")
        }
        return ValidationResult(true)
    }

    fun validateMaxClients(value: Int, limit: Int): ValidationResult {
        if (value < 1) {
            return ValidationResult(false, "أقل عدد هو جهاز واحد")
        }
        if (value > limit) {
            return ValidationResult(false, "الراوتر ده أقصى عدد ليه $limit جهاز")
        }
        return ValidationResult(true)
    }

    /**
     * Generates a standard Android/iOS Wi-Fi QR payload with proper escaping.
     */
    fun buildWifiQrPayload(ssid: String, password: String, isHidden: Boolean): String {
        val escapedSsid = escapeQrField(ssid)
        val escapedPass = escapeQrField(password)
        val hiddenFlag = if (isHidden) "true" else "false"
        return "WIFI:T:WPA;S:$escapedSsid;P:$escapedPass;H:$hiddenFlag;;"
    }

    private fun escapeQrField(value: String): String {
        return buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '\\', ';', ',', ':' -> {
                        append('\\')
                        append(ch)
                    }
                    else -> append(ch)
                }
            }
        }
    }
}
