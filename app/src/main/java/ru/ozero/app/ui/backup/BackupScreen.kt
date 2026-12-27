package ru.ozero.app.ui.backup

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.corebackup.BackupCategory

@Composable
fun BackupScreen(
    onBack: () -> Unit,
    viewModel: BackupViewModel = hiltViewModel(),
    importOnly: Boolean = false,
    showTopBar: Boolean = true,
    showWarning: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val backup = rememberOnboardingBackupController(viewModel)
    var showExportDialog by rememberSaveable { mutableStateOf(false) }

    SharedBackupScreen(
        title = stringResource(R.string.backup_title),
        onBack = onBack,
        backDescription = stringResource(R.string.settings_back),
        showTopBar = showTopBar,
        modifier = modifier,
        snackbarHost = { SnackbarHost(backup.snackbar, modifier = Modifier.padding(bottom = 80.dp)) },
        warning = if (showWarning) stringResource(R.string.backup_warning) else null,
        exportLabel = stringResource(R.string.backup_export_button),
        importLabel = stringResource(R.string.backup_import_button),
        busy = backup.busy,
        enabled = backup.enabled,
        importOnly = importOnly,
        onExport = { showExportDialog = true },
        onImport = backup.onImport,
    )

    if (showExportDialog) {
        CategoryPickerDialog(
            title = stringResource(R.string.backup_select_export_title),
            available = BackupCategory.ALL,
            initiallySelected = BackupCategory.ALL,
            onConfirm = { selected ->
                showExportDialog = false
                backup.onExport(selected)
            },
            onDismiss = { showExportDialog = false },
        )
    }

    OnboardingBackupDialogs(backup)
}

internal class OnboardingBackupController(
    val busy: Boolean,
    val enabled: Boolean,
    val durableBlocked: Boolean,
    val snackbar: SnackbarHostState,
    val onImport: () -> Unit,
    val onExport: (Set<BackupCategory>) -> Unit,
    val preview: BackupPreview?,
    val viewModel: BackupViewModel,
)

@Composable
internal fun rememberOnboardingBackupController(
    viewModel: BackupViewModel = hiltViewModel(),
): OnboardingBackupController {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val preview by viewModel.preview.collectAsStateWithLifecycle()
    val receipt by viewModel.receipt.collectAsStateWithLifecycle()
    val durableBlocked by viewModel.durableBlocked.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val documents = rememberBackupDocumentActions(viewModel, stringResource(R.string.backup_filename))
    BackupResultEffects(
        receipt, snackbar, stringResource(R.string.backup_export_success),
        stringResource(R.string.backup_import_success), stringResource(R.string.backup_error, ""), viewModel,
    )
    return OnboardingBackupController(
        state == BackupUiState.InProgress,
        state == BackupUiState.Idle && !durableBlocked,
        durableBlocked, snackbar, documents.openImport, documents.openExport, preview, viewModel,
    )
}

@Composable
internal fun OnboardingBackupDialogs(controller: OnboardingBackupController) {
    controller.preview?.let { pending ->
        key(pending.id) {
            CategoryPickerDialog(
                title = stringResource(R.string.backup_select_import_title),
                available = pending.categories,
                initiallySelected = pending.categories,
                warnSingboxReplacement = true,
                onConfirm = { selected -> controller.viewModel.confirmPreview(pending.id, selected) },
                onDismiss = { controller.viewModel.cancelPreview(pending.id) },
                confirmEnabled = !controller.durableBlocked,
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

    BackupCategoryPicker(
        title = title,
        options = BackupCategory.ALL.map { category ->
            val enabled = category in available
            BackupCategoryOption(
                id = category.name,
                label = stringResource(category.labelRes()),
                checked = enabled && category in selected,
                enabled = enabled,
                checkboxTag = BackupTestTags.CATEGORY_CHECKBOX_PREFIX + category.name,
            )
        },
        confirmLabel = stringResource(R.string.backup_confirm),
        cancelLabel = stringResource(R.string.backup_cancel),
        confirmEnabled = confirmEnabled && selected.intersect(available).isNotEmpty(),
        confirmTag = BackupTestTags.CATEGORY_CONFIRM,
        cancelTag = BackupTestTags.CATEGORY_CANCEL,
        onToggle = { id, checked ->
            val category = BackupCategory.ALL.first { it.name == id }
            selected = if (checked) selected + category else selected - category
        },
        onConfirm = { onConfirm(selected.intersect(available)) },
        onDismiss = onDismiss,
        before = {
            val replacingSingbox = BackupCategory.SINGBOX in selected && BackupCategory.SINGBOX in available
            if (warnSingboxReplacement && replacingSingbox) {
                Text(
                    stringResource(R.string.backup_singbox_replace_warning),
                    style = MaterialTheme.typography.bodySmall,
                )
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
