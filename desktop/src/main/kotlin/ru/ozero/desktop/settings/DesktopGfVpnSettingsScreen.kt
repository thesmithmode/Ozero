package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.util.Locale
import ru.ozero.app.ui.settings.SettingsOptionCard
import ru.ozero.app.ui.settings.SettingsToggle
import ru.ozero.app.ui.settings.engines.GfVpnAdvancedButton
import ru.ozero.app.ui.settings.engines.GfVpnCountrySelectionActions
import ru.ozero.app.ui.settings.engines.GfVpnCountrySelectionState
import ru.ozero.app.ui.settings.engines.GfVpnMainActions
import ru.ozero.app.ui.settings.engines.GfVpnMainState
import ru.ozero.app.ui.settings.engines.GfVpnOverviewLabels
import ru.ozero.app.ui.settings.engines.GfVpnSettingsContent
import ru.ozero.app.ui.settings.engines.GfVpnSectionTitle
import ru.ozero.app.ui.settings.engines.gfVpnCountryItems
import ru.ozero.app.ui.settings.engines.gfVpnCountrySelectionItems
import ru.ozero.app.ui.settings.engines.gfVpnMainScreen
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
import ru.ozero.desktop.engines.gfvpn.GfVpnCountries
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.gfvpn.GfVpnNode
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnProtocol
import ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource
import ru.ozero.desktop.engines.gfvpn.GfVpnRuntimeKind
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal const val DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG = "desktop-gfvpn-settings-scroll"
internal const val DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX = "desktop-gfvpn-node-"
internal const val DESKTOP_GFVPN_CYBERPORTAL_PACK_TEST_TAG_PREFIX = "gfvpn-cyberportal-pack-"

/** Connection status, action and label for gfVPN v2. */
internal data class DesktopGfVpnPresentation(val status: String, val connectAction: Boolean?, val label: String)

internal fun desktopGfVpnPresentation(
    state: DesktopVpnController.State,
    languageTag: String = "ru",
    canCancelStart: Boolean = false,
): DesktopGfVpnPresentation {
    fun label(key: String): String = DesktopStrings.get(key, languageTag)
    fun presentation(status: String, action: Boolean?, button: String) =
        DesktopGfVpnPresentation(label(status), action, label(button))

    return when (state) {
        DesktopVpnController.State.STOPPED ->
            presentation("main_status_disconnected", true, "desktop_gfvpn_connect")
        DesktopVpnController.State.STARTING ->
            if (canCancelStart) {
                DesktopGfVpnPresentation(
                    label("main_status_connecting"),
                    false,
                    if (languageTag.startsWith("ru")) "Отмена" else "Cancel",
                )
            } else {
                presentation("main_status_connecting", null, "main_status_connecting")
            }
        DesktopVpnController.State.ACTIVE_UNVERIFIED ->
            presentation("desktop_status_checking", false, "desktop_gfvpn_disconnect")
        DesktopVpnController.State.VERIFIED ->
            presentation("desktop_gfvpn_verified", false, "desktop_gfvpn_disconnect")
        DesktopVpnController.State.STOPPING ->
            presentation("main_status_disconnecting", null, "main_status_disconnecting")
        // FAILED may still own a runner that needs cleanup before starting another connection.
        DesktopVpnController.State.FAILED ->
            presentation("desktop_gfvpn_failed", false, "desktop_gfvpn_finish_stop")
    }
}

/** Latency label: measured milliseconds, UDP nodes that a TCP handshake cannot measure, or unreachable. */
internal fun desktopGfVpnLatencyLabel(
    node: GfVpnNode,
    latencies: Map<String, Long?>,
    languageTag: String = "ru",
): String? {
    if (node.key !in latencies) return null
    val latency = latencies[node.key]
    return when {
        latency == null -> DesktopStrings.get("desktop_gfvpn_unreachable", languageTag)
        node.protocol.runtime != GfVpnRuntimeKind.XRAY && latency == GfVpnTcpLatencyProbe.UDP_UNMEASURED -> "UDP"
        else -> DesktopStrings.get("desktop_gfvpn_latency_ms", languageTag, latency)
    }
}

