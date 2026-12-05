package com.gemeli.app.ui.navigation

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.gemeli.app.core.security.AppPreferences
import com.gemeli.app.core.security.RouterProfile
import com.gemeli.app.core.security.ThemeMode
import com.gemeli.app.ui.AppScreen
import com.gemeli.app.ui.GemeliUiState
import com.gemeli.app.ui.GemeliViewModel
import com.gemeli.app.ui.components.AppUpdateDialog
import com.gemeli.app.ui.components.RebootDialog
import com.gemeli.app.ui.screens.dashboard.DashboardScreen
import com.gemeli.app.ui.screens.devices.ConnectedDevicesScreen
import com.gemeli.app.ui.screens.discovery.DiscoveryScreen
import com.gemeli.app.ui.screens.login.LoginScreen
import com.gemeli.app.ui.screens.settings.SettingsScreen
import com.gemeli.app.ui.screens.webview.SmartWebViewScreen
import com.gemeli.app.ui.screens.wifi.WifiSettingsScreen

@Composable
fun GemeliAppContent(
    uiState: GemeliUiState,
    preferences: AppPreferences,
    savedProfiles: List<RouterProfile>,
    canUseBiometrics: Boolean,
    viewModel: GemeliViewModel
) {
    var routerPageBack by rememberSaveable { mutableStateOf(AppScreen.LOGIN) }
    BackHandler(
        enabled = uiState.currentScreen in setOf(
            AppScreen.WIFI_SETTINGS,
            AppScreen.DEVICES,
            AppScreen.SETTINGS
        )
    ) {
        viewModel.navigateTo(AppScreen.DASHBOARD)
    }

    when (uiState.currentScreen) {
        AppScreen.DISCOVERY -> DiscoveryScreen(
            uiState = uiState,
            onRetry = viewModel::startDiscovery,
            onManualSetup = { viewModel.enterManualRouterSetup() },
            onEnterPreview = viewModel::enterDemoPreview
        )

        AppScreen.LOGIN -> LoginScreen(
            uiState = uiState,
            onSelectModel = viewModel::selectRouterModel,
            onUsernameChange = { viewModel.updateLoginFields(username = it) },
            onPasswordChange = { viewModel.updateLoginFields(password = it) },
            onSaveToggle = { viewModel.updateLoginFields(save = it) },
            onLoginClick = { viewModel.loginToRouter() },
            onChangeGatewayIp = viewModel::updateGatewayAndRediscover,
            onRediscover = { viewModel.startDiscovery(skipAutoLogin = true) },
            onOpenPreview = viewModel::enterDemoPreview,
            onOpenFallbackWebView = {
                routerPageBack = AppScreen.LOGIN
                viewModel.navigateTo(AppScreen.WEBVIEW)
            },
            onCopyDiagnostic = viewModel::copyDiagnosticReport,
            onBannerShown = viewModel::clearBanner
        )

        AppScreen.DASHBOARD -> DashboardScreen(
            uiState = uiState,
            onRefresh = viewModel::refreshDashboardData,
            onOpenWifiSettings = { viewModel.navigateTo(AppScreen.WIFI_SETTINGS) },
            onOpenDevices = { viewModel.navigateTo(AppScreen.DEVICES) },
            onOpenReboot = viewModel::showRebootDialog,
            onOpenWebView = {
                routerPageBack = AppScreen.DASHBOARD
                viewModel.navigateTo(AppScreen.WEBVIEW)
            },
            onOpenSettings = { viewModel.navigateTo(AppScreen.SETTINGS) },
            onBannerShown = viewModel::clearBanner
        )

        AppScreen.WIFI_SETTINGS -> WifiSettingsScreen(
            uiState = uiState,
            onBack = { viewModel.navigateTo(AppScreen.DASHBOARD) },
            onSaveConfig = viewModel::saveWifiConfig,
            onCopyPassword = { pass ->
                viewModel.copyTextToClipboard("Wi-Fi Password", pass, "نسخنا الباسورد تمام")
            },
            onBannerShown = viewModel::clearBanner
        )

        AppScreen.DEVICES -> ConnectedDevicesScreen(
            uiState = uiState,
            onBack = { viewModel.navigateTo(AppScreen.DASHBOARD) },
            onRefresh = viewModel::refreshDashboardData,
            onBannerShown = viewModel::clearBanner
        )

        AppScreen.WEBVIEW -> SmartWebViewScreen(
            baseUrl = uiState.detectedRouter?.baseUrl ?: "http://192.168.1.1",
            gatewayIp = uiState.detectedRouter?.gatewayIp ?: "192.168.1.1",
            username = uiState.loginUsername,
            password = uiState.loginPassword,
            routerClient = viewModel.routerPageClient,
            onBack = {
                viewModel.navigateTo(routerPageBack)
                routerPageBack = AppScreen.LOGIN
            }
        )

        AppScreen.SETTINGS -> SettingsScreen(
            preferences = preferences,
            savedProfiles = savedProfiles,
            canUseBiometrics = canUseBiometrics,
            statusBanner = uiState.statusBanner,
            isCheckingUpdate = uiState.isCheckingUpdate,
            onBack = { viewModel.navigateTo(AppScreen.DASHBOARD) },
            onThemeModeChange = { mode: ThemeMode -> viewModel.setThemeMode(mode) },
            onBiometricToggle = viewModel::setBiometricEnabled,
            onDeleteProfile = viewModel::deleteSavedProfile,
            onChangeRouterModel = viewModel::openChangeRouterModel,
            onCheckUpdates = { viewModel.checkForUpdates(manual = true) },
            onExportDiagnostic = viewModel::copyDiagnosticReport,
            onBannerShown = viewModel::clearBanner
        )
    }

    if (uiState.isRebootDialogVisible) {
        RebootDialog(
            isRebooting = uiState.isRebooting,
            countdownSeconds = uiState.rebootCountdownSeconds,
            onConfirm = viewModel::confirmReboot,
            onDismiss = viewModel::dismissRebootDialog
        )
    }

    val pendingUpdate = uiState.availableUpdate
    if (pendingUpdate != null) {
        val context = LocalContext.current
        AppUpdateDialog(
            update = pendingUpdate,
            onUpdate = {
                if (pendingUpdate.downloadUrl.startsWith("https://", ignoreCase = true)) {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(pendingUpdate.downloadUrl)))
                    }
                }
                viewModel.dismissUpdateDialog()
            },
            onSkip = viewModel::skipCurrentUpdate,
            onDismiss = viewModel::dismissUpdateDialog
        )
    }
}
