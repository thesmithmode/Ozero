package ru.ozero.app.ui.servers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedServersScreen(
    state: SharedServersState,
    labels: ServersLabels,
    onBack: () -> Unit,
    onEntrySelect: (String) -> Unit,
    onExitSelect: (String) -> Unit,
    onSavePair: () -> Unit,
    onClearPair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.testTag(ServersTestTags.SCREEN),
        topBar = {
            TopAppBar(
                title = { Text(labels.title) },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag(ServersTestTags.BACK),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = labels.back,
                        )
                    }
                },
            )
        },
    ) { padding ->
        when (state) {
            SharedServersState.Loading -> LoadingBody(padding)
            SharedServersState.Empty -> EmptyBody(padding, labels)
            is SharedServersState.Content ->
                ContentBody(
                    padding = padding,
                    state = state,
                    labels = labels,
                    onEntrySelect = onEntrySelect,
                    onExitSelect = onExitSelect,
                    onSavePair = onSavePair,
                    onClearPair = onClearPair,
                )
        }
    }
}

@Composable
private fun LoadingBody(padding: PaddingValues) {
    Box(
        modifier = Modifier.fillMaxSize().padding(padding),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(modifier = Modifier.testTag(ServersTestTags.LOADING))
    }
}

@Composable
private fun EmptyBody(padding: PaddingValues, labels: ServersLabels) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(24.dp)
            .testTag(ServersTestTags.EMPTY),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = labels.empty,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun ContentBody(
    padding: PaddingValues,
    state: SharedServersState.Content,
    labels: ServersLabels,
    onEntrySelect: (String) -> Unit,
    onExitSelect: (String) -> Unit,
    onSavePair: () -> Unit,
    onClearPair: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ServerDropdown(
            label = labels.entry,
            servers = state.servers,
            selectedId = state.entryId,
            onSelect = onEntrySelect,
            tag = ServersTestTags.ENTRY_DROPDOWN,
            optionTagPrefix = ServersTestTags.ENTRY_OPTION_PREFIX,
        )
        ServerDropdown(
            label = labels.exit,
            servers = state.servers,
            selectedId = state.exitId,
            onSelect = onExitSelect,
            tag = ServersTestTags.EXIT_DROPDOWN,
            optionTagPrefix = ServersTestTags.EXIT_OPTION_PREFIX,
        )
        PreviewCard(state, labels)
        ServerActions(
            canSave = state.canSave,
            labels = labels,
            onSavePair = onSavePair,
            onClearPair = onClearPair,
        )
    }
}

@Composable
private fun ServerActions(
    canSave: Boolean,
    labels: ServersLabels,
    onSavePair: () -> Unit,
    onClearPair: () -> Unit,
) {
    BoxWithConstraints {
        val compact = maxWidth < 360.dp || LocalDensity.current.fontScale > 1f
        val content: @Composable (Modifier) -> Unit = { buttonModifier ->
            Button(
                onClick = onSavePair,
                enabled = canSave,
                modifier = buttonModifier.testTag(ServersTestTags.SAVE),
            ) {
                Text(labels.save)
            }
            OutlinedButton(
                onClick = onClearPair,
                enabled = canSave,
                modifier = buttonModifier.testTag(ServersTestTags.CLEAR),
            ) {
                Text(labels.clear)
            }
        }
        if (compact) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                content(Modifier.fillMaxWidth())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                content(Modifier)
            }
        }
    }
}

@Composable
private fun ServerDropdown(
    label: String,
    servers: List<SharedServer>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    tag: String,
    optionTagPrefix: String,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = servers.firstOrNull { it.id == selectedId }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .testTag(tag),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(text = label, style = MaterialTheme.typography.labelMedium)
            Text(
                text = selected?.label() ?: "-",
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            servers.forEach { server ->
                DropdownMenuItem(
                    text = {
                        Text(server.label())
                    },
                    onClick = {
                        onSelect(server.id)
                        expanded = false
                    },
                    modifier = Modifier.testTag(optionTagPrefix + server.id),
                )
            }
        }
    }
}

private fun SharedServer.label(): String = "$country - $protocol ($role)"

@Composable
private fun PreviewCard(state: SharedServersState.Content, labels: ServersLabels) {
    Card(modifier = Modifier.fillMaxWidth().testTag(ServersTestTags.PREVIEW)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = labels.previewTitle,
                style = MaterialTheme.typography.labelMedium,
            )
            val entry = state.entry
            val exit = state.exit
            val text = if (entry != null && exit != null && state.canSave) {
                labels.previewFormat(entry.country, entry.protocol, exit.country, exit.protocol)
            } else {
                labels.previewUnset
            }
            Text(text = text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

data class SharedServer(val id: String, val country: String, val role: String, val protocol: String)

sealed interface SharedServersState {
    data object Loading : SharedServersState

    data object Empty : SharedServersState

    data class Content(
        val servers: List<SharedServer>,
        val entryId: String?,
        val exitId: String?,
    ) : SharedServersState {
        val entry get() = servers.firstOrNull { it.id == entryId }
        val exit get() = servers.firstOrNull { it.id == exitId }
        val canSave get() = entry?.protocol == "vless" && exit?.protocol == "vless" && entryId != exitId
    }
}

data class ServersLabels(
    val title: String,
    val back: String,
    val empty: String,
    val entry: String,
    val exit: String,
    val save: String,
    val clear: String,
    val previewTitle: String,
    val previewUnset: String,
    val previewFormat: (String, String, String, String) -> String,
)