/** User actions of the gfVPN settings screen. */
class DesktopGfVpnActions(
    val onSave: (GfVpnV2Settings) -> Unit = {},
    val onRefresh: (() -> Unit)? = {},
    val onMeasure: () -> Unit = {},
    val onSelect: (String) -> Unit = {},
    val onAutoEnabled: (Boolean) -> Unit = {},
    val onConnect: () -> Unit = {},
    val onDisconnect: () -> Unit = {},
    val onOpenSplitTunnel: () -> Unit = {},
    val onLoadCyberportalPacks: (() -> Unit)? = null,
    val onQuickStart: ((List<GfVpnCyberportalPack>) -> Unit)? = null,
)

private fun lines(text: String): List<String> = text.split('\n').map(String::trim).filter(String::isNotEmpty)

private fun GfVpnV2Settings.hasSourceEdits(
    manual: String,
    subscriptions: String,
    backend: String,
    apiKey: String,
): Boolean = manual != manualLinks ||
    lines(subscriptions) != subscriptionUrls ||
    backend != backendSpec ||
    apiKey != backendApiKey

private data class GfVpnSourceEditorState(
    val settings: GfVpnV2Settings,
    val manual: String,
    val subscriptions: String,
    val backend: String,
    val apiKey: String,
    val editingEnabled: Boolean,
    val unsaved: Boolean,
    val message: String?,
    val error: String?,
    val feedbackNearSources: Boolean,
)

private data class GfVpnSourceDraftCallbacks(
    val onManual: (String) -> Unit,
    val onSubscriptions: (String) -> Unit,
    val onBackend: (String) -> Unit,
    val onApiKey: (String) -> Unit,
)

data class DesktopGfVpnCatalogState(
    val packs: List<GfVpnCyberportalPack> = emptyList(),
    val loading: Boolean = false,
)

data class DesktopGfVpnScreenFeedback(
    val message: String? = null,
    val error: String? = null,
    val busy: Boolean = false,
    val operationPending: Boolean = false,
    val canCancelStart: Boolean = false,
)

