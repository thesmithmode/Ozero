package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal data class SingboxChainStepPresentation(
    val name: String,
    val stepLabel: String,
    val removeLabel: String,
    val first: Boolean,
    val last: Boolean,
    val enabled: Boolean = true,
    val removeEnabled: Boolean = enabled,
)

/** Android's chain row with platform-owned ordering and persistence. */
@Composable
internal fun SingboxChainStepRow(
    presentation: SingboxChainStepPresentation,
    onRemove: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    testTagPrefix: String? = null,
) {
    fun tag(suffix: String) = testTagPrefix?.let { Modifier.testTag(it + suffix) } ?: Modifier
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(presentation.name, style = MaterialTheme.typography.bodyMedium)
            Text(
                presentation.stepLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(
            onClick = onMoveUp,
            enabled = presentation.enabled && !presentation.first,
            modifier = Modifier.size(36.dp).then(tag("up")),
        ) { Icon(Icons.Default.KeyboardArrowUp, contentDescription = null) }
        IconButton(
            onClick = onMoveDown,
            enabled = presentation.enabled && !presentation.last,
            modifier = Modifier.size(36.dp).then(tag("down")),
        ) { Icon(Icons.Default.KeyboardArrowDown, contentDescription = null) }
        IconButton(
            onClick = onRemove,
            enabled = presentation.removeEnabled,
            modifier = Modifier.size(36.dp).then(tag("remove")),
        ) { Icon(Icons.Default.Delete, contentDescription = presentation.removeLabel) }
    }
}
