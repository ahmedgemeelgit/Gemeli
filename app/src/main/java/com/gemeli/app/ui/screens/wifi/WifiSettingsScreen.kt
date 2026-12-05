package com.gemeli.app.ui.screens.wifi

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.gemeli.app.domain.router.WifiBand
import com.gemeli.app.domain.router.WifiBandConfig
import com.gemeli.app.domain.router.WifiValidation
import com.gemeli.app.ui.GemeliUiState
import com.gemeli.app.ui.components.QrCodeDialog
import com.gemeli.app.ui.theme.AmberDark
import com.gemeli.app.ui.theme.AmberLight
import kotlin.math.roundToInt

@Composable
fun WifiSettingsScreen(
    uiState: GemeliUiState,
    onBack: () -> Unit,
    onSaveConfig: (WifiBandConfig) -> Unit,
    onCopyPassword: (String) -> Unit,
    onBannerShown: () -> Unit
) {
    val configs = uiState.wifiConfigs
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.statusBanner) {
        val msg = uiState.statusBanner
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            onBannerShown()
        }
    }

    var selectedBand by remember { mutableStateOf(WifiBand.BAND_2_4GHZ) }
    val activeConfig = configs.firstOrNull { it.band == selectedBand } ?: configs.firstOrNull()
    val dark = isSystemInDarkTheme()
    val amber = if (dark) AmberDark else AmberLight
    val maxLimit = activeConfig?.maxClientsLimit ?: 32
    val supportsMaxClients = uiState.activeDriver?.capabilities?.supportsMaxClients != false

    var ssidDraft by remember(activeConfig) { mutableStateOf(activeConfig?.ssid.orEmpty()) }
    var passDraft by remember(activeConfig) { mutableStateOf(activeConfig?.password.orEmpty()) }
    var hiddenDraft by remember(activeConfig) { mutableStateOf(activeConfig?.isHidden == true) }
    var maxClientsDraft by remember(activeConfig) { mutableIntStateOf(activeConfig?.maxClients ?: 16) }
    var showPass by remember { mutableStateOf(false) }
    var showQrDialog by remember { mutableStateOf(false) }
    var showSaveConfirm by remember { mutableStateOf(false) }

    val passValidation = WifiValidation.validatePassword(passDraft)
    val ssidValidation = WifiValidation.validateSsid(ssidDraft)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "رجوع")
                }
                Column {
                    Text(
                        text = "ظبط الواي فاي",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "الاسم والباسورد وعدد الأجهزة أو QR لأصحابك",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (configs.size > 1) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    configs.forEachIndexed { idx, cfg ->
                        SegmentedButton(
                            selected = cfg.band == selectedBand,
                            onClick = { selectedBand = cfg.band },
                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = configs.size)
                        ) {
                            Text("شبكة ${cfg.band.label}")
                        }
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    OutlinedTextField(
                        value = ssidDraft,
                        onValueChange = { ssidDraft = it },
                        label = { Text("اسم الشبكة (SSID)") },
                        isError = !ssidValidation.isValid,
                        supportingText = ssidValidation.errorMessageAr?.let { err -> { Text(err) } },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "باسورد الواي فاي",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = { onCopyPassword(passDraft) }) {
                                Text("انسخ الباسورد")
                            }
                        }
                        OutlinedTextField(
                            value = passDraft,
                            onValueChange = { passDraft = it },
                            trailingIcon = {
                                TextButton(onClick = { showPass = !showPass }) {
                                    Text(if (showPass) "خبّي" else "وريني")
                                }
                            },
                            visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                            isError = !passValidation.isValid,
                            supportingText = passValidation.errorMessageAr?.let { err -> { Text(err) } },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "اخفي الشبكة",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "الشبكة مش هتظهر في البحث، هتحتاج تكتب اسمها بإيدك",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = hiddenDraft,
                            onCheckedChange = { hiddenDraft = it }
                        )
                    }

                    if (supportsMaxClients) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "أكبر عدد أجهزة يدخلوا",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "أكتر عدد ينفع يشتغل على الشبكة دي مع بعض",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = amber.copy(alpha = 0.14f)
                                ) {
                                    Text(
                                        text = "$maxClientsDraft",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = amber,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                                    )
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                FilledTonalIconButton(
                                    onClick = { if (maxClientsDraft > 1) maxClientsDraft-- }
                                ) {
                                    Text("−", style = MaterialTheme.typography.titleLarge)
                                }
                                Slider(
                                    value = maxClientsDraft.toFloat(),
                                    onValueChange = { maxClientsDraft = it.roundToInt().coerceIn(1, maxLimit) },
                                    valueRange = 1f..maxLimit.toFloat(),
                                    modifier = Modifier.weight(1f)
                                )
                                FilledTonalIconButton(
                                    onClick = { if (maxClientsDraft < maxLimit) maxClientsDraft++ }
                                ) {
                                    Text("+", style = MaterialTheme.typography.titleLarge)
                                }
                            }

                            if (maxClientsDraft < uiState.connectedDevices.size) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = amber.copy(alpha = 0.14f),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "خلي بالك: العدد ده أقل من الأجهزة اللي شغالة دلوقتي (${uiState.connectedDevices.size})، ممكن أجهزة تفصل.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = amber,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = { showQrDialog = true },
                enabled = ssidDraft.isNotBlank() && passDraft.length >= 8,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
            ) {
                Icon(Icons.Rounded.QrCode2, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.size(8.dp))
                Text("وريني QR Code للواي فاي")
            }

            Button(
                onClick = { showSaveConfirm = true },
                enabled = ssidValidation.isValid && passValidation.isValid && activeConfig != null && !uiState.isLoadingData,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text("احفظ التغييرات", fontWeight = FontWeight.Bold)
            }
        }
    }

    if (showQrDialog) {
        QrCodeDialog(
            ssid = ssidDraft.trim(),
            password = passDraft,
            isHidden = hiddenDraft,
            onCopyPassword = { onCopyPassword(passDraft) },
            onDismiss = { showQrDialog = false }
        )
    }

    if (showSaveConfirm && activeConfig != null) {
        AlertDialog(
            onDismissRequest = { showSaveConfirm = false },
            title = { Text("نحفظ التغييرات؟") },
            text = {
                Text("لو غيّرت اسم الشبكة أو الباسورد، الواي فاي هيفصل ثواني وهتحتاج تتصل بالبيانات الجديدة.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showSaveConfirm = false
                        onSaveConfig(
                            activeConfig.copy(
                                ssid = ssidDraft.trim(),
                                password = passDraft,
                                isHidden = hiddenDraft,
                                maxClients = if (supportsMaxClients) maxClientsDraft else activeConfig.maxClients
                            )
                        )
                    }
                ) {
                    Text("أيوة احفظ")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showSaveConfirm = false }) {
                    Text("بلاش")
                }
            }
        )
    }
}