@Composable
fun DesktopGfVpnSettingsScreen(
    settings: GfVpnV2Settings,
    nodes: List<GfVpnNode>,
    latencies: Map<String, Long?>,
    autoEnabled: Boolean,
    feedback: DesktopGfVpnScreenFeedback = DesktopGfVpnScreenFeedback(),
    state: DesktopVpnController.State,
    actions: DesktopGfVpnActions,
    modifier: Modifier = Modifier,
    scrollState: LazyListState = rememberLazyListState(),
    showTitle: Boolean = true,
    advanced: Boolean? = null,
    onAdvancedChanged: (Boolean) -> Unit = {},
    runtimeSupported: Boolean = true,
    cyberportalCatalog: DesktopGfVpnCatalogState = DesktopGfVpnCatalogState(),
) {
    var manual by remember(settings.manualLinks) { mutableStateOf(settings.manualLinks) }
    var subscriptions by remember(settings.subscriptionUrls) {
        mutableStateOf(settings.subscriptionUrls.joinToString("\n"))
    }
    var backend by remember(settings.backendSpec) { mutableStateOf(settings.backendSpec) }
    var apiKey by remember(settings.backendApiKey) { mutableStateOf(settings.backendApiKey) }
    var localAdvanced by remember { mutableStateOf(false) }
    val showAdvanced = advanced ?: localAdvanced
    fun setAdvanced(value: Boolean) {
        if (advanced == null) localAdvanced = value else onAdvancedChanged(value)
        scrollState.requestScrollToItem(0)
    }
    var sourceFeedback by remember { mutableStateOf(false) }
    var pendingPublicSource by remember { mutableStateOf<GfVpnV2Settings?>(null) }
    var consentCyberportalVisible by remember { mutableStateOf(false) }
    val feedbackNearSources = sourceFeedback && state == DesktopVpnController.State.STOPPED
    val callbacks = actions.withSourceFeedback { sourceFeedback = it }
    val unsaved = settings.hasSourceEdits(manual, subscriptions, backend, apiKey)
    val editingEnabled = state == DesktopVpnController.State.STOPPED &&
        !feedback.operationPending &&
        !feedback.busy
    val languageTag = LocalDesktopLanguageTag.current
    val presentation = desktopGfVpnPresentation(state, languageTag, feedback.canCancelStart)
    val configured = hasGfVpnStartInput(settings, nodes)
    val russian = languageTag.startsWith("ru", ignoreCase = true)
    val enabled = editingEnabled && !unsaved && pendingPublicSource == null && callbacks.onRefresh != null
    val openCyberportal = rememberGfVpnBrowser(
        cyberportalCatalog, settings, enabled && !cyberportalCatalog.loading, russian, actions, runtimeSupported,
        requestConsent = { consentCyberportalVisible = true },
        onAdd = {
            sourceFeedback = false
            pendingPublicSource = it
            actions.onSave(it)
        },
    )
    ObservePendingGfVpnSource(settings, pendingPublicSource, feedback.error, actions.onRefresh) {
        pendingPublicSource = it
    }
    val mainState = rememberGfVpnMainState(state, feedback, editingEnabled, runtimeSupported)
    val mainActions = GfVpnMainActions(callbacks.onOpenSplitTunnel) {
        setAdvanced(true)
    }
    GfVpnSettingsContent(
        advanced = showAdvanced,
        modifier = modifier.fillMaxWidth().testTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG),
        listState = scrollState,
        header = {
            gfVpnTitleItem(showTitle, showAdvanced, mainState.advancedTitle, mainActions.onOpenAdvanced) {
                setAdvanced(false)
            }
        },
        main = {
            gfVpnMainScreen(
                state = mainState,
                actions = mainActions,
                modes = {
                    DesktopGfVpnServerModes(
                        GfVpnNodeSelector.canonicalSelection(nodes, settings.selection),
                        editingEnabled,
                        callbacks.onSelect,
                    )
                },
            ) {
                gfVpnServerItems(
                    selection = GfVpnNodeSelector.canonicalSelection(nodes, settings.selection),
                    nodes = nodes,
                    emptyTextKey = if (configured) "desktop_gfvpn_load_source" else "desktop_gfvpn_add_source",
                    latencies = latencies,
                    languageTag = languageTag,
                    enabled = editingEnabled,
                    onSelect = callbacks.onSelect,
                    onMeasure = callbacks.onMeasure,
                    onOpenSources = mainActions.onOpenAdvanced,
                )
            }
        },
        advancedContent = {
            gfVpnAdvancedItems(
                GfVpnAdvancedContent(
                    callbacks = callbacks, presentation = presentation, state = state, feedback = feedback,
                    autoEnabled = autoEnabled, runtimeSupported = runtimeSupported,
                    feedbackNearSources = feedbackNearSources, russian = russian, enabled = enabled,
                    cyberportalCatalog = cyberportalCatalog, openCyberportal = openCyberportal,
                    editor = GfVpnSourceEditorState(
                        settings = settings, manual = manual, subscriptions = subscriptions,
                        backend = backend, apiKey = apiKey, editingEnabled = editingEnabled, unsaved = unsaved,
                        message = feedback.message, error = feedback.error, feedbackNearSources = feedbackNearSources,
                    ),
                    drafts = GfVpnSourceDraftCallbacks(
                        onManual = { manual = it },
                        onSubscriptions = { subscriptions = it },
                        onBackend = { backend = it },
                        onApiKey = { apiKey = it },
                    ),
                    onPending = { pendingPublicSource = it },
                    onBack = { setAdvanced(false) },
                ),
            )
        },
    )
    GfVpnCyberportalConsentOverlay(
        visible = consentCyberportalVisible,
        russian = russian,
        loading = cyberportalCatalog.loading,
        onDismiss = { consentCyberportalVisible = false },
        onConfirm = {
            consentCyberportalVisible = false
            actions.onLoadCyberportalPacks?.invoke()
        },
    )
}

@Composable
private fun rememberGfVpnMainState(
    state: DesktopVpnController.State,
    feedback: DesktopGfVpnScreenFeedback,
    editingEnabled: Boolean,
    runtimeSupported: Boolean,
): GfVpnMainState {
    return GfVpnMainState(
        labels = GfVpnOverviewLabels(
            summary = desktopString("gfvpn_summary"),
            availability = desktopString(if (runtimeSupported) "gfvpn_installed" else "gfvpn_missing"),
            editingWarning = desktopString("gfvpn_disconnect_to_edit")
                .takeIf { state != DesktopVpnController.State.STOPPED || feedback.operationPending },
            splitTunnel = desktopString("settings_split_tunnel_title"),
        ),
        editable = editingEnabled,
        countryTitle = desktopString("gfvpn_country"),
        advancedTitle = desktopString("gfvpn_advanced_title"),
    )
}

