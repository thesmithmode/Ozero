package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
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

@Composable
internal fun <T> AutoPriorityRows(
    items: List<T>,
    id: (T) -> String,
    name: (T) -> String,
    onMove: (T, Int) -> Unit,
    header: String?,
    summary: String,
    up: String,
    down: String,
    visible: (T) -> Boolean = { true },
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SettingsTestTags.AUTO_PRIORITY_SECTION)
            .padding(top = 8.dp),
    ) {
        if (header != null) {
            Text(
                text = header,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        items.forEachIndexed { index, engine ->
            if (!visible(engine)) return@forEachIndexed
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .testTag(SettingsTestTags.AUTO_PRIORITY_ITEM_PREFIX + id(engine)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${index + 1}. ${name(engine)}",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { onMove(engine, -1) },
                    enabled = index > 0,
                    modifier = Modifier.testTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + id(engine)),
                ) {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowUp,
                        contentDescription = up,
                    )
                }
                IconButton(
                    onClick = { onMove(engine, 1) },
                    enabled = index < items.lastIndex,
                    modifier = Modifier.testTag(SettingsTestTags.AUTO_PRIORITY_DOWN_PREFIX + id(engine)),
                ) {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowDown,
                        contentDescription = down,
                    )
                }
            }
        }
    }
}

@Composable
internal fun AutoModeWarning(message: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(SettingsTestTags.AUTO_MODE_INACTIVE_WARNING),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
        )
    }
}
