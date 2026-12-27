package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette

internal data class WarpProfilePresentation(
    val id: String,
    val name: String,
    val endpoint: String,
    val selected: Boolean,
    val detail: String? = null,
)

internal data class WarpProfileCallbacks(
    val onSelect: (String) -> Unit,
    val onEdit: (String) -> Unit,
    val onDelete: (String) -> Unit,
)

/** Profile rows and their actions shared by the Android and desktop screens. */
@Composable
internal fun WarpProfileListContent(
    profiles: List<WarpProfilePresentation>,
    callbacks: WarpProfileCallbacks,
    enabled: Boolean = true,
    role: Role? = null,
    containerColor: Color = OzeroPalette.Bg1,
    editLabel: String? = null,
    deleteLabel: String? = null,
    error: String? = null,
    lazy: Boolean = false,
    footer: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 80.dp,
) {
    val row: @Composable (WarpProfilePresentation) -> Unit = { profile ->
        WarpProfileCard(
            name = profile.name,
            endpoint = profile.endpoint,
            selected = profile.selected,
            onSelect = { callbacks.onSelect(profile.id) },
            enabled = enabled,
            role = role,
            containerColor = containerColor,
            detail = {
                profile.detail?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            },
        ) {
            IconButton(
                modifier = editLabel?.let { label -> Modifier.semantics { text = AnnotatedString(label) } } ?: Modifier,
                enabled = enabled,
                onClick = { callbacks.onEdit(profile.id) },
            ) { Icon(Icons.Filled.Edit, contentDescription = null) }
            IconButton(
                modifier = deleteLabel?.let { label ->
                    Modifier.semantics { text = AnnotatedString(label) }
                } ?: Modifier,
                enabled = enabled,
                onClick = { callbacks.onDelete(profile.id) },
            ) { Icon(Icons.Filled.Delete, contentDescription = null) }
        }
    }
    if (lazy) {
        LazyColumn(
            modifier = modifier,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (error != null) {
                item {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
            items(profiles, key = { it.id }) { row(it) }
            if (footer != null) item { footer() }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            profiles.forEach { row(it) }
            footer?.invoke()
        }
    }
}