private fun LazyListScope.gfVpnTitleItem(
    showTitle: Boolean,
    showAdvanced: Boolean,
    advancedTitle: String,
    onOpenAdvanced: () -> Unit,
    onBack: () -> Unit,
) {
    if (showTitle) {
        item("title") {
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                if (showAdvanced) {
                    TextButton(onClick = onBack) { Text(desktopString("settings_back")) }
                    Text(advancedTitle, style = MaterialTheme.typography.titleLarge)
                } else {
                    Text("gfVPN", style = MaterialTheme.typography.titleLarge)
                    GfVpnAdvancedButton(advancedTitle, onOpenAdvanced)
                }
            }
        }
    }
}

private data class GfVpnAdvancedContent(
    val callbacks: DesktopGfVpnActions,
    val presentation: DesktopGfVpnPresentation,
    val state: DesktopVpnController.State,
    val feedback: DesktopGfVpnScreenFeedback,
    val autoEnabled: Boolean,
    val runtimeSupported: Boolean,
    val feedbackNearSources: Boolean,
    val russian: Boolean,
    val enabled: Boolean,
    val cyberportalCatalog: DesktopGfVpnCatalogState,
    val openCyberportal: (() -> Unit)?,
    val editor: GfVpnSourceEditorState,
    val drafts: GfVpnSourceDraftCallbacks,
    val onPending: (GfVpnV2Settings?) -> Unit,
    val onBack: () -> Unit,
)

private fun LazyListScope.gfVpnAdvancedItems(content: GfVpnAdvancedContent) {
    val settings = content.editor.settings
    val callbacks = content.callbacks
    val presentation = content.presentation
    val state = content.state
    val feedback = content.feedback
    val autoEnabled = content.autoEnabled
    val runtimeSupported = content.runtimeSupported
    val editingEnabled = content.editor.editingEnabled
    val feedbackNearSources = content.feedbackNearSources
    val russian = content.russian
    val enabled = content.enabled
    val cyberportalCatalog = content.cyberportalCatalog
    val openCyberportal = content.openCyberportal
    item("connection") {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(desktopString("gfvpn_trust_warning"), style = MaterialTheme.typography.bodySmall)
            Text(
                presentation.status,
                color = if (state == DesktopVpnController.State.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
            if (!runtimeSupported) {
                Text(desktopString("desktop_gfvpn_unavailable"), style = MaterialTheme.typography.bodySmall)
            }
            SettingsToggle(
                desktopString("desktop_gfvpn_auto_toggle"), autoEnabled,
                editingEnabled && (runtimeSupported || autoEnabled), callbacks.onAutoEnabled,
            )
        }
    }
    if (!feedbackNearSources) gfVpnStatusItems(feedback.message, feedback.error)
    gfVpnPublicItems(
        settings = settings,
        callbacks = callbacks,
        russian = russian,
        enabled = enabled,
        packs = cyberportalCatalog.packs,
        loading = cyberportalCatalog.loading,
        onLoadPacks = openCyberportal,
        onPending = content.onPending,
        onBackToModes = {
            content.onBack()
        },
    )
    gfVpnSourceEditorItems(
        content.editor,
        callbacks,
        content.drafts,
    )
}

@Composable
private fun ObservePendingGfVpnSource(
    settings: GfVpnV2Settings,
    pending: GfVpnV2Settings?,
    error: String?,
    onRefresh: (() -> Unit)?,
    onPendingChanged: (GfVpnV2Settings?) -> Unit,
) {
    LaunchedEffect(settings, pending, error) {
        val expected = pending ?: return@LaunchedEffect
        if (settings.hasSameSourceInputs(expected)) {
            onPendingChanged(null)
            onRefresh?.invoke()
        } else if (error != null) {
            onPendingChanged(null)
        }
    }
}

private fun LazyListScope.gfVpnSourceEditorItems(
    state: GfVpnSourceEditorState,
    callbacks: DesktopGfVpnActions,
    draftCallbacks: GfVpnSourceDraftCallbacks,
) {
    gfVpnSourceFields(
        manual = state.manual,
        onManual = draftCallbacks.onManual,
        subscriptions = state.subscriptions,
        onSubscriptions = draftCallbacks.onSubscriptions,
        backend = state.backend,
        onBackend = draftCallbacks.onBackend,
        apiKey = state.apiKey,
        onApiKey = draftCallbacks.onApiKey,
        editingEnabled = state.editingEnabled,
    )
    item("source-actions") {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (state.unsaved) {
                Text(desktopString("desktop_gfvpn_save_before_connect"), style = MaterialTheme.typography.bodySmall)
            }
            GfVpnSourceActions(
                canSave = state.editingEnabled && state.unsaved,
                canRefresh = state.editingEnabled &&
                    callbacks.onRefresh != null &&
                    !state.unsaved &&
                    (state.settings.subscriptionUrls.isNotEmpty() || state.settings.backendSpec.isNotBlank()),
                message = state.message.takeIf { state.feedbackNearSources },
                error = state.error.takeIf { state.feedbackNearSources },
                onSave = {
                    callbacks.onSave(
                        state.settings.withEditedSources(
                            manualLinks = state.manual.trim(),
                            subscriptionUrls = lines(state.subscriptions),
                            backendSpec = state.backend.trim(),
                            backendApiKey = state.apiKey.trim(),
                        ),
                    )
                },
                onRefresh = { callbacks.onRefresh?.invoke() },
            )
        }
    }
}

