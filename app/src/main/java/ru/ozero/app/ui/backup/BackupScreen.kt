package ru.ozero.app.ui.backup

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.corebackup.BackupCategory

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(
    onBack: () -> Unit,
    viewModel: BackupViewModel = hiltViewModel(),
    importOnly: Boolean = false,
    showTopBar: Boolean = true,
    showWarning: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val preview by viewModel.preview.collectAsStateWithLifecycle()
    val receipt by viewModel.receipt.collectAsStateWithLifecycle()
    val durableBlocked by viewModel.durableBlocked.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    val exportSuccessMsg = stringResource(R.string.backup_export_success)
    val importSuccessMsg = stringResource(R.string.backup_import_success)
    val errorPrefix = stringResource(R.string.backup_error, "")
    val filename = stringResource(R.string.backup_filename)

    var showExportDialog by rememberSaveable { mutableStateOf(false) }
    val documents = rememberBackupDocumentActions(viewModel, filename)

    BackupResultEffects(
        receipt = receipt,
        snackbar = snackbar,
        exportSuccessMsg = exportSuccessMsg,
        importSuccessMsg = importSuccessMsg,
        errorPrefix = errorPrefix,
        viewModel = viewModel,
    )

    Scaffold(
        modifier = modifier,
        topBar = {
            if (showTopBar) {
                TopAppBar(
                    title = { Text(stringResource(R.string.backup_title)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.settings_back),
                            )
                        }
                    },
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar, modifier = Modifier.padding(bottom = 80.dp)) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (showWarning) {
                Text(
                    text = stringResource(R.string.backup_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(8.dp))
            }

            if (state == BackupUiState.InProgress) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
            } else {
                if (!importOnly) {
                    Button(
                        onClick = { showExportDialog = true },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = state == BackupUiState.Idle && !durableBlocked,
                    ) {
                        Text(stringResource(R.string.backup_export_button))
                    }
                }

                OutlinedButton(
                    onClick = documents.openImport,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = state == BackupUiState.Idle && !durableBlocked,
                ) {
                    Text(stringResource(R.string.backup_import_button))
                }
            }
        }
    }

    if (showExportDialog) {
        CategoryPickerDialog(
            title = stringResource(R.string.backup_select_export_title),
            available = BackupCategory.ALL,
            initiallySelected = BackupCategory.ALL,
            onConfirm = { selected ->
                showExportDialog = false
                documents.openExport(selected)
            },
            onDismiss = { showExportDialog = false },
        )
    }

    preview?.let { pending ->
        key(pending.id) {
            CategoryPickerDialog(
                title = stringResource(R.string.backup_select_import_title),
                available = pending.categories,
                initiallySelected = pending.categories,
                warnSingboxReplacement = true,
                onConfirm = { selected -> viewModel.confirmPreview(pending.id, selected) },
                onDismiss = { viewModel.cancelPreview(pending.id) },
                confirmEnabled = !durableBlocked,
            )
        }
    }
}

private class BackupDocumentActions(
    val openImport: () -> Unit,
    val openExport: (Set<BackupCategory>) -> Unit,
)

@Composable
private fun rememberBackupDocumentActions(
    viewModel: BackupViewModel,
    filename: String,
): BackupDocumentActions {
    val context = LocalContext.current
    var pendingExportCategories by remember { mutableStateOf<Set<BackupCategory>>(emptySet()) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri: Uri? ->
        val cats = pendingExportCategories
        pendingExportCategories = emptySet()
        viewModel.completeExportDocument(context, uri, cats)
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        viewModel.completeImportDocument(context, uri)
    }

    return BackupDocumentActions(
        openImport = {
            viewModel.requestImportDocument()?.let { id ->
                try {
                    importLauncher.launch(arrayOf("*/*"))
                } catch (failure: Exception) {
                    viewModel.abandonDocumentRequest(id)
                    throw failure
                }
            }
        },
        openExport = { selected ->
            if (selected.isNotEmpty()) {
                viewModel.requestExportDocument()?.let { id ->
                    pendingExportCategories = selected
                    try {
                        exportLauncher.launch(filename)
                    } catch (failure: Exception) {
                        pendingExportCategories = emptySet()
                        viewModel.abandonDocumentRequest(id)
                        throw failure
                    }
                }
            }
        },
    )
}

