package ru.ozero.desktop.settings

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun GfVpnCyberportalConsentDialog(
    loading: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onQuickStart: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(desktopString("desktop_engine_gfvpn_source")) },
        text = {
            Column(
                Modifier.heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("gfvpn-cyberportal-consent-body"),
            ) {
                val consent = desktopString("desktop_engine_gfvpn_consent")
                val quick = if (onQuickStart != null) " " + desktopString("desktop_engine_gfvpn_quick_consent") else ""
                Text(consent + quick)
                if (loading) {
                    Text(desktopString("desktop_engine_gfvpn_loading_catalog"))
                }
            }
        },
        confirmButton = {
            Column {
                if (onQuickStart != null) {
                    TextButton(
                        enabled = !loading,
                        onClick = onQuickStart,
                        modifier = Modifier.testTag("gfvpn-cyberportal-consent-quick-start"),
                    ) { Text(desktopString("desktop_engine_gfvpn_load_connect")) }
                }
                TextButton(
                    enabled = !loading,
                    onClick = onConfirm,
                    modifier = Modifier.testTag("gfvpn-cyberportal-consent-confirm"),
                ) { Text(desktopString("desktop_engine_gfvpn_load_catalog")) }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("gfvpn-cyberportal-consent-cancel"),
            ) { Text(desktopString("singbox_cancel")) }
        },
    )
}