@Composable
private fun GfVpnCyberportalConsentOverlay(
    visible: Boolean,
    russian: Boolean,
    loading: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (visible) {
        GfVpnCyberportalConsentDialog(russian, loading, onDismiss, onConfirm)
    }
}

private fun LazyListScope.gfVpnPublicItems(
    settings: GfVpnV2Settings,
    callbacks: DesktopGfVpnActions,
    russian: Boolean,
    enabled: Boolean,
    packs: List<GfVpnCyberportalPack>,
    loading: Boolean,
    onLoadPacks: (() -> Unit)?,
    onPending: (GfVpnV2Settings) -> Unit,
    onBackToModes: () -> Unit,
) {
    item("sources") {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            GfVpnSectionTitle(desktopString("desktop_gfvpn_sources"), Modifier.weight(1f))
            IconButton(
                onClick = onBackToModes,
                modifier = Modifier.testTag("gfvpn-back-to-modes"),
            ) {
                Icon(Icons.Filled.KeyboardArrowUp, contentDescription = desktopString("gfvpn_server_selection"))
            }
        }
    }
    item("public-source") {
        GfVpnCyberportalCard(
            russian = russian,
            enabled = enabled && !loading && onLoadPacks != null,
            loading = loading,
            packs = packs.filterNot { it.url in settings.subscriptionUrls },
            onLoad = { onLoadPacks?.invoke() },
        )
    }
    item("public-subscription") {
        GfVpnPublicSubscriptionCard(
            russian = russian,
            enabled = enabled && callbacks.onRefresh != null,
            settings = settings,
            onLoad = {
                if (GfVpnPublicSource.URL in settings.subscriptionUrls) {
                    callbacks.onRefresh?.invoke()
                } else {
                    // Only retained sources may contribute cached nodes before the first refresh.
                    val retained = settings.withEditedSources(
                        settings.manualLinks,
                        settings.subscriptionUrls,
                        settings.backendSpec,
                        settings.backendApiKey,
                    )
                    val next = retained.copy(subscriptionUrls = settings.subscriptionUrls + GfVpnPublicSource.URL)
                    onPending(next)
                    callbacks.onSave(next)
                }
            },
        )
    }
}

private fun GfVpnV2Settings.hasSameSourceInputs(other: GfVpnV2Settings): Boolean =
    manualLinks == other.manualLinks &&
        subscriptionUrls == other.subscriptionUrls &&
        backendSpec == other.backendSpec &&
        backendApiKey == other.backendApiKey

