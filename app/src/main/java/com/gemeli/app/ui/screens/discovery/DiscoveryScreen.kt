package com.gemeli.app.ui.screens.discovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.gemeli.app.ui.GemeliUiState
import com.gemeli.app.ui.components.GemeliBrandLogo
import com.gemeli.app.ui.components.SoftIconBadge

@Composable
fun DiscoveryScreen(
    uiState: GemeliUiState,
    onRetry: () -> Unit,
    onManualSetup: () -> Unit,
    onEnterPreview: () -> Unit
) {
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
            val wifiConnected = uiState.wifiInfo?.isConnectedToWifi == true

            if (wifiConnected || uiState.isDiscovering) {
                GemeliBrandLogo(size = 76.dp, cornerRadius = 22.dp)
            } else {
                SoftIconBadge(
                    icon = Icons.Rounded.WifiOff,
                    tint = MaterialTheme.colorScheme.error,
                    size = 72.dp,
                    iconSize = 36.dp,
                    cornerRadius = 22.dp
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "Gemeli",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(8.dp))

            when {
                uiState.isDiscovering -> {
                    Text(
                        text = "بندور على الراوتر بتاعك أوتوماتيك...",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    CircularProgressIndicator(modifier = Modifier.size(36.dp))
                }
                !wifiConnected -> {
                    Text(
                        text = "الواي فاي مقفول — اتصل بشبكة البيت وجرب تاني",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Button(
                        onClick = onRetry,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("جرّب تاني")
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onEnterPreview,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("جرّب الأبلكيشن (وضع معاينة)")
                    }
                }
                else -> {
                    Text(
                        text = uiState.loginError ?: "مش قادرين نوصل للراوتر دلوقتي",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Button(
                        onClick = onRetry,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("جرّب تاني")
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = onManualSetup,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("اختار الراوتر يدوياً")
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onEnterPreview,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("جرّب الأبلكيشن (وضع معاينة)")
                    }
                }
            }
        }
    }
}
