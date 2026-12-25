package ru.ozero.app.ui.settings.engines

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpEditDraft
import ru.ozero.enginewarp.WarpSettingsUiState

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
    var importOverlayVisible by remember { mutableStateOf(false) }
    LaunchedEffect(state.importSuccessCount) {
        if (state.importSuccessCount > 0) {
            importOverlayVisible = true
            kotlinx.coroutines.delay(IMPORT_OVERLAY_HOLD_MS)
            importOverlayVisible = false
        }
    }
    val overlayAlpha by animateFloatAsState(
        targetValue = if (importOverlayVisible) 1f else 0f,
        animationSpec = tween(durationMillis = IMPORT_OVERLAY_FADE_MS),
        label = "importOverlay",
    )
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        nameLookup?.cancel()
        nameLookup = pickerScope.launch {
            try {
                val resolver = context.contentResolver
                val displayName = runInterruptible(Dispatchers.IO) {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                } ?: "import"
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
    Scaffold(
        modifier = Modifier.testTag("warp_settings"),
        topBar = {
            WarpHeader(
                title = stringResource(R.string.warp_settings_title),
                backLabel = stringResource(R.string.settings_back),
                infoLabel = stringResource(R.string.warp_info_button),
                onBack = onBack,
                onInfo = { infoDialogVisible = true },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            contentHeader()
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                WarpScreenContent(
                    state = state,
                    cooldownRemainingMs = cooldownRemainingMs,
                    modifier = Modifier.fillMaxSize(),
                    onGenerate = viewModel::onGenerate,
                    onCancelGenerate = viewModel::onCancelGenerate,
                    onImportFile = { filePickerLauncher.launch("*/*") },
                    onSetActive = viewModel::onSetActive,
                    onStartEdit = viewModel::onStartEdit,
                    onDeleteSlot = viewModel::onDeleteSlot,
                )
                if (overlayAlpha > 0f) {
                    ImportSuccessOverlay(
                        modifier = Modifier.align(Alignment.Center).alpha(overlayAlpha),
                    )
                }
                if (state.isProvingEndpoints) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(16.dp))
                            Text(state.provingProgress, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
    if (infoDialogVisible) {
        WarpInfoDialog(
            onDismiss = { infoDialogVisible = false },
            onLinkClick = { url ->
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(intent) }
            },
        )
    }
}

@Composable
private fun WarpInfoDialog(onDismiss: () -> Unit, onLinkClick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.warp_info_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.warp_info_intro),
                    style = MaterialTheme.typography.bodySmall,
                )
                WARP_INFO_LINKS.forEach { url ->
                    TextButton(
                        onClick = { onLinkClick(url) },
                        modifier = Modifier.fillMaxWidth().testTag("warp_info_link_$url"),
                    ) {
                        Text(
                            text = url,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.warp_info_close))
            }
        },
    )
}

private val WARP_INFO_LINKS = listOf(
    "https://ptechgithub.github.io/wg/",
    "https://warp-mirrors.vercel.app/",
)

@Composable
private fun ImportSuccessOverlay(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.size(IMPORT_OVERLAY_SIZE_DP.dp),
        shape = RectangleShape,
        color = Color.Transparent,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(IMPORT_OVERLAY_ICON_DP.dp),
            )
        }
    }
}

private const val IMPORT_OVERLAY_HOLD_MS = 900L
private const val IMPORT_OVERLAY_FADE_MS = 600
private const val IMPORT_OVERLAY_SIZE_DP = 120
private const val IMPORT_OVERLAY_ICON_DP = 96

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WarpEditScreen(
    draft: WarpEditDraft,
    errorMessage: String?,
    onDraftChange: (WarpEditDraft) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.warp_edit_title)) },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    TextButton(onClick = onSave) {
                        Text(stringResource(R.string.warp_edit_save))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (errorMessage != null) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            WarpEditorFields(draft, androidWarpEditorPresentation(), onDraftChange)
            WarpDoHSection(
                selected = draft.doHProvider,
                onSelect = { onDraftChange(draft.copy(doHProvider = it)) },
            )
        }
    }
}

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