@Composable
private fun GfVpnPublicSubscriptionCard(
    russian: Boolean,
    enabled: Boolean,
    settings: GfVpnV2Settings,
    onLoad: () -> Unit,
) {
    val refreshesOtherSources = settings.backendSpec.isNotBlank() ||
        settings.subscriptionUrls.any { it.isNotBlank() && it != GfVpnPublicSource.URL }
    // A change to saved inputs or editing availability invalidates the open confirmation.
    var confirming by remember(settings, enabled) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (russian) {
                "Бесплатный список Pawdroid на GitHub: при загрузке GitHub увидит ваш IP. " +
                    "Узлы сторонние и могут видеть ваш трафик; после загрузки список периодически обновляется. " +
                    "Загружайте только если доверяете источнику."
            } else {
                "Free Pawdroid list on GitHub: GitHub sees your IP when loading. " +
                    "Third-party nodes can see your traffic; the list refreshes periodically after loading. " +
                    "Load only if you trust the source."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(
            enabled = enabled,
            modifier = Modifier.testTag("gfvpn-load-public-source"),
            onClick = {
                if (refreshesOtherSources) {
                    confirming = true
                } else {
                    onLoad()
                }
            },
        ) {
            Text(if (russian) "Загрузить список Pawdroid" else "Load Pawdroid list")
        }
    }
    if (confirming) {
        GfVpnPublicRefreshDialog(russian, onDismiss = { confirming = false }) {
            confirming = false
            onLoad()
        }
    }
}

@Composable
private fun GfVpnPublicRefreshDialog(russian: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (russian) "Обновить все источники gfVPN?" else "Refresh all gfVPN sources?") },
        text = {
            Text(
                if (russian) {
                    "Pawdroid будет сохранён в подписках. Обновятся все подписки и данные с настроенного " +
                        "сервера get_config. GitHub и другие источники увидят ваш IP. Список будет обновляться " +
                        "периодически. Выбранные узлы могут видеть ваш трафик."
                } else {
                    "Pawdroid will be saved as a subscription. All subscriptions and the configured get_config " +
                        "server will be refreshed. GitHub and the other sources will see your IP. The list will " +
                        "refresh periodically. Selected nodes may see your traffic."
                },
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("gfvpn-public-refresh-confirm")) {
                Text(if (russian) "Обновить все" else "Refresh all")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("gfvpn-public-refresh-cancel")) {
                Text(if (russian) "Отмена" else "Cancel")
            }
        },
    )
}

@Composable
private fun GfVpnCyberportalCard(
    russian: Boolean,
    enabled: Boolean,
    loading: Boolean,
    packs: List<GfVpnCyberportalPack>,
    onLoad: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (russian) {
                "Сторонний каталог Cyberportal. Сайт увидит ваш IP; выбранные серверы могут видеть " +
                    "ваш трафик. Выберите пакет из каталога без ручного ввода ссылки."
            } else {
                "Third-party Cyberportal catalogue. The site sees your IP; selected servers may see " +
                    "your traffic. Choose a pack without entering a subscription link."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(
            enabled = enabled,
            onClick = onLoad,
            modifier = Modifier.testTag("gfvpn-load-cyberportal-catalog"),
        ) {
            Text(
                when {
                    loading && russian -> "Загрузка каталога…"
                    loading -> "Loading catalogue…"
                    packs.isNotEmpty() && russian -> "Выбрать пакет Cyberportal"
                    packs.isNotEmpty() -> "Choose a Cyberportal pack"
                    russian -> "Показать пакеты Cyberportal"
                    else -> "Browse Cyberportal packs"
                },
            )
        }
    }
}

/** The picker survives scrolling and can open when the catalogue arrived before the first frame. */
@Composable
private fun rememberGfVpnBrowser(
    catalog: DesktopGfVpnCatalogState,
    settings: GfVpnV2Settings,
    enabled: Boolean,
    russian: Boolean,
    actions: DesktopGfVpnActions,
    runtimeSupported: Boolean,
    requestConsent: () -> Unit,
    onAdd: (GfVpnV2Settings) -> Unit,
): (() -> Unit)? {
    if (actions.onLoadCyberportalPacks == null) return null
    val packs = catalog.packs.filterNot { it.url in settings.subscriptionUrls }
    var open by remember(catalog.packs) { mutableStateOf(packs.isNotEmpty()) }
    if (open && enabled && packs.isNotEmpty()) {
        GfVpnCyberportalPicker(
            russian = russian,
            packs = packs,
            dismiss = { open = false },
            quickStart = actions.onQuickStart.takeIf { runtimeSupported && settings.allowsQuickStart() },
            onSelectPack = { pack ->
                val retained = settings.withEditedSources(
                    settings.manualLinks, settings.subscriptionUrls, settings.backendSpec, settings.backendApiKey,
                )
                onAdd(retained.copy(subscriptionUrls = (settings.subscriptionUrls + pack.url).distinct()))
            },
        )
    }
    return { if (packs.isEmpty()) requestConsent() else open = true }
}

