package com.gemeli.app.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gemeli.app.BuildConfig
import com.gemeli.app.core.network.GatewayDiscovery
import com.gemeli.app.core.network.InMemoryCookieJar
import com.gemeli.app.core.network.PrivateIpGuard
import com.gemeli.app.core.network.RouterHttpClientFactory
import com.gemeli.app.core.network.WifiConnectionInfo
import com.gemeli.app.core.network.WifiNetworkBinder
import com.gemeli.app.core.security.AppPreferences
import com.gemeli.app.core.security.EncryptedCredentialStore
import com.gemeli.app.core.security.RouterProfile
import com.gemeli.app.core.security.ThemeMode
import com.gemeli.app.core.update.AppUpdateChecker
import com.gemeli.app.core.update.AppUpdateInfo
import com.gemeli.app.core.update.UpdateConfig
import com.gemeli.app.data.drivers.DemoPreviewDriver
import com.gemeli.app.data.drivers.DriverRegistry
import com.gemeli.app.data.drivers.ZteLegacyDriver
import com.gemeli.app.domain.router.ConnectedDevice
import com.gemeli.app.domain.router.DetectedRouter
import com.gemeli.app.domain.router.ProbeSnapshot
import com.gemeli.app.domain.router.RouterCapabilities
import com.gemeli.app.domain.router.RouterCatalog
import com.gemeli.app.domain.router.RouterDetector
import com.gemeli.app.domain.router.RouterDriver
import com.gemeli.app.domain.router.RouterModelOption
import com.gemeli.app.domain.router.RouterResult
import com.gemeli.app.domain.router.WifiBand
import com.gemeli.app.domain.router.WifiBandConfig
import com.gemeli.app.domain.router.WifiValidation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

enum class AppScreen {
    DISCOVERY,
    LOGIN,
    DASHBOARD,
    WIFI_SETTINGS,
    DEVICES,
    WEBVIEW,
    SETTINGS
}

data class GemeliUiState(
    val currentScreen: AppScreen = AppScreen.DISCOVERY,
    val isDiscovering: Boolean = true,
    val wifiInfo: WifiConnectionInfo? = null,
    val detectedRouter: DetectedRouter? = null,
    val selectedModel: RouterModelOption = RouterCatalog.allModels.first(),
    val activeDriver: RouterDriver? = null,
    val isDemoMode: Boolean = false,
    val isLoggingIn: Boolean = false,
    val loginUsername: String = "admin",
    val loginPassword: String = "",
    val saveCredentials: Boolean = true,
    val loginError: String? = null,
    val isLoadingData: Boolean = false,
    val wifiConfigs: List<WifiBandConfig> = emptyList(),
    val connectedDevices: List<ConnectedDevice> = emptyList(),
    val isRebootDialogVisible: Boolean = false,
    val isRebooting: Boolean = false,
    val rebootCountdownSeconds: Int = 60,
    val biometricUnlocked: Boolean = false,
    val availableUpdate: AppUpdateInfo? = null,
    val isCheckingUpdate: Boolean = false,
    val statusBanner: String? = null
)

class GemeliViewModel(application: Application) : AndroidViewModel(application) {

    private val credentialStore = EncryptedCredentialStore(application)
    private val wifiBinder = WifiNetworkBinder(application)
    private val gatewayDiscovery = GatewayDiscovery(application, wifiBinder)
    private val detector = RouterDetector(DriverRegistry.createNativeDrivers())
    private val updateChecker = AppUpdateChecker()

    private var activeClient: OkHttpClient? = null
    private val cookieJar = InMemoryCookieJar()

    val routerPageClient: OkHttpClient?
        get() = activeClient.takeIf { _uiState.value.activeDriver is ZteLegacyDriver }

