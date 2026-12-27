package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal data class WarpInfoLabels(
    val title: String,
    val intro: String,
    val close: String,
)

internal val WARP_INFO_LINKS = listOf(
    "https://ptechgithub.github.io/wg/",
    "https://warp-mirrors.vercel.app/",
)

@Composable
internal fun WarpInfoDialog(
    labels: WarpInfoLabels,
    onDismiss: () -> Unit,
    onLinkClick: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(labels.title) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(labels.intro, style = MaterialTheme.typography.bodySmall)
                WARP_INFO_LINKS.forEach { url ->
                    TextButton(
                        onClick = { onLinkClick(url) },
                        modifier = Modifier.fillMaxWidth().testTag("warp_info_link_$url"),
                    ) {
                        Text(url, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(labels.close) } },
    )
}