@Composable
private fun GfVpnCyberportalPicker(
    russian: Boolean,
    packs: List<GfVpnCyberportalPack>,
    dismiss: () -> Unit,
    quickStart: ((List<GfVpnCyberportalPack>) -> Unit)?,
    onSelectPack: (GfVpnCyberportalPack) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { dismiss() },
        title = { Text(if (russian) "Пакеты Cyberportal" else "Cyberportal packs") },
        text = {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                if (quickStart != null) {
                    item("quick-start") {
                        GfVpnQuickStartOffer(packs, russian) {
                            dismiss()
                            quickStart(it)
                        }
                    }
                }
                items(packs, key = { it.id }) { pack ->
                    TextButton(
                        onClick = {
                            dismiss()
                            onSelectPack(pack)
                        },
                        modifier = Modifier.fillMaxWidth()
                            .testTag(DESKTOP_GFVPN_CYBERPORTAL_PACK_TEST_TAG_PREFIX + pack.id),
                    ) { Text("${pack.id} · ${pack.label}") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { dismiss() }) {
                Text(if (russian) "Закрыть" else "Close")
            }
        },
    )
}

private fun LazyListScope.gfVpnSourceFields(
    manual: String,
    onManual: (String) -> Unit,
    subscriptions: String,
    onSubscriptions: (String) -> Unit,
    backend: String,
    onBackend: (String) -> Unit,
    apiKey: String,
    onApiKey: (String) -> Unit,
    editingEnabled: Boolean,
) {
    item("manual") {
        OutlinedTextField(
            value = manual,
            onValueChange = onManual,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(desktopString("desktop_gfvpn_links")) },
            supportingText = { Text(desktopString("desktop_gfvpn_links_hint")) },
            minLines = 4,
            enabled = editingEnabled,
        )
    }
    item("subscriptions") {
        OutlinedTextField(
            value = subscriptions,
            onValueChange = onSubscriptions,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(desktopString("desktop_gfvpn_subscription_urls")) },
            supportingText = { Text(desktopString("desktop_gfvpn_subscription_hint")) },
            minLines = 2,
            enabled = editingEnabled,
        )
    }
    item("backend") {
        OutlinedTextField(
            value = backend,
            onValueChange = onBackend,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(desktopString("desktop_gfvpn_backend")) },
            singleLine = true,
            enabled = editingEnabled,
        )
    }
    item("api-key") { GfVpnBackendKeyField(apiKey, onApiKey, editingEnabled) }
}

private fun DesktopGfVpnActions.withSourceFeedback(onLocation: (Boolean) -> Unit) = DesktopGfVpnActions(
    onSave = {
        onLocation(true)
        onSave(it)
    },
    onRefresh = onRefresh?.let { refresh ->
        {
            onLocation(true)
            refresh()
        }
    },
    onMeasure = {
        onLocation(false)
        onMeasure()
    },
    onSelect = {
        onLocation(false)
        onSelect(it)
    },
    onAutoEnabled = {
        onLocation(false)
        onAutoEnabled(it)
    },
    onConnect = {
        onLocation(false)
        onConnect()
    },
    onDisconnect = {
        onLocation(false)
        onDisconnect()
    },
    onOpenSplitTunnel = onOpenSplitTunnel,
)

private fun LazyListScope.gfVpnStatusItems(message: String?, error: String?) {
    if (message == null && error == null) return
    item("messages") { GfVpnStatusText(message, error) }
}

@Composable
private fun GfVpnStatusText(message: String?, error: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun GfVpnBackendKeyField(value: String, onChange: (String) -> Unit, enabled: Boolean) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(desktopString("desktop_gfvpn_api_key")) },
        visualTransformation = PasswordVisualTransformation(),
        singleLine = true,
        enabled = enabled,
    )
}

