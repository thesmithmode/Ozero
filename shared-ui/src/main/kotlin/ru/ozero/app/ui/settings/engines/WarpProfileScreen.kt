package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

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
)

@Composable
internal fun WarpProfileScreen(
    labels: WarpProfileScreenLabels,
    profiles: List<WarpProfilePresentation>,
    callbacks: WarpProfileCallbacks,
    error: String?,
    registering: Boolean,
    progressText: String?,
    progressCurrent: Int,
    progressTotal: Int,
    onBack: () -> Unit,
    onInfo: () -> Unit,
    onGenerate: () -> Unit,
    onCancelGenerate: () -> Unit,
    onImport: () -> Unit,
    modifier: Modifier = Modifier,
    canManage: Boolean = true,
    canGenerate: Boolean = true,
    contentHeader: @Composable () -> Unit = {},
    emptyScrollState: ScrollState = rememberScrollState(),
    scrollModifier: Modifier = Modifier,
    listBottomPadding: Dp = 80.dp,
    actionNotice: @Composable () -> Unit = {},
    extraContent: (@Composable () -> Unit)? = null,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    Scaffold(
        modifier = modifier.testTag("warp_settings"),
        topBar = { WarpHeader(labels.title, labels.back, labels.info, onBack, onInfo) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            contentHeader()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                WarpScreenContent(
                    hasProfiles = profiles.isNotEmpty(),
                    modifier = Modifier.fillMaxSize(),
                    empty = {
                        Column(
                            scrollModifier.verticalScroll(emptyScrollState).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            WarpEmptyCard(labels.empty, error) {
                                actionNotice()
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
                                        labels.generate, labels.importFile, onGenerate, onImport, canGenerate, canManage,
                                    )
                                }
                            }
                            extraContent?.invoke()
                        }
                    },
                    profiles = {
                        WarpProfileListContent(
                            profiles = profiles,
                            callbacks = callbacks,
                            enabled = canManage,
                            error = error,
                            lazy = true,
                            footer = extraContent,
                            modifier = scrollModifier,
                            bottomPadding = listBottomPadding,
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
                                actionNotice()
                                WarpActionRow(
                                    labels.generate, labels.importFile, labels.cooldown, onGenerate, onImport,
                                    canGenerate = canGenerate,
                                    canImport = canManage,
                                )
                            }
                        }
                    },
                )
                overlay()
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
