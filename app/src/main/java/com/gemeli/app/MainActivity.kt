package com.gemeli.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gemeli.app.core.security.BiometricHelper
import com.gemeli.app.ui.GemeliViewModel
import com.gemeli.app.ui.components.SoftIconBadge
import com.gemeli.app.ui.navigation.GemeliAppContent
import com.gemeli.app.ui.theme.GemeliTheme

class MainActivity : FragmentActivity() {

    private val viewModel: GemeliViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val prefs by viewModel.appPreferences.collectAsStateWithLifecycle()
            val savedProfiles by viewModel.savedProfiles.collectAsStateWithLifecycle()
            val canUseBio = BiometricHelper.canAuthenticate(this)

            GemeliTheme(themeMode = prefs.themeMode) {
                val requiresGate = prefs.biometricEnabled && canUseBio && !uiState.biometricUnlocked
                if (requiresGate) {
                    LaunchedEffect(Unit) {
                        BiometricHelper.authenticate(
                            activity = this@MainActivity,
                            onSuccess = { viewModel.markBiometricUnlocked() },
                            onError = {}
                        )
                    }
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            SoftIconBadge(
                                icon = Icons.Rounded.Fingerprint,
                                tint = MaterialTheme.colorScheme.primary,
                                size = 72.dp,
                                iconSize = 36.dp,
                                cornerRadius = 22.dp
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = "Gemeli مقفول بالبصمة",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Button(
                                onClick = {
                                    BiometricHelper.authenticate(
                                        activity = this@MainActivity,
                                        onSuccess = { viewModel.markBiometricUnlocked() },
                                        onError = {}
                                    )
                                }
                            ) {
                                Text("افتح بالبصمة")
                            }
                        }
                    }
                } else {
                    GemeliAppContent(
                        uiState = uiState,
                        preferences = prefs,
                        savedProfiles = savedProfiles,
                        canUseBiometrics = canUseBio,
                        viewModel = viewModel
                    )
                }
            }
        }
    }
}