@Composable
private fun GfVpnSourceActions(
    canSave: Boolean,
    canRefresh: Boolean,
    message: String?,
    error: String?,
    onSave: () -> Unit,
    onRefresh: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (message != null || error != null) GfVpnStatusText(message, error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSave, enabled = canSave) { Text(desktopString("singbox_save_button")) }
            OutlinedButton(
                onClick = onRefresh,
                enabled = canRefresh,
                colors = desktopSurfaceOutlinedButtonColors(),
            ) { Text(desktopString("desktop_gfvpn_refresh")) }
        }
    }
}

private const val GFVPN_DROPDOWN_LIMIT = 40

private fun desktopGfVpnNodeLabel(node: GfVpnNode, latencies: Map<String, Long?>, languageTag: String): String {
    val latency = desktopGfVpnLatencyLabel(node, latencies, languageTag)?.let { " · $it" }.orEmpty()
    val address = if (node.protocol == GfVpnProtocol.WIREGUARD) {
        " · " + node.localAddresses.joinToString(", ")
    } else {
        ""
    }
    return node.label + " · " + node.protocol.scheme + address + latency
}

@OptIn(ExperimentalLayoutApi::class)
private fun LazyListScope.gfVpnServerItems(
    selection: String,
    nodes: List<GfVpnNode>,
    emptyTextKey: String,
    latencies: Map<String, Long?>,
    languageTag: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    onMeasure: () -> Unit,
    onOpenSources: () -> Unit,
) {
    if (nodes.isEmpty()) {
        item("empty") { Text(desktopString(emptyTextKey), style = MaterialTheme.typography.bodyMedium) }
        return
    }
    item("measure") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onMeasure, enabled = enabled, colors = desktopSurfaceOutlinedButtonColors()) {
                Text(desktopString("desktop_gfvpn_measure"))
            }
            TextButton(
                onClick = onOpenSources,
                modifier = Modifier.testTag("gfvpn-go-to-sources"),
            ) { Text(desktopString("desktop_gfvpn_sources")) }
        }
    }
    // A malformed or missing country cannot become a country selection; its node stays directly selectable.
    val groups = nodes.groupBy { node -> node.country?.takeIf { GfVpnCountries.normalize(it) == it } }
    val countries = gfVpnCountryItems(
        groups.filterKeys { it != null }.map { (country, members) ->
            requireNotNull(country) to members.map { it.key to desktopGfVpnNodeLabel(it, latencies, languageTag) }
        },
        Locale.forLanguageTag(languageTag),
    )
    val selectedCountry = if (selection.startsWith("country:")) {
        selection.removePrefix("country:")
    } else {
        nodes.firstOrNull { it.key == selection }?.country
    }
    countries.forEach { country ->
        val selected = country.code == selectedCountry
        gfVpnCountrySelectionItems(
            state = GfVpnCountrySelectionState(
                country = country,
                label = {
                    desktopString("gfvpn_country_entry", country.flag, country.name, country.choices.size)
                },
                selected = selected,
                selection = if (selection == "country:${country.code}") country.code else selection,
                enabled = enabled,
                serverLabel = { desktopString("gfvpn_server") },
                anyLabel = { desktopString("gfvpn_any_server") },
                dropdownLimit = GFVPN_DROPDOWN_LIMIT,
            ),
            actions = GfVpnCountrySelectionActions(
                onSelectCountry = { onSelect("country:$it") },
                onSelectServer = { onSelect(if (it == country.code) "country:$it" else it) },
                countryModifier = { Modifier.testTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + "country:" + it) },
                choiceModifier = { Modifier.testTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + it) },
            ),
        )
    }
    items(groups[null].orEmpty(), key = { "node:" + it.key }) { node ->
        GfVpnOption(node.key, desktopGfVpnNodeLabel(node, latencies, languageTag), selection, enabled, onSelect)
    }
}

@Composable
private fun GfVpnOption(key: String, label: String, selection: String, enabled: Boolean, onSelect: (String) -> Unit) {
    SettingsOptionCard(
        label = label,
        selected = selection == key,
        enabled = enabled,
        onClick = { onSelect(key) },
        modifier = Modifier.testTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + key),
    )
}
