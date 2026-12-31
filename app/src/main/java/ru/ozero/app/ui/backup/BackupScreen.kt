package ru.ozero.app.ui.backup

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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

    SharedBackupScreen(
        title = stringResource(R.string.backup_title),
        onBack = onBack,
        backDescription = stringResource(R.string.settings_back),
        showTopBar = showTopBar,
        modifier = modifier,
        snackbar = backup.snackbar,
        warning = if (showWarning) stringResource(R.string.backup_warning) else null,
        exportLabel = stringResource(R.string.backup_export_button),
        importLabel = stringResource(R.string.backup_import_button),
        busy = backup.busy,
        enabled = backup.enabled,
        importOnly = importOnly,
        exportPicker = BackupPicker(
            title = stringResource(R.string.backup_select_export_title),
            labels = BackupCategory.ALL.associateWith { stringResource(it.labelRes()) },
            available = BackupCategory.ALL,
            initiallySelected = BackupCategory.ALL,
            confirmLabel = stringResource(R.string.backup_confirm),
            cancelLabel = stringResource(R.string.backup_cancel),
            onConfirm = backup.onExport,
        ),
        onImport = backup.onImport,
    )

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
        stringResource(R.string.backup_import_success), stringResource(R.string.backup_error, ""),
        stringResource(R.string.error_generic), viewModel,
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
    val pickerError = stringResource(R.string.error_generic)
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
                    viewModel.onPickerLaunchFailure(id, failure, pickerError)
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
                        viewModel.onPickerLaunchFailure(id, failure, pickerError)
                    }
                }
            }
        },
    )
}

private fun BackupViewModel.onPickerLaunchFailure(id: Long, failure: Exception, message: String) {
    when (failure) {
        is ActivityNotFoundException, is SecurityException -> abandonDocumentRequest(id, message)
        else -> {
            abandonDocumentRequest(id)
            throw failure
        }
    }
}

@Composable
private fun BackupResultEffects(
    receipt: BackupReceipt?,
    snackbar: SnackbarHostState,
    exportSuccessMsg: String,
    importSuccessMsg: String,
    errorPrefix: String,
    genericError: String,
    viewModel: BackupViewModel,
) {
    LaunchedEffect(receipt?.id) {
        val result = receipt ?: return@LaunchedEffect
        val message = when (val state = result.state) {
            is BackupUiState.ExportSuccess -> exportSuccessMsg
            is BackupUiState.ImportSuccess -> importSuccessMsg
            is BackupUiState.Error ->
                if (state.message == genericError) genericError else "$errorPrefix${state.message}"
            else -> return@LaunchedEffect
        }
        snackbar.showSnackbar(message)
        viewModel.dismissReceipt(result.id)
    }
}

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
    BackupCategoryPicker(
        BackupPicker(
            title = title,
            labels = BackupCategory.ALL.associateWith { stringResource(it.labelRes()) },
            available = available,
            initiallySelected = initiallySelected,
            confirmLabel = stringResource(R.string.backup_confirm),
            cancelLabel = stringResource(R.string.backup_cancel),
            confirmEnabled = confirmEnabled,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
            replacementWarnings = if (warnSingboxReplacement) {
                mapOf(BackupCategory.SINGBOX to stringResource(R.string.backup_singbox_replace_warning))
            } else {
                emptyMap()
            },
        ),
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
