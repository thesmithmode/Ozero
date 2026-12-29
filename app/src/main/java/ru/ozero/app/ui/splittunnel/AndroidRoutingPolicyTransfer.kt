package ru.ozero.app.ui.splittunnel

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routing.RoutingImportConfirmation
import ru.ozero.shared.routing.RoutingTransferDialog
import ru.ozero.shared.routing.routingEditorText
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupActionKind

internal enum class RoutingImportError {
    TOO_LARGE,
    INVALID,
    UNSUPPORTED,
}

internal sealed interface RoutingImportResult {
    data class Accepted(val config: RoutingConfig) : RoutingImportResult
    data class Rejected(val reason: RoutingImportError) : RoutingImportResult
}

/** Parse without retaining or exposing input in diagnostics. */
internal fun parseAndroidRoutingImport(json: String, sdkInt: Int): RoutingImportResult {
    if (
        json.length > RoutingConfigCodec.MAX_JSON_BYTES ||
        json.toByteArray(Charsets.UTF_8).size > RoutingConfigCodec.MAX_JSON_BYTES
    ) {
        return RoutingImportResult.Rejected(RoutingImportError.TOO_LARGE)
    }
    val config = try {
        RoutingConfigCodec.fromJson(json)
    } catch (_: Exception) {
        return RoutingImportResult.Rejected(RoutingImportError.INVALID)
    }
    return try {
        require(config.finalAction.kind != RoutingGroupActionKind.ENGINE)
        config.groups.forEach { group ->
            validateAndroidGroup(group, sdkInt)
            // Desktop executable names cannot safely be interpreted as Android packages.
            val packagesSupported = group.sources.processNames.all {
                ('.' in it || it == "android") && !it.endsWith(".exe", ignoreCase = true)
            }
            require(packagesSupported)
        }
        RoutingImportResult.Accepted(config)
    } catch (_: IllegalArgumentException) {
        RoutingImportResult.Rejected(RoutingImportError.UNSUPPORTED)
    }
}

private data class PendingRoutingImport(val previous: RoutingConfig?, val next: RoutingConfig)

internal fun canApplyRoutingImport(enabled: Boolean, current: RoutingConfig?, previous: RoutingConfig?): Boolean =
    ru.ozero.shared.routing.canApplyRoutingImport(enabled, current, previous)

@Composable
internal fun AndroidRoutingPolicyTransfer(
    config: RoutingConfig?,
    enabled: Boolean,
    languageTag: String = "ru",
    onImport: (RoutingConfig) -> Unit,
) {
    fun text(key: String) = routingEditorText(key, languageTag)
    var importing by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<RoutingImportError?>(null) }
    var export by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<PendingRoutingImport?>(null) }
    var exportWarning by remember { mutableStateOf(false) }
    var exportFailed by remember { mutableStateOf(false) }

    LaunchedEffect(config) {
        export = null
        exportWarning = false
        exportFailed = false
    }
    LaunchedEffect(enabled) {
        if (!enabled) {
            pending = null
            importing = false
            input = ""
            export = null
            exportWarning = false
            error = null
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text("transfer"), style = MaterialTheme.typography.titleMedium)
        Text(
            text("transfer_warning"),
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                onClick = {
                    importing = !importing
                    input = ""
                    error = null
                    export = null
                },
                enabled = enabled,
            ) { Text(text(if (importing) "close" else "import")) }
            TextButton(onClick = { exportWarning = true }, enabled = enabled && config != null) {
                Text(text("export"))
            }
        }
        if (importing) {
            RoutingTransferImportFields(
                input = input,
                languageTag = languageTag,
                error = error,
                enabled = enabled,
                onInputChange = { value ->
                    if (value.length > RoutingConfigCodec.MAX_JSON_BYTES) {
                        error = RoutingImportError.TOO_LARGE
                    } else {
                        input = value
                        error = null
                    }
                },
                onCheck = {
                    when (val result = parseAndroidRoutingImport(input, Build.VERSION.SDK_INT)) {
                        is RoutingImportResult.Accepted -> pending = PendingRoutingImport(config, result.config)
                        is RoutingImportResult.Rejected -> error = result.reason
                    }
                },
            )
        }
        export?.let { json ->
            SelectionContainer { Text(json, style = MaterialTheme.typography.bodySmall) }
            TextButton(onClick = { export = null }) { Text(text("export_hide")) }
        }
        if (exportFailed) Text(text("export_failed"), color = MaterialTheme.colorScheme.error)
    }

    if (exportWarning) {
        AndroidRoutingExportConfirmation(
            languageTag = languageTag, enabled = enabled && config != null,
            onDismiss = { exportWarning = false },
            onConfirm = {
                if (enabled && config != null) {
                    export = try {
                        RoutingConfigCodec.toJson(config)
                    } catch (_: Exception) {
                        exportFailed = true
                        null
                    }
                    importing = false
                    input = ""
                    error = null
                }
                exportWarning = false
            },
        )
    }
    pending?.let { candidate ->
        RoutingImportConfirmation(
            languageTag = languageTag,
            enabled = canApplyRoutingImport(enabled, config, candidate.previous),
            onDismiss = { pending = null },
            onConfirm = {
                onImport(candidate.next)
                importing = false
                input = ""
                error = null
                pending = null
            },
        )
    }
}

@Composable
private fun AndroidRoutingExportConfirmation(
    languageTag: String,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    RoutingTransferDialog(
        title = routingEditorText("export_title", languageTag),
        message = routingEditorText("export_warning", languageTag),
        confirmLabel = routingEditorText("export_show", languageTag),
        cancelLabel = routingEditorText("cancel", languageTag),
        enabled = enabled,
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
private fun RoutingTransferImportFields(
    languageTag: String,
    input: String,
    error: RoutingImportError?,
    enabled: Boolean,
    onInputChange: (String) -> Unit,
    onCheck: () -> Unit,
) {
    OutlinedTextField(
        value = input,
        onValueChange = onInputChange,
        label = { Text(routingEditorText("paste", languageTag)) },
        modifier = Modifier.fillMaxWidth(),
        minLines = 4,
        enabled = enabled,
    )
    error?.let { reason ->
        Text(
            routingEditorText(
                when (reason) {
                    RoutingImportError.TOO_LARGE -> "json_size"
                    RoutingImportError.INVALID -> "json_invalid"
                    RoutingImportError.UNSUPPORTED -> "json_unsupported"
                },
                languageTag,
            ),
            color = MaterialTheme.colorScheme.error,
        )
    }
    Button(
        onClick = onCheck,
        enabled = enabled && input.isNotBlank() && error != RoutingImportError.TOO_LARGE,
    ) { Text(routingEditorText("check", languageTag)) }
}