@Composable
private fun WarpDoHSection(
    selected: ru.ozero.enginewarp.DoHProvider,
    onSelect: (ru.ozero.enginewarp.DoHProvider) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag("warp_doh_section"),
        colors = CardDefaults.cardColors(
            containerColor = OzeroPalette.Bg1,
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.warp_doh_section_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            ru.ozero.enginewarp.DoHProvider.entries.forEach { provider ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = selected == provider,
                            onClick = { onSelect(provider) },
                        )
                        .testTag("warp_doh_${provider.name.lowercase()}"),
                ) {
                    RadioButton(
                        selected = selected == provider,
                        onClick = { onSelect(provider) },
                    )
                    Text(
                        text = provider.displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun WarpScreenContent(
    state: WarpSettingsUiState,
    cooldownRemainingMs: Long,
    modifier: Modifier = Modifier,
    onGenerate: () -> Unit,
    onCancelGenerate: () -> Unit,
    onImportFile: () -> Unit,
    onSetActive: (String) -> Unit,
    onStartEdit: (String) -> Unit,
    onDeleteSlot: (String) -> Unit,
) {
    Box(modifier = modifier.fillMaxSize()) {
        val resolvedError = state.errorMessageRes?.let { stringResource(it) } ?: state.errorMessage
        if (state.slots.isEmpty()) {
            val progressLabel = state.progressMirror?.let {
                stringResource(R.string.warp_progress_mirror_fmt, it)
            }
            EmptyConfigCard(
                isRegistering = state.isRegistering,
                progressText = progressLabel,
                progressCurrent = state.progressCurrent,
                progressTotal = state.progressTotal,
                errorMessage = resolvedError,
                cooldownRemainingMs = cooldownRemainingMs,
                onGenerate = onGenerate,
                onCancelGenerate = onCancelGenerate,
                onImportFile = onImportFile,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            SlotListContent(
                state = state,
                errorMessage = resolvedError,
                onSetActive = onSetActive,
                onStartEdit = onStartEdit,
                onDeleteSlot = onDeleteSlot,
            )
            if (state.isRegistering) {
                val mirrorText = state.progressMirror?.let {
                    stringResource(R.string.warp_progress_mirror_fmt, it)
                }
                WarpProgressCard(
                    progressText = mirrorText ?: stringResource(R.string.warp_registering),
                    progressCurrent = state.progressCurrent,
                    progressTotal = state.progressTotal,
                    onCancel = onCancelGenerate,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                )
            } else {
                WarpActionRow(
                    isRegistering = false,
                    cooldownRemainingMs = cooldownRemainingMs,
                    onGenerate = onGenerate,
                    onCancelGenerate = onCancelGenerate,
                    onImportFile = onImportFile,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }
}

@Composable
private fun WarpProgressCard(
    progressText: String,
    progressCurrent: Int,
    progressTotal: Int,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(progressText, style = MaterialTheme.typography.bodyMedium)
            if (progressTotal > 0) {
                LinearProgressIndicator(
                    progress = { progressCurrent.toFloat() / progressTotal },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth().testTag("warp_cancel_button"),
            ) {
                Text(stringResource(R.string.warp_cancel_generation))
            }
        }
    }
}

@Composable
private fun SlotListContent(
    state: WarpSettingsUiState,
    errorMessage: String?,
    onSetActive: (String) -> Unit,
    onStartEdit: (String) -> Unit,
    onDeleteSlot: (String) -> Unit,
) {
    val resolvedError = state.errorMessageRes?.let { stringResource(it) } ?: state.errorMessage
    LazyColumn(
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 16.dp, end = 16.dp, top = 8.dp, bottom = 80.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (resolvedError != null) {
            item {
                Text(
                    text = resolvedError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
        items(state.slots, key = { it.id }) { slot ->
            WarpConfigSlotCard(
                slot = slot,
                onSetActive = { onSetActive(slot.id) },
                onStartEdit = { onStartEdit(slot.id) },
                onDelete = { onDeleteSlot(slot.id) },
            )
        }
    }
}

@Composable
private fun WarpGenerateButton(
    isRegistering: Boolean,
    onGenerate: () -> Unit,
    onCancelGenerate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = if (isRegistering) onCancelGenerate else onGenerate,
        modifier = modifier.testTag("warp_generate_button"),
    ) {
        if (isRegistering) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp).padding(end = 8.dp),
                    strokeWidth = 2.dp,
                )
                Text(stringResource(R.string.warp_cancel_generation))
            }
        } else {
            Text(stringResource(R.string.warp_generate))
        }
    }
}

@Composable
private fun WarpActionRow(
    isRegistering: Boolean,
    cooldownRemainingMs: Long = 0L,
    onGenerate: () -> Unit,
    onCancelGenerate: () -> Unit,
    onImportFile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (cooldownRemainingMs > 0) {
            Text(
                text = stringResource(R.string.warp_next_generation_in_fmt, formatCooldown(cooldownRemainingMs)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WarpGenerateButton(
                isRegistering = isRegistering,
                onGenerate = onGenerate,
                onCancelGenerate = onCancelGenerate,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = onImportFile,
                enabled = !isRegistering,
                modifier = Modifier.weight(1f).testTag("warp_import_button"),
            ) {
                Text(stringResource(R.string.warp_import_file))
            }
        }
    }
}

@Composable
private fun EmptyConfigCard(
    isRegistering: Boolean,
    progressText: String?,
    progressCurrent: Int,
    progressTotal: Int,
    errorMessage: String?,
    cooldownRemainingMs: Long = 0L,
    onGenerate: () -> Unit,
    onCancelGenerate: () -> Unit,
    onImportFile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    WarpEmptyCard(stringResource(R.string.warp_no_config), errorMessage, modifier) {
        if (cooldownRemainingMs > 0) {
            Text(
                text = stringResource(R.string.warp_next_generation_in_fmt, formatCooldown(cooldownRemainingMs)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (isRegistering) {
            WarpProgressCard(
                progressText = progressText ?: stringResource(R.string.warp_registering),
                progressCurrent = progressCurrent,
                progressTotal = progressTotal,
                onCancel = onCancelGenerate,
            )
        } else {
            WarpEmptyActions(
                generate = stringResource(R.string.warp_generate),
                importFile = stringResource(R.string.warp_import_file),
                onGenerate = onGenerate,
                onImport = onImportFile,
            )
        }
    }
}

private fun formatCooldown(ms: Long): String {
    val s = ms / 1000
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

@Composable
private fun WarpConfigSlotCard(
    slot: WarpConfigSlot,
    onSetActive: () -> Unit,
    onStartEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    WarpProfileCard(
        name = slot.name,
        endpoint = slot.config.peerEndpoint,
        selected = slot.isActive,
        onSelect = onSetActive,
        detail = {
            if (slot.endpointList.size > 1) {
                Text(
                    text = stringResource(R.string.warp_endpoint_count, slot.endpointList.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        },
    ) {
        IconButton(onClick = onStartEdit) {
            Icon(Icons.Filled.Edit, contentDescription = null)
        }
        IconButton(onClick = onDelete) {
            Icon(Icons.Filled.Delete, contentDescription = null)
        }
    }
}
