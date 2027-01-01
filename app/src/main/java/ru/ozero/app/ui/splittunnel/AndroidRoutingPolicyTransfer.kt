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

private fun exceedsRoutingImportSize(input: String): Boolean {
    val limit = RoutingConfigCodec.MAX_JSON_BYTES
    // A UTF-16 code unit occupies at most three UTF-8 bytes; ordinary edits need no encoding.
    return input.length > limit || (input.length > limit / 3 && input.toByteArray(Charsets.UTF_8).size > limit)
}

/** Parse without retaining or exposing input in diagnostics. */
internal fun parseAndroidRoutingImport(json: String, sdkInt: Int): RoutingImportResult {
    if (exceedsRoutingImportSize(json)) {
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

internal class AndroidRoutingImportWrites(
    val state: AndroidRoutingPolicyState,
    val editable: Boolean,
    val currentAttempt: () -> Long,
)

private data class SubmittedImportText(val attempt: Long, val text: String)

@Composable
private fun rememberImportSubmission(
    writes: AndroidRoutingImportWrites?,
    onFailure: (String) -> Unit,
): (String, () -> Unit) -> Unit {
    if (writes == null) return { _, submit -> submit() }
    var submitted by remember { mutableStateOf<SubmittedImportText?>(null) }
    val result = writes.state.lastWrite
    LaunchedEffect(submitted, writes.editable, writes.state.writeAttempt, result) {
        val own = submitted ?: return@LaunchedEffect
        if (!writes.editable || writes.state.writeAttempt > own.attempt) {
            submitted = null
        } else if (result?.attempt == own.attempt) {
            submitted = null
            if (result.error != null) onFailure(own.text)
        }
    }
    return { text, submit ->
        val before = writes.currentAttempt()
        submit()
        val after = writes.currentAttempt()
        submitted =
            if (after == before + 1) SubmittedImportText(after, text) else null
    }
}

internal fun canApplyRoutingImport(enabled: Boolean, current: RoutingConfig?, previous: RoutingConfig?): Boolean =
    ru.ozero.shared.routing.canApplyRoutingImport(enabled, current, previous)

@Composable
internal fun AndroidRoutingPolicyTransfer(
    config: RoutingConfig?,
    enabled: Boolean,
    languageTag: String = "ru",
    writes: AndroidRoutingImportWrites? = null,
    onImport: (RoutingConfig) -> Unit,
) {
    var importing by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<RoutingImportError?>(null) }
    var export by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<PendingRoutingImport?>(null) }
    var exportWarning by remember { mutableStateOf(false) }
    var exportFailed by remember { mutableStateOf(false) }

    fun resetImport(open: Boolean = false, text: String = "") {
        importing = open
        input = text
        error = null
    }

    val submit = rememberImportSubmission(writes) { resetImport(open = true, text = it) }

    LaunchedEffect(config, enabled) {
        export = null
        exportWarning = false
        exportFailed = false
    }
    LaunchedEffect(enabled) {
        if (!enabled) {
            pending = null
            resetImport()
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RoutingTransferActions(languageTag, enabled, config != null, importing, onImport = {
            resetImport(open = !importing)
            export = null
            exportFailed = false
        }, onExport = { exportWarning = true })
        if (importing) {
            RoutingTransferImportFields(
                input = input,
                languageTag = languageTag,
                error = error,
                enabled = enabled,
                onInputChange = { input = it },
                onError = { error = it },
                onAccepted = { pending = PendingRoutingImport(config, it) },
            )
        }
        RoutingTransferExportResult(export, exportFailed, languageTag) { export = null }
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
                    resetImport()
                }
                exportWarning = false
            },
        )
    }
    RoutingTransferImportConfirmation(pending, config, enabled, languageTag, onDismiss = { pending = null }) {
        submit(input) { onImport(it) }
        resetImport()
        pending = null
    }
}

@Composable
private fun RoutingTransferImportConfirmation(
    pending: PendingRoutingImport?,
    config: RoutingConfig?,
    enabled: Boolean,
    languageTag: String,
    onDismiss: () -> Unit,
    onConfirm: (RoutingConfig) -> Unit,
) {
    pending?.let { candidate ->
        RoutingImportConfirmation(
            languageTag = languageTag,
            enabled = canApplyRoutingImport(enabled, config, candidate.previous),
            onDismiss = onDismiss,
            onConfirm = { onConfirm(candidate.next) },
        )
    }
}

@Composable
private fun RoutingTransferActions(
    languageTag: String,
    enabled: Boolean,
    hasConfig: Boolean,
    importing: Boolean,
    onImport: () -> Unit,
    onExport: () -> Unit,
) {
    fun text(key: String) = routingEditorText(key, languageTag)
    Text(text("transfer"), style = MaterialTheme.typography.titleMedium)
    Text(text("transfer_warning"), style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onImport, enabled = enabled) { Text(text(if (importing) "close" else "import")) }
        TextButton(onClick = onExport, enabled = enabled && hasConfig) { Text(text("export")) }
    }
}

@Composable
private fun RoutingTransferExportResult(json: String?, failed: Boolean, languageTag: String, onHide: () -> Unit) {
    json?.let {
        SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) }
        TextButton(onClick = onHide) { Text(routingEditorText("export_hide", languageTag)) }
    }
    if (failed) Text(routingEditorText("export_failed", languageTag), color = MaterialTheme.colorScheme.error)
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
    onError: (RoutingImportError?) -> Unit,
    onAccepted: (RoutingConfig) -> Unit,
) {
    OutlinedTextField(
        value = input,
        onValueChange = { value ->
            if (exceedsRoutingImportSize(value)) {
                onError(RoutingImportError.TOO_LARGE)
            } else {
                onInputChange(value)
                onError(null)
            }
        },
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
        onClick = {
            when (val result = parseAndroidRoutingImport(input, Build.VERSION.SDK_INT)) {
                is RoutingImportResult.Accepted -> onAccepted(result.config)
                is RoutingImportResult.Rejected -> onError(result.reason)
            }
        },
        enabled = enabled && input.isNotBlank() && error != RoutingImportError.TOO_LARGE,
    ) { Text(routingEditorText("check", languageTag)) }
}
