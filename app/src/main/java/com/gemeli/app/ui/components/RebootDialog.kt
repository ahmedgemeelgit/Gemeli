package com.gemeli.app.ui.components

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.gemeli.app.ui.theme.RedDark
import com.gemeli.app.ui.theme.RedLight

@Composable
fun RebootDialog(
    isRebooting: Boolean,
    countdownSeconds: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val redTint = if (isSystemInDarkTheme()) RedDark else RedLight

    AlertDialog(
        onDismissRequest = { if (!isRebooting) onDismiss() },
        icon = {
            SoftIconBadge(
                icon = Icons.Rounded.PowerSettingsNew,
                tint = redTint,
                contentDescription = null
            )
        },
        title = {
            Text(
                text = if (isRebooting) "الراوتر بيرستر دلوقتي..." else "متأكد عايز ترستر الراوتر؟",
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center
            )
        },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (isRebooting) {
                        "الراوتر بيقفل ويقوم تاني، استنى تقريباً $countdownSeconds ثانية وهيرجع يشتغل."
                    } else {
                        "النت والواي فاي هيفصلوا حوالي دقيقة لحد ما الراوتر يقوم تاني."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                if (isRebooting) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            if (!isRebooting) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("بلاش")
                    }
                    Button(
                        onClick = onConfirm,
                        colors = ButtonDefaults.buttonColors(containerColor = redTint),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("أيوة رستر")
                    }
                }
            }
        }
    )
}
