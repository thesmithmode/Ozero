package ru.ozero.app.ui.settings.engines

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import ru.ozero.enginewarp.WarpEditDraft

internal data class WarpProfileScreenLabels(
    val title: String,
    val back: String,
    val info: String,
    val empty: String,
    val generate: String,
    val importFile: String,
    val registering: String,
    val cancel: String,
    val cooldown: String?,
    val editLabel: String,
)

internal data class WarpEditorState(
    val title: String,
    val saveLabel: String,
    val doHLabel: String?,
    val presentation: WarpEditorPresentation,
    val saveEnabled: Boolean = true,
    val draft: WarpEditDraft,
    val errorMessage: String?,
    val onDraftChange: (WarpEditDraft) -> Unit,
    val onSave: () -> Unit,
    val onCancel: () -> Unit,
)

internal data class WarpProfileState(
    val labels: WarpProfileScreenLabels,
    val profiles: List<WarpProfilePresentation>,
    val callbacks: WarpProfileCallbacks,
    val error: String?,
    val registering: Boolean,
    val progressText: String?,
    val progressCurrent: Int,
    val progressTotal: Int,
    val onBack: () -> Unit,
    val info: WarpInfoLabels,
    val onLinkClick: (String) -> Unit,
    val editor: WarpEditorState? = null,
    val onGenerate: () -> Unit,
    val onCancelGenerate: () -> Unit,
    val onImport: () -> Unit,
    val modifier: Modifier = Modifier,
    val canManage: Boolean = true,
    val canGenerate: Boolean = true,
    val emptyScrollState: ScrollState? = null,
    val scrollModifier: Modifier = Modifier,
    val importSuccessCount: Int = 0,
    val provingProgress: String? = null,
)

@Composable
internal fun WarpProfileScreen(state: WarpProfileState, header: WarpTransportState? = null) {
    state.editor?.let { edit ->
        WarpEditScreen(
            title = edit.title,
            saveLabel = edit.saveLabel,
            doHLabel = edit.doHLabel,
            presentation = edit.presentation,
            saveEnabled = edit.saveEnabled,
            draft = edit.draft,
            errorMessage = edit.errorMessage,
            onDraftChange = edit.onDraftChange,
            onSave = edit.onSave,
            onCancel = edit.onCancel,
        )
        return
    }
    var infoDialogVisible by remember { mutableStateOf(false) }
    if (infoDialogVisible) {
        WarpInfoDialog(state.info, { infoDialogVisible = false }, state.onLinkClick)
    }
    with(state) {
        var importOverlayVisible by remember { mutableStateOf(false) }
        LaunchedEffect(importSuccessCount) {
            if (importSuccessCount > 0) {
                importOverlayVisible = true
                delay(900L)
                importOverlayVisible = false
            }
        }
        val importSuccessAlpha by animateFloatAsState(
            targetValue = if (importOverlayVisible) 1f else 0f,
            animationSpec = tween(durationMillis = 600),
            label = "importOverlay",
        )
        Scaffold(
            modifier = modifier.testTag("warp_settings"),
            topBar = { WarpHeader(labels.title, labels.back, labels.info, onBack) { infoDialogVisible = true } },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                WarpTransportHeader(header)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    WarpScreenContent(
                        hasProfiles = profiles.isNotEmpty(),
                        modifier = Modifier.fillMaxSize(),
                        empty = {
                            Column(
                                scrollModifier.verticalScroll(emptyScrollState ?: rememberScrollState()).padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                WarpEmptyCard(labels.empty, error) {
                                    labels.cooldown?.let {
                                        Text(
                                            it, style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (registering) {
                                        WarpScreenProgress(
                                            labels, progressText, progressCurrent, progressTotal, onCancelGenerate,
                                        )
                                    } else {
                                        WarpEmptyActions(
                                            labels.generate, labels.importFile, onGenerate, onImport,
                                            canGenerate, canManage,
                                        )
                                    }
                                }
                            }
                        },
                        profiles = {
                            WarpProfileListContent(
                                profiles = profiles,
                                callbacks = callbacks,
                                enabled = canManage,
                                editLabel = labels.editLabel,
                                error = error,
                                lazy = true,
                                modifier = scrollModifier,
                            )
                        },
                        profileActions = {
                            if (registering) {
                                WarpScreenProgress(
                                    labels, progressText, progressCurrent, progressTotal, onCancelGenerate,
                                    Modifier.align(Alignment.BottomCenter).padding(16.dp),
                                )
                            } else {
                                Column(Modifier.align(Alignment.BottomCenter)) {
                                    WarpActionRow(
                                        labels.generate, labels.importFile, labels.cooldown, onGenerate, onImport,
                                        canGenerate = canGenerate,
                                        canImport = canManage,
                                    )
                                }
                            }
                        },
                    )
                    if (importSuccessAlpha > 0f) {
                        Surface(
                            modifier = Modifier.align(Alignment.Center).alpha(importSuccessAlpha).size(120.dp)
                                .testTag("warp_import_success"),
                            shape = RectangleShape,
                            color = Color.Transparent,
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Filled.Check, null, Modifier.size(96.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                    provingProgress?.let { progress ->
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator()
                                Spacer(Modifier.height(16.dp))
                                Text(progress, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WarpScreenProgress(
    labels: WarpProfileScreenLabels,
    progressText: String?,
    current: Int,
    total: Int,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(progressText ?: labels.registering, style = MaterialTheme.typography.bodyMedium)
            if (total > 0) {
                LinearProgressIndicator(progress = { current.toFloat() / total }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().testTag("warp_cancel_button")) {
                Text(labels.cancel)
            }
        }
    }
}