    val appPreferences: StateFlow<AppPreferences> = credentialStore.preferencesFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppPreferences())

    val savedProfiles: StateFlow<List<RouterProfile>> = credentialStore.savedProfilesFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _uiState = MutableStateFlow(GemeliUiState())
    val uiState: StateFlow<GemeliUiState> = _uiState.asStateFlow()

    init {
        startDiscovery()
        checkForUpdates(manual = false)
    }

    fun markBiometricUnlocked() {
        _uiState.update { it.copy(biometricUnlocked = true) }
    }

    fun navigateTo(screen: AppScreen) {
        _uiState.update {
            it.copy(
                currentScreen = screen,
                statusBanner = null
            )
        }
    }

    fun clearBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }

    fun startDiscovery(skipAutoLogin: Boolean = false) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    currentScreen = AppScreen.DISCOVERY,
                    isDiscovering = true,
                    isDemoMode = false,
                    wifiConfigs = emptyList(),
                    connectedDevices = emptyList(),
                    loginError = null,
                    statusBanner = null
                )
            }

            wifiBinder.bindProcessToWifi()
            val wifi = gatewayDiscovery.inspectCurrentWifi()
            _uiState.update { it.copy(wifiInfo = wifi) }

            if (!wifi.isConnectedToWifi) {
                _uiState.update { it.copy(isDiscovering = false) }
                return@launch
            }

            when (val probeResult = detectRouterAt(wifi.gatewayIp)) {
                is RouterResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isDiscovering = false,
                            loginError = probeResult.userMessageAr
                        )
                    }
                }
                is RouterResult.Success -> {
                    val detected = probeResult.data
                    val exactSaved = credentialStore.getProfile(profileKeyFor(wifi.routerProfileKey, detected.driverId))
                    val legacySaved = if (exactSaved == null) credentialStore.getProfile(wifi.routerProfileKey) else null
                    val matchingLegacy = legacySaved?.takeIf { detected.isFallback || it.driverId == detected.driverId }
                    val saved = exactSaved ?: matchingLegacy

                    val chosenOption = if (saved != null) {
                        RouterCatalog.findBestMatch(saved.driverId, saved.modelName)
                    } else {
                        RouterCatalog.findBestMatch(detected.driverId, detected.modelName)
                    }

                    val effectiveDetected = detected.copy(
                        modelName = chosenOption.displayName,
                        driverId = chosenOption.driverId,
                        isFallback = chosenOption.isFallback
                    )
                    val driver = if (chosenOption.isFallback) null else DriverRegistry.findById(chosenOption.driverId)

                    _uiState.update {
                        it.copy(
                            isDiscovering = false,
                            detectedRouter = effectiveDetected,
                            selectedModel = chosenOption,
                            activeDriver = driver,
                            loginUsername = saved?.username ?: "admin",
                            loginPassword = saved?.password ?: ""
                        )
                    }

                    if (!skipAutoLogin && saved != null && !chosenOption.isFallback && driver != null) {
                        loginToRouter(saved.username, saved.password, save = true)
                    } else {
                        _uiState.update { it.copy(currentScreen = AppScreen.LOGIN) }
                    }
                }
            }
        }
    }

    fun selectRouterModel(option: RouterModelOption) {
        viewModelScope.launch {
            val wifi = _uiState.value.wifiInfo
            val savedForOption = wifi?.let {
                credentialStore.getProfile(profileKeyFor(it.routerProfileKey, option.driverId))
                    ?: credentialStore.getProfile(it.routerProfileKey)?.takeIf { p -> p.driverId == option.driverId }
            }
            _uiState.update { state ->
                val updatedDetected = state.detectedRouter?.copy(
                    modelName = option.displayName,
                    driverId = option.driverId,
                    isFallback = option.isFallback
                )
                val driver = if (option.isFallback) null else DriverRegistry.findById(option.driverId)
                state.copy(
                    selectedModel = option,
                    detectedRouter = updatedDetected,
                    activeDriver = driver,
                    loginUsername = savedForOption?.username ?: "admin",
                    loginPassword = savedForOption?.password ?: "",
                    loginError = null
                )
            }
        }
    }

    fun enterManualRouterSetup(customGatewayIp: String? = null) {
        viewModelScope.launch {
            wifiBinder.bindProcessToWifi()
            val wifi = gatewayDiscovery.inspectCurrentWifi()
            val cleanIp = customGatewayIp?.trim()?.takeIf { PrivateIpGuard.isPrivateLanIp(it) } ?: wifi.gatewayIp
            buildClientForGateway(cleanIp)

            val selected = _uiState.value.selectedModel
            val manualDetected = DetectedRouter(
                gatewayIp = cleanIp,
                baseUrl = "http://$cleanIp",
                modelName = selected.displayName,
                manufacturer = selected.brand,
                driverId = selected.driverId,
                isFallback = selected.isFallback,
                probeSnapshot = ProbeSnapshot(
                    gatewayIp = cleanIp,
                    baseUrl = "http://$cleanIp",
                    statusCode = 0,
                    headers = emptyMap(),
                    title = "",
                    bodySnippet = ""
                )
            )
            val savedForModel = credentialStore.getProfile(profileKeyFor(wifi.routerProfileKey, selected.driverId))
            val driver = if (selected.isFallback) null else DriverRegistry.findById(selected.driverId)

            _uiState.update {
                it.copy(
                    isDiscovering = false,
                    isDemoMode = false,
                    wifiInfo = wifi.copy(gatewayIp = cleanIp),
                    detectedRouter = manualDetected,
                    activeDriver = driver,
                    wifiConfigs = emptyList(),
                    connectedDevices = emptyList(),
                    loginUsername = savedForModel?.username ?: "admin",
                    loginPassword = savedForModel?.password ?: "",
                    currentScreen = AppScreen.LOGIN,
                    loginError = null
                )
            }
        }
    }

    fun updateGatewayAndRediscover(newIp: String) {
        val cleanIp = newIp.trim()
        if (!PrivateIpGuard.isPrivateLanIp(cleanIp)) {
            _uiState.update {
                it.copy(loginError = "اكتب IP راوتر محلي صح (زي 192.168.1.1 أو 192.168.0.1)")
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isDiscovering = true, loginError = null) }
            wifiBinder.bindProcessToWifi()
            val wifi = gatewayDiscovery.inspectCurrentWifi()
            when (val probeResult = detectRouterAt(cleanIp)) {
                is RouterResult.Success -> {
                    val detected = probeResult.data
                    val chosenOption = RouterCatalog.findBestMatch(detected.driverId, detected.modelName)
                    val effectiveDetected = detected.copy(
                        modelName = chosenOption.displayName,
                        driverId = chosenOption.driverId,
                        isFallback = chosenOption.isFallback
                    )
                    val driver = if (chosenOption.isFallback) null else DriverRegistry.findById(chosenOption.driverId)
                    val saved = credentialStore.getProfile(profileKeyFor(wifi.routerProfileKey, chosenOption.driverId))
                    _uiState.update {
                        it.copy(
                            isDiscovering = false,
                            isDemoMode = false,
                            wifiInfo = wifi.copy(gatewayIp = cleanIp),
                            detectedRouter = effectiveDetected,
                            selectedModel = chosenOption,
                            activeDriver = driver,
                            loginUsername = saved?.username ?: "admin",
                            loginPassword = saved?.password ?: "",
                            currentScreen = AppScreen.LOGIN
                        )
                    }
                }
                is RouterResult.Error -> {
                    enterManualRouterSetup(cleanIp)
                    _uiState.update {
                        it.copy(statusBanner = "مقدرناش نتعرف أوتوماتيك على $cleanIp — اختار الموديل يدوياً")
                    }
                }
            }
        }
    }

    private fun profileKeyFor(wifiKey: String, driverId: String): String = "${wifiKey}_$driverId"

    private suspend fun detectRouterAt(gatewayIp: String): RouterResult<DetectedRouter> {
        val result = detector.detect(gatewayIp, buildClientForGateway(gatewayIp))
        if (result is RouterResult.Success) return result

        val legacyClient = createClientForGateway(gatewayIp, forceTls10 = true)
        val legacyResult = detector.detect(gatewayIp, legacyClient)
        if (legacyResult is RouterResult.Success) {
            activeClient = legacyClient
            return legacyResult
        }
        return result
    }

    private fun buildClientForGateway(gatewayIp: String): OkHttpClient {
        cookieJar.clear()
        return createClientForGateway(gatewayIp).also { activeClient = it }
    }

    private fun createClientForGateway(gatewayIp: String, forceTls10: Boolean = false): OkHttpClient =
        RouterHttpClientFactory.create(
            allowedGatewayHost = gatewayIp,
            wifiSocketFactory = wifiBinder.getWifiSocketFactory(),
            forceTls10 = forceTls10,
            cookieJar = cookieJar
        )

    fun openChangeRouterModel() {
        startDiscovery(skipAutoLogin = true)
    }

    fun enterDemoPreview() {
        viewModelScope.launch {
            val demoDriver = DemoPreviewDriver()
            val demoModel = RouterCatalog.allModels.first()
            val demoDetected = DetectedRouter(
                gatewayIp = "192.168.1.1",
                baseUrl = "http://192.168.1.1",
                modelName = "Huawei DN8245V-56",
                manufacturer = "Huawei",
                driverId = DemoPreviewDriver.DEMO_DRIVER_ID,
                isFallback = false,
                probeSnapshot = ProbeSnapshot(
                    gatewayIp = "192.168.1.1",
                    baseUrl = "http://192.168.1.1",
                    statusCode = 200,
                    headers = emptyMap(),
                    title = "Huawei DN8245V-56",
                    bodySnippet = ""
                )
            )
            _uiState.update {
                it.copy(
                    isDemoMode = true,
                    isDiscovering = false,
                    detectedRouter = demoDetected,
                    selectedModel = demoModel,
                    activeDriver = demoDriver,
                    currentScreen = AppScreen.DASHBOARD,
                    statusBanner = null
                )
            }
            refreshDashboardData()
        }
    }

    fun updateLoginFields(username: String? = null, password: String? = null, save: Boolean? = null) {
        _uiState.update { state ->
            state.copy(
                loginUsername = username ?: state.loginUsername,
                loginPassword = password ?: state.loginPassword,
                saveCredentials = save ?: state.saveCredentials,
                loginError = null
            )
        }
    }

    fun loginToRouter(
        username: String = _uiState.value.loginUsername,
        password: String = _uiState.value.loginPassword,
        save: Boolean = _uiState.value.saveCredentials
    ) {
        val detected = _uiState.value.detectedRouter ?: return
        val selectedModel = _uiState.value.selectedModel
        val wifi = _uiState.value.wifiInfo

        if (username.isBlank() || password.isBlank()) {
            _uiState.update { it.copy(loginError = "اكتب اليوزر نيم والباسورد الأول") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoggingIn = true, loginError = null) }

            if (save && wifi != null) {
                credentialStore.saveProfile(
                    RouterProfile(
                        routerKey = profileKeyFor(wifi.routerProfileKey, selectedModel.driverId),
                        gatewayIp = detected.gatewayIp,
                        modelName = selectedModel.displayName,
                        driverId = selectedModel.driverId,
                        username = username.trim(),
                        password = password,
                        savedAt = System.currentTimeMillis()
                    )
                )
            }

            if (selectedModel.isFallback || detected.isFallback) {
                _uiState.update {
                    it.copy(
                        isLoggingIn = false,
                        currentScreen = AppScreen.WEBVIEW
                    )
                }
                return@launch
            }

            val driver = _uiState.value.activeDriver
            if (driver == null) {
                _uiState.update {
                    it.copy(
                        isLoggingIn = false,
                        currentScreen = AppScreen.WEBVIEW
                    )
                }
                return@launch
            }
            val client = activeClient ?: buildClientForGateway(detected.gatewayIp)
            val trimmedUsername = username.trim()
            var result = driver.login(detected.baseUrl, client, trimmedUsername, password)
            var loginProbe = (driver as? ZteLegacyDriver)?.loginProbe
            if (driver is ZteLegacyDriver &&
                result is RouterResult.Error &&
                result.technicalDetail == ZteLegacyDriver.LOGIN_PAGE_UNREACHABLE
            ) {
                val httpsUrl = driver.legacyLoginUrl
                if (httpsUrl != null) {
                    val legacyClient = createClientForGateway(detected.gatewayIp, forceTls10 = true)
                    result = driver.login(httpsUrl.toString(), legacyClient, trimmedUsername, password)
                    if (result is RouterResult.Success) activeClient = legacyClient
                    loginProbe = driver.loginProbe ?: loginProbe
                }
            }

            val observed = loginProbe?.let { probe ->
                detected.copy(baseUrl = probe.baseUrl, probeSnapshot = probe)
            }
            when (result) {
                is RouterResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isLoggingIn = false,
                            currentScreen = AppScreen.DASHBOARD,
                            wifiConfigs = emptyList(),
                            connectedDevices = emptyList(),
                            detectedRouter = observed ?: it.detectedRouter
                        )
                    }
                    refreshDashboardData()
                }
                is RouterResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoggingIn = false,
                            currentScreen = AppScreen.LOGIN,
                            loginError = result.userMessageAr,
                            detectedRouter = observed ?: it.detectedRouter
                        )
                    }
                }
            }
        }
    }

    fun refreshDashboardData() {
        val driver = _uiState.value.activeDriver ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingData = true) }
            val wifiRes = driver.getWifiConfigs()
            val devicesRes = driver.getConnectedDevices()

            _uiState.update { state ->
                val newConfigs = if (wifiRes is RouterResult.Success) wifiRes.data else state.wifiConfigs
                val newDevices = if (devicesRes is RouterResult.Success) devicesRes.data else state.connectedDevices
                val errMsg = when {
                    wifiRes is RouterResult.Error -> wifiRes.userMessageAr
                    devicesRes is RouterResult.Error -> devicesRes.userMessageAr
                    else -> null
                }
                state.copy(
                    isLoadingData = false,
                    wifiConfigs = newConfigs,
                    connectedDevices = newDevices,
                    statusBanner = errMsg ?: state.statusBanner
                )
            }
        }
    }

    fun saveWifiConfig(config: WifiBandConfig) {
        val driver = _uiState.value.activeDriver ?: return
        val ssidCheck = WifiValidation.validateSsid(config.ssid)
        if (!ssidCheck.isValid) {
            _uiState.update { it.copy(statusBanner = ssidCheck.errorMessageAr) }
            return
        }
        val passCheck = WifiValidation.validatePassword(config.password)
        if (!passCheck.isValid) {
            _uiState.update { it.copy(statusBanner = passCheck.errorMessageAr) }
            return
        }
        val maxCheck = WifiValidation.validateMaxClients(config.maxClients, config.maxClientsLimit)
        if (!maxCheck.isValid) {
            _uiState.update { it.copy(statusBanner = maxCheck.errorMessageAr) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingData = true) }
            when (val res = driver.updateWifiConfig(config)) {
                is RouterResult.Success -> {
                    val updatedList = _uiState.value.wifiConfigs.map {
                        if (it.band == config.band) config else it
                    }
                    _uiState.update {
                        it.copy(
                            isLoadingData = false,
                            wifiConfigs = updatedList,
                            statusBanner = "حفظنا التغييرات — الواي فاي هيفصل ثواني ويرجع تاني"
                        )
                    }
                }
                is RouterResult.Error -> {
                    _uiState.update {
                        it.copy(isLoadingData = false, statusBanner = res.userMessageAr)
                    }
                }
            }
        }
    }

    fun saveMaxClients(band: WifiBand, maxClients: Int) {
        val driver = _uiState.value.activeDriver ?: return
        val limit = _uiState.value.wifiConfigs.firstOrNull { it.band == band }?.maxClientsLimit ?: 32
        val validation = WifiValidation.validateMaxClients(maxClients, limit)
        if (!validation.isValid) {
            _uiState.update { it.copy(statusBanner = validation.errorMessageAr) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingData = true) }
            when (val res = driver.setMaxClients(band, maxClients)) {
                is RouterResult.Success -> {
                    val updatedList = _uiState.value.wifiConfigs.map {
                        if (it.band == band) it.copy(maxClients = maxClients) else it
                    }
                    _uiState.update {
                        it.copy(
                            isLoadingData = false,
                            wifiConfigs = updatedList,
                            statusBanner = "تمام، محدش هيدخل أكتر من $maxClients أجهزة"
                        )
                    }
                }
                is RouterResult.Error -> {
                    _uiState.update {
                        it.copy(isLoadingData = false, statusBanner = res.userMessageAr)
                    }
                }
            }
        }
    }

    fun showRebootDialog() {
        _uiState.update { it.copy(isRebootDialogVisible = true, isRebooting = false, rebootCountdownSeconds = 60) }
    }

    fun dismissRebootDialog() {
        if (!_uiState.value.isRebooting) {
            _uiState.update { it.copy(isRebootDialogVisible = false) }
        }
    }

    fun confirmReboot() {
        val driver = _uiState.value.activeDriver ?: return
        val demo = _uiState.value.isDemoMode
        viewModelScope.launch {
            _uiState.update { it.copy(isRebooting = true, rebootCountdownSeconds = if (demo) 3 else 45) }
            when (val res = driver.reboot()) {
                is RouterResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isRebooting = false,
                            isRebootDialogVisible = false,
                            statusBanner = res.userMessageAr
                        )
                    }
                    return@launch
                }
                is RouterResult.Success -> Unit
            }
            val total = if (demo) 3 else 45
            for (sec in total downTo 1) {
                _uiState.update { it.copy(rebootCountdownSeconds = sec) }
                delay(1000)
            }
            _uiState.update {
                it.copy(
                    isRebooting = false,
                    isRebootDialogVisible = false,
                    statusBanner = "الراوتر قام واشتغل تاني تمام"
                )
            }
            refreshDashboardData()
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            credentialStore.setThemeMode(mode)
        }
    }

    fun setBiometricEnabled(enabled: Boolean) {
        viewModelScope.launch {
            credentialStore.setBiometricEnabled(enabled)
        }
    }

    fun deleteSavedProfile(routerKey: String) {
        viewModelScope.launch {
            credentialStore.deleteProfile(routerKey)
            _uiState.update { it.copy(statusBanner = "مسحنا بيانات الراوتر ده") }
        }
    }

    fun copyTextToClipboard(label: String, text: String, bannerMessage: String) {
        val clipboard = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        _uiState.update { it.copy(statusBanner = bannerMessage) }
    }

    fun copyDiagnosticReport() {
        val detected = _uiState.value.detectedRouter
        if (detected == null) {
            _uiState.update { it.copy(statusBanner = "افتح عالراوتر الأول عشان نجمع بياناته") }
            return
        }
        val report = RouterDetector.buildSanitizedDiagnosticReport(
            detected = detected,
            driverDebugTrace = _uiState.value.activeDriver?.getDebugSummary()
        )
        copyTextToClipboard(
            label = "Gemeli Router Diagnostic",
            text = report,
            bannerMessage = "نسخنا معلومات الراوتر (من غير أي باسورد)"
        )
    }

    fun checkForUpdates(manual: Boolean = true) {
        val endpoint = UpdateConfig.resolvedEndpoint()
        if (endpoint == null) {
            if (manual) {
                _uiState.update {
                    it.copy(statusBanner = "التحديث التلقائي جاهز — ضيف رابط GitHub Releases في UpdateConfig")
                }
            }
            return
        }
        if (!updateChecker.hasInternet(getApplication())) {
            if (manual) {
                _uiState.update { it.copy(statusBanner = "مفيش إنترنت دلوقتي عشان ندور على تحديثات") }
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isCheckingUpdate = true) }
            val info = updateChecker.checkForUpdate(
                currentVersionName = BuildConfig.VERSION_NAME,
                currentVersionCode = BuildConfig.VERSION_CODE,
                endpointUrl = endpoint
            )
            val skipped = runCatching { credentialStore.preferencesFlow.first().skippedUpdateVersion }
                .getOrDefault(appPreferences.value.skippedUpdateVersion)
            _uiState.update { state ->
                val shouldShow = info != null && (manual || info.isForced || info.versionName != skipped)
                state.copy(
                    isCheckingUpdate = false,
                    availableUpdate = if (shouldShow) info else state.availableUpdate,
                    statusBanner = when {
                        shouldShow -> state.statusBanner
                        manual && info == null -> "أنت على آخر إصدار (${BuildConfig.VERSION_NAME})"
                        else -> state.statusBanner
                    }
                )
            }
        }
    }

    fun dismissUpdateDialog() {
        _uiState.update { it.copy(availableUpdate = null) }
    }

    fun skipCurrentUpdate() {
        val version = _uiState.value.availableUpdate?.versionName ?: return
        _uiState.update { it.copy(availableUpdate = null) }
        viewModelScope.launch {
            credentialStore.setSkippedUpdateVersion(version)
        }
    }

    fun activeCapabilities(): RouterCapabilities {
        return _uiState.value.activeDriver?.capabilities ?: RouterCapabilities()
    }

    override fun onCleared() {
        super.onCleared()
        wifiBinder.unbindProcess()
    }
}