@Composable
private fun BackupResultEffects(
    receipt: BackupReceipt?,
    snackbar: SnackbarHostState,
    exportSuccessMsg: String,
    importSuccessMsg: String,
    errorPrefix: String,
    viewModel: BackupViewModel,
) {
    LaunchedEffect(receipt?.id) {
        val result = receipt ?: return@LaunchedEffect
        val message = when (val state = result.state) {
            is BackupUiState.ExportSuccess -> exportSuccessMsg
            is BackupUiState.ImportSuccess -> importSuccessMsg
            is BackupUiState.Error -> "$errorPrefix${state.message}"
            else -> return@LaunchedEffect
        }
        snackbar.showSnackbar(message)
        viewModel.dismissReceipt(result.id)
    }
}

// Preserve only the unconfirmed category draft, never the authorization for a returned document URI.
// An empty selection is significant: a rotation must not silently select every sensitive section.
private val backupCategoryDraftSaver = Saver<Set<BackupCategory>, String>(
    save = { selected -> selected.joinToString(",") { it.name } },
    restore = { encoded ->
        val names = encoded.split(',').toSet()
        BackupCategory.ALL.filterTo(linkedSetOf()) { it.name in names }
    },
)

@Composable
internal fun CategoryPickerDialog(
    title: String,
    available: Set<BackupCategory>,
    initiallySelected: Set<BackupCategory>,
    warnSingboxReplacement: Boolean = false,
    confirmEnabled: Boolean = true,
    onConfirm: (Set<BackupCategory>) -> Unit,
    onDismiss: () -> Unit,
) {
    var selected by rememberSaveable(stateSaver = backupCategoryDraftSaver) { mutableStateOf(initiallySelected) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                val replacingSingbox = BackupCategory.SINGBOX in selected && BackupCategory.SINGBOX in available
                if (warnSingboxReplacement && replacingSingbox) {
                    Text(
                        stringResource(R.string.backup_singbox_replace_warning),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                BackupCategory.ALL.forEach { category ->
                    val enabled = category in available
                    val checked = enabled && category in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            enabled = enabled,
                            onCheckedChange = { isChecked ->
                                selected = if (isChecked) selected + category else selected - category
                            },
                            modifier = Modifier.testTag(BackupTestTags.CATEGORY_CHECKBOX_PREFIX + category.name),
                        )
                        Spacer(Modifier.padding(end = 8.dp))
                        Text(
                            text = stringResource(category.labelRes()),
                            color = if (enabled) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(selected.intersect(available)) },
                enabled = confirmEnabled && selected.intersect(available).isNotEmpty(),
                modifier = Modifier.testTag(BackupTestTags.CATEGORY_CONFIRM),
            ) {
                Text(stringResource(R.string.backup_confirm))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag(BackupTestTags.CATEGORY_CANCEL),
            ) {
                Text(stringResource(R.string.backup_cancel))
            }
        },
    )
}

private fun BackupCategory.labelRes(): Int = when (this) {
    BackupCategory.GENERAL_SETTINGS -> R.string.backup_category_general
    BackupCategory.DNS_HOSTS -> R.string.backup_category_dns_hosts
    BackupCategory.BYEDPI -> R.string.backup_category_byedpi
    BackupCategory.WARP -> R.string.backup_category_warp
    BackupCategory.MASQUE -> R.string.masque_title
    BackupCategory.SINGBOX -> R.string.settings_singbox_title
    BackupCategory.URNETWORK -> R.string.backup_category_urnetwork
    BackupCategory.STRATEGY -> R.string.backup_category_strategy
    BackupCategory.SPLIT_TUNNEL -> R.string.backup_category_split_tunnel
}
