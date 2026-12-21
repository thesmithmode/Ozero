package ru.ozero.app.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import ru.ozero.app.ui.theme.OzeroPalette

internal sealed interface ExitNodeStatus {
    data object Loading : ExitNodeStatus
    data class TextValue(val text: String) : ExitNodeStatus
    data class Error(val text: String) : ExitNodeStatus
    data class Value(val ip: String, val country: String?, val city: String?, val flag: String?) : ExitNodeStatus
}

@Composable
internal fun ExitNodeStatusValue(
    status: ExitNodeStatus,
    loadingText: String,
    refreshText: String,
    unknownText: String,
) {
    when (status) {
        ExitNodeStatus.Loading -> Text(
            text = loadingText,
            style = MaterialTheme.typography.titleMedium,
            color = OzeroPalette.Text,
        )
        is ExitNodeStatus.TextValue -> Text(
            text = status.text,
            style = MaterialTheme.typography.titleMedium,
            color = OzeroPalette.Text,
        )
        is ExitNodeStatus.Error -> {
            Text(
                text = status.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                text = refreshText,
                style = MaterialTheme.typography.bodySmall,
                color = OzeroPalette.Aqua,
            )
        }
        is ExitNodeStatus.Value -> ExitNodeValue(
            ip = status.ip,
            country = status.country,
            city = status.city,
            flag = status.flag,
            unknown = unknownText,
        )
    }
}
