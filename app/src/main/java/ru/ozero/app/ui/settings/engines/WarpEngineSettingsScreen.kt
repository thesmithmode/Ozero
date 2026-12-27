package ru.ozero.app.ui.settings.engines

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroPalette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WarpEngineSettingsScreen(
    onBack: () -> Unit,
    viewModel: WarpEngineSettingsViewModel = hiltViewModel(),
    contentHeader: @Composable () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val cooldownRemainingMs by viewModel.cooldownRemainingMs.collectAsStateWithLifecycle()

    if (state.editDraft != null) {
        BackHandler { viewModel.onEditCancel() }
        val resolvedError = state.errorMessageRes?.let { stringResource(it) } ?: state.errorMessage
        WarpEditScreen(
            title = stringResource(R.string.warp_edit_title),
            saveLabel = stringResource(R.string.warp_edit_save),
            doHLabel = stringResource(R.string.warp_doh_section_label),
            presentation = androidWarpEditorPresentation(),
            draft = state.editDraft!!,
            errorMessage = resolvedError,
            onDraftChange = viewModel::onEditDraftChange,
            onSave = viewModel::onSaveEdit,
            onCancel = viewModel::onEditCancel,
        )
        return
    }

    val context = LocalContext.current
    val pickerScope = rememberCoroutineScope()
    var nameLookup by remember { mutableStateOf<Job?>(null) }
    var infoDialogVisible by remember { mutableStateOf(false) }
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        nameLookup?.cancel()
        nameLookup = pickerScope.launch {
            try {
                val resolver = context.contentResolver
                val displayName = warpImportDisplayName(resolver, uri)
                val suffix = displayName.substringAfterLast('.', "").lowercase()
                if (suffix == "yaml" || suffix == "yml") {
                    viewModel.onClashYamlRejected()
                } else {
                    viewModel.onImportFile({ resolver.openInputStream(uri) }, displayName)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                viewModel.onImportOpenFailed(failure)
            }
        }
    }
    WarpProfileScreen(
        labels = WarpProfileScreenLabels(
            title = stringResource(R.string.warp_settings_title),
            back = stringResource(R.string.settings_back),
            info = stringResource(R.string.warp_info_button),
            empty = stringResource(R.string.warp_no_config),
            generate = stringResource(R.string.warp_generate),
            importFile = stringResource(R.string.warp_import_file),
            registering = stringResource(R.string.warp_registering),
            cancel = stringResource(R.string.warp_cancel_generation),
            cooldown = if (cooldownRemainingMs > 0) {
                stringResource(R.string.warp_next_generation_in_fmt, formatCooldown(cooldownRemainingMs))
            } else {
                null
            },
        ),
        profiles = state.slots.map { slot ->
            WarpProfilePresentation(
                id = slot.id, name = slot.name, endpoint = slot.config.peerEndpoint,
                selected = slot.isActive,
                detail = if (slot.endpointList.size > 1) {
                    stringResource(R.string.warp_endpoint_count, slot.endpointList.size)
                } else {
                    null
                },
            )
        },
        callbacks = WarpProfileCallbacks(viewModel::onSetActive, viewModel::onStartEdit, viewModel::onDeleteSlot),
        error = state.errorMessageRes?.let { stringResource(it) } ?: state.errorMessage,
        registering = state.isRegistering,
        progressText = state.progressMirror?.let { stringResource(R.string.warp_progress_mirror_fmt, it) },
        progressCurrent = state.progressCurrent,
        progressTotal = state.progressTotal,
        onBack = onBack,
        onInfo = { infoDialogVisible = true },
        onGenerate = viewModel::onGenerate,
        onCancelGenerate = viewModel::onCancelGenerate,
        onImport = { filePickerLauncher.launch("*/*") },
        contentHeader = contentHeader,
        importSuccessCount = state.importSuccessCount,
        provingProgress = state.provingProgress.takeIf { state.isProvingEndpoints },
    )
    if (infoDialogVisible) {
        WarpInfoDialogWithLinks(onDismiss = { infoDialogVisible = false })
    }
}

@Composable
private fun WarpInfoDialogWithLinks(onDismiss: () -> Unit) {
    val context = LocalContext.current
    WarpInfoDialog(
        labels = WarpInfoLabels(
            title = stringResource(R.string.warp_info_title),
            intro = stringResource(R.string.warp_info_intro),
            close = stringResource(R.string.warp_info_close),
        ),
        onDismiss = onDismiss,
        onLinkClick = { url ->
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        },
    )
}

private suspend fun warpImportDisplayName(resolver: ContentResolver, uri: Uri): String =
    runInterruptible(Dispatchers.IO) {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } ?: "import"

@Composable
private fun androidWarpEditorPresentation() = WarpEditorPresentation(
    labels = WarpEditorLabels(
        name = stringResource(R.string.warp_field_name),
        sectionInterface = stringResource(R.string.warp_section_interface),
        fieldPrivateKey = stringResource(R.string.warp_field_private_key),
        fieldPublicKey = stringResource(R.string.warp_field_public_key),
        fieldAddressV4 = stringResource(R.string.warp_field_address_v4),
        fieldAddressV6 = stringResource(R.string.warp_field_address_v6),
        fieldMtu = stringResource(R.string.warp_field_mtu),
        fieldDns = stringResource(R.string.warp_field_dns),
        tweaksEndpointSection = stringResource(R.string.warp_tweaks_endpoint_section),
        sectionPeer = stringResource(R.string.warp_section_peer),
        fieldEndpoint = stringResource(R.string.warp_field_endpoint),
        fieldPeerPublicKey = stringResource(R.string.warp_field_peer_public_key),
        fieldKeepalive = stringResource(R.string.warp_field_keepalive),
        tweaksAwgSection = stringResource(R.string.warp_tweaks_awg_section),
        sectionAwg = stringResource(R.string.warp_section_awg),
    ),
    color = OzeroPalette.Bg1,
)

private fun formatCooldown(ms: Long): String {
    val s = ms / 1000
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}
