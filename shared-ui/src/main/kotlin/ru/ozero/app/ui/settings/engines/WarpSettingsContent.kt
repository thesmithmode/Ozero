package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WarpHeader(
    title: String,
    backLabel: String,
    infoLabel: String,
    onBack: () -> Unit,
    onInfo: (() -> Unit)?,
) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backLabel)
            }
        },
        actions = {
            if (onInfo != null) {
                IconButton(
                    onClick = onInfo,
                    modifier = Modifier.testTag("warp_info_button"),
                ) {
                    Icon(Icons.Filled.Info, contentDescription = infoLabel)
                }
            }
        },
    )
}

@Composable
internal fun WarpEmptyCard(
    title: String,
    errorMessage: String?,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
            )
            if (errorMessage != null) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            actions()
        }
    }
}

@Composable
internal fun WarpEmptyActions(
    generate: String,
    importFile: String,
    onGenerate: () -> Unit,
    onImport: () -> Unit,
    canGenerate: Boolean = true,
    canImport: Boolean = true,
    generateTag: String = "warp_generate_button",
    importTag: String = "warp_import_button_empty",
    extraAction: (@Composable () -> Unit)? = null,
) {
    Button(
        onClick = onGenerate,
        enabled = canGenerate,
        modifier = Modifier.fillMaxWidth().testTag(generateTag),
    ) {
        Text(generate)
    }
    OutlinedButton(
        onClick = onImport,
        enabled = canImport,
        modifier = Modifier.fillMaxWidth().testTag(importTag),
    ) {
        Text(importFile)
    }
    extraAction?.invoke()
}

@Composable
internal fun WarpActionRow(
    generate: String,
    importFile: String,
    cooldown: String?,
    onGenerate: () -> Unit,
    onImport: () -> Unit,
    modifier: Modifier = Modifier,
    canGenerate: Boolean = true,
    canImport: Boolean = true,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (cooldown != null) {
            Text(
                text = cooldown,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onGenerate,
                enabled = canGenerate,
                modifier = Modifier.weight(1f).testTag("warp_generate_button"),
            ) {
                Text(generate)
            }
            OutlinedButton(
                onClick = onImport, enabled = canImport, modifier = Modifier.weight(1f).testTag("warp_import_button"),
            ) {
                Text(importFile)
            }
        }
    }
}
