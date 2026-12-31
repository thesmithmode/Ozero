package ru.ozero.desktop.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.settings.engines.SingboxMainActions
import ru.ozero.app.ui.settings.engines.SingboxChainItem
import ru.ozero.app.ui.settings.engines.SingboxMainChainEntry
import ru.ozero.app.ui.settings.engines.SingboxMainGroup
import ru.ozero.app.ui.settings.engines.SingboxMainLabels
import ru.ozero.app.ui.settings.engines.SingboxMainMenuAction
import ru.ozero.app.ui.settings.engines.SingboxMainProfile
import ru.ozero.app.ui.settings.engines.SingboxMainScreen
import ru.ozero.app.ui.settings.engines.SingboxMainState
import ru.ozero.app.ui.settings.engines.singboxChainPresentation
import ru.ozero.app.ui.settings.engines.singboxChainLabels
import ru.ozero.app.ui.settings.engines.singboxCurrentServer
import ru.ozero.app.ui.settings.engines.toSingboxProfileDisplay
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

internal data class DesktopSingboxMainInputs(
    val importInputs: SingboxImportInputs,
    val subscriptions: SingboxSubscriptionState,
    val selection: SingboxSubscriptionSelection,
    val access: SingboxSettingsAccess,
)

internal data class DesktopSingboxMainActions(
    val subscriptions: SingboxSubscriptionActions,
    val selectImported: (SingboxDesktopProfile) -> Unit,
    val importFile: () -> Boolean,
    val saveSelection: () -> Unit,
    val isCurrentImportedProfile: (SingboxDesktopProfile) -> Boolean,
)

@Composable
internal fun DesktopSingboxMain(
    modifier: Modifier,
    scrollState: LazyListState,
    inputs: DesktopSingboxMainInputs,
    actions: DesktopSingboxMainActions,
    onBack: () -> Unit,
    onOpenAdvanced: () -> Unit,
    dialogs: DesktopSingboxDialogsState,
    extraDialogs: @Composable () -> Unit,
    snackbarHostState: SnackbarHostState,
) {
    val state = inputs.subscriptions
    val selection = inputs.selection
    val access = inputs.access
    val groups = state.subscriptions.sortedBy(DesktopSubscriptionGroup::userOrder)
    val profiles = groups.flatMap { it.profiles }.associateBy { it.id }
    var expandedGroupId by remember { mutableStateOf<String?>(null) }
    val pendingRefresh = remember { DesktopPendingGroupRefresh() }
    LaunchedEffect(expandedGroupId, groups, access.canEditSubscriptions, state.refreshingSubscriptionId) {
        if (expandedGroupId != null && groups.none { it.id == expandedGroupId }) expandedGroupId = null
        pendingRefresh.take(expandedGroupId, groups, access.canEditSubscriptions, state.refreshingSubscriptionId)
            ?.let(actions.subscriptions.onRefreshSubscription)
    }
    var addMenu by remember { mutableStateOf(false) }
    val chainPresentation = singboxChainPresentation(
        profiles.values.toList(), { it.id }, selection.selectedSubscriptionProfileId, selection.chainProfileIds,
    )
    val canReorder = access.canEditChain && chainPresentation.canReorder
    val chain = desktopSingboxChain(chainPresentation.chain, groups, canReorder, access.canEditChain)
    SingboxMainScreen(
        modifier = modifier,
        listState = scrollState,
        state = SingboxMainState(
            groups = desktopSingboxGroups(groups, inputs, expandedGroupId),
            autoSelected = selection.automaticSelected && selection.autoGroupId == null,
            currentServer = desktopSingboxCurrentServer(selection, profiles),
            chain = chain,
            chainAddable = desktopSingboxChainAddable(chainPresentation.addable, selection, access),
            showChain = profiles.isNotEmpty() || chain.isNotEmpty(),
            pinging = state.probe.running || state.probe.cleanupPending,
            refreshing = state.refreshingSubscriptionId != null &&
                state.refreshingSubscriptionId != AUTO_SUBSCRIPTIONS_REFRESH_ID,
            canRefreshAll = access.canEditSubscriptions && groups.any { !it.local },
            showAddMenu = addMenu,
            showAddGroup = false,
            addGroupName = "", addGroupUrl = "", addGroupError = null,
            showManualLinks = dialogs.manualDialog, manualInput = dialogs.manualInput,
            manualGroupName = dialogs.manualName,
            manualError = state.manualImportError,
            savingManual = !access.canEditSubscriptions || state.manualImportInProgress,
            showInsecureConfirmation = false,
            autoEnabled = access.canSelectAutomatic,
            chainEnabled = access.canEditChain,
            byeDpiChainEnabled = selection.byeDpiChainEnabled,
            byeDpiChainAvailable = selection.byeDpiChainAvailable,
            byeDpiChainEditable = access.sessionIdle,
            pingAllEnabled = access.canProbe && groups.isNotEmpty(),
            addEnabled = access.canImport || access.canEditSubscriptions,
            addSubscriptionEnabled = access.canEditSubscriptions,
            manualLinksEnabled = access.canEditSubscriptions,
            importFileEnabled = access.canImport,
            virtualizeProfiles = true,
            canCancelRefresh = actions.subscriptions.onCancelRefresh != null,
            listTag = DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG,
        ),
        labels = desktopSingboxMainLabels(),
        actions = desktopSingboxActions(
            inputs, actions, dialogs, groups, profiles, { id ->
                groups.firstOrNull { it.id == id }?.let { group ->
                    pendingRefresh.onToggle(expandedGroupId, group, state.refreshingSubscriptionId)
                }
                expandedGroupId = if (expandedGroupId == id) null else id
            }, pendingRefresh, canReorder,
            onBack, onOpenAdvanced, { addMenu = it },
        ),
        extraDialogs = extraDialogs,
        snackbarHostState = snackbarHostState,
    )
}

internal fun emptyRemoteGroupToRefresh(
    expandedGroupId: String?, group: DesktopSubscriptionGroup, canRefresh: Boolean,
): String? = group.id.takeIf {
    expandedGroupId != group.id && canRefresh && !group.local && group.profiles.isEmpty()
}

internal class DesktopPendingGroupRefresh {
    private var pendingId: String? = null

    fun onToggle(expandedGroupId: String?, group: DesktopSubscriptionGroup, refreshingId: String? = null) {
        pendingId = emptyRemoteGroupToRefresh(expandedGroupId, group, true)
        discardIfRefreshing(refreshingId)
    }

    fun discardIfRefreshing(refreshingId: String?) {
        if (refreshingId != null && (refreshingId == pendingId || refreshingId == ALL_SUBSCRIPTIONS_REFRESH_ID)) {
            pendingId = null
        }
    }

    fun take(
        expandedGroupId: String?, groups: List<DesktopSubscriptionGroup>, canRefresh: Boolean,
        refreshingId: String? = null,
    ): String? {
        discardIfRefreshing(refreshingId)
        val id = pendingId ?: return null
        val group = groups.firstOrNull { it.id == id }
        val invalidGroup = group == null || group.local || group.profiles.isNotEmpty()
        if (expandedGroupId != id || invalidGroup) {
            pendingId = null
            return null
        }
        if (!canRefresh) return null
        pendingId = null
        return id
    }
}

@Composable
private fun desktopSingboxCurrentServer(
    selection: SingboxSubscriptionSelection,
    profiles: Map<String, DesktopSubscriptionProfile>,
): String? = when {
    !selection.automaticSelected ->
        selection.selectedSubscriptionProfileId?.let { profiles[it] }?.name?.let {
            singboxCurrentServer(it, desktopString("singbox_current_server", "%s"))
        }
    else -> null
}

private fun desktopSingboxChainAddable(
    profiles: List<DesktopSubscriptionProfile>,
    selection: SingboxSubscriptionSelection,
    access: SingboxSettingsAccess,
): List<SingboxMainChainEntry> = profiles.map {
    SingboxMainChainEntry(
        it.id, it.name,
        enabled = canToggleChainProfile(
            it.id, selection.selectedSubscriptionProfileId, -1,
            selection.chainProfileIds.size >= MAX_SINGBOX_CHAIN_PROFILES, access.canEditChain,
        ),
    )
}

@Composable
private fun desktopSingboxChain(
    chain: List<SingboxChainItem<DesktopSubscriptionProfile, String>>,
    groups: List<DesktopSubscriptionGroup>,
    canReorder: Boolean,
    canEdit: Boolean,
): List<SingboxMainChainEntry> = chain.mapIndexed { index, item ->
    val step = desktopString("singbox_chain_step", index + 1)
    val (name, stepLabel) = singboxChainLabels(
        item.profile?.name, groups.firstNotNullOfOrNull { it.unavailableChainNames[item.id] }, item.id, step,
    )
    SingboxMainChainEntry(
        id = item.id, name = name, stepLabel = stepLabel, enabled = canReorder,
        removeEnabled = canEdit, testTagPrefix = "desktop-singbox-chain-${item.id}-",
    )
}

private fun selectDesktopSingboxProfile(
    id: String,
    profiles: Map<String, DesktopSubscriptionProfile>,
    groups: List<DesktopSubscriptionGroup>,
    access: SingboxSettingsAccess,
    selection: SingboxSubscriptionSelection,
) {
    profiles[id]?.let { profile ->
        val group = groups.firstOrNull { it.profiles.any { item -> item.id == id } }
        if (group != null && access.canSelectCached(group.id)) selection.onSelectSubscriptionProfile(profile)
    }
}

private fun desktopSingboxActions(
    inputs: DesktopSingboxMainInputs,
    actions: DesktopSingboxMainActions,
    dialogs: DesktopSingboxDialogsState,
    groups: List<DesktopSubscriptionGroup>,
    profiles: Map<String, DesktopSubscriptionProfile>,
    toggleGroup: (String) -> Unit,
    pendingRefresh: DesktopPendingGroupRefresh,
    canReorder: Boolean,
    onBack: () -> Unit,
    onOpenAdvanced: () -> Unit,
    setAddMenu: (Boolean) -> Unit,
): SingboxMainActions {
    val selection = inputs.selection
    val access = inputs.access
    return SingboxMainActions(
        back = onBack,
        openAdvanced = onOpenAdvanced,
        selectAuto = { if (access.canSelectAutomatic) selection.onSelectAutomatic() },
        selectProfile = { id -> selectDesktopSingboxProfile(id, profiles, groups, access, selection) },
        selectAutoGroup = { id -> if (access.canSelectCached(id)) selection.onSelectAutoGroup(id) },
        setExcludedCountries = { id, countries, done ->
            if (access.canSelectCached(id)) selection.onSetExcludedCountries(id, countries, done) else done(false)
        },
        pinProfile = { id, pin -> pinDesktopSingboxProfile(id, pin, groups, profiles, access, selection) },
        toggleGroup = toggleGroup,
        refreshGroup = { id -> if (access.canEditSubscriptions) actions.subscriptions.onRefreshSubscription(id) },
        pingGroup = { id -> if (access.canProbe) actions.subscriptions.onProbe(id) },
        deleteGroup = { id -> deleteDesktopSingboxGroup(id, groups, access, actions.subscriptions) },
        cancelRefresh = {
            pendingRefresh.discardIfRefreshing(inputs.subscriptions.refreshingSubscriptionId)
            actions.subscriptions.onCancelRefresh?.invoke()
        },
        cancelPing = actions.subscriptions.onStopProbe,
        refreshAll = { if (access.canEditSubscriptions) actions.subscriptions.onRefreshAllSubscriptions() },
        pingAll = { if (access.canProbe) actions.subscriptions.onProbe(null) },
        chainAdd = { id -> addDesktopSingboxChainProfile(id, access, selection) },
        byeDpiChainChange = { enabled -> changeDesktopByeDpiChain(enabled, access, selection) },
        chainRemove = { id ->
            removeDesktopSingboxChainProfile(id, profiles, access, selection)
        },
        chainMove = { id, delta -> moveDesktopSingboxChain(id, delta, canReorder, selection) },
        showAddMenu = setAddMenu,
        showAddGroup = { show -> dialogs.editor.openEditor(access, null, show) },
        addGroupName = {},
        addGroupUrl = {},
        confirmAddGroup = {},
        showManualLinks = { show ->
            setAddMenu(false)
            showDesktopManualLinks(
                show, access, dialogs, actions.subscriptions, inputs.importInputs.onManualDialogChange,
            )
        },
        manualInput = {
            if (access.canEditSubscriptions && !inputs.subscriptions.manualImportInProgress) {
                dialogs.manualInput = it
                actions.subscriptions.onClearManualImportError()
            }
        },
        manualGroupName = {
            if (access.canEditSubscriptions && !inputs.subscriptions.manualImportInProgress) dialogs.manualName = it
        },
        confirmManual = {
            if (!inputs.subscriptions.manualImportInProgress) {
                confirmDesktopManualLinks(
                    access, dialogs, actions.subscriptions, inputs.importInputs.onManualDialogChange,
                )
            }
        },
        importFile = {
            if (access.canImport) {
                dialogs.profileDialog = actions.importFile()
            }
        },
        confirmInsecure = {},
        groupExtra = { id, action ->
            desktopSingboxGroupAction(id, action, groups, access, actions.subscriptions, dialogs)
        },
    )
}

private fun deleteDesktopSingboxGroup(
    id: String,
    groups: List<DesktopSubscriptionGroup>,
    access: SingboxSettingsAccess,
    actions: SingboxSubscriptionActions,
) {
    if (access.canEditSubscriptions && groups.any { it.id == id }) actions.onRemoveSubscription(id)
}

private fun changeDesktopByeDpiChain(
    enabled: Boolean,
    access: SingboxSettingsAccess,
    selection: SingboxSubscriptionSelection,
) {
    if (access.sessionIdle && (!enabled || selection.byeDpiChainAvailable)) {
        selection.onByeDpiChainChange(enabled)
    }
}

private fun moveDesktopSingboxChain(
    id: String,
    delta: Int,
    canReorder: Boolean,
    selection: SingboxSubscriptionSelection,
) {
    if (canReorder && id in selection.chainProfileIds && delta in listOf(-1, 1)) {
        selection.onMoveChainProfile(id, delta)
    }
}

private fun removeDesktopSingboxChainProfile(
    id: String,
    profiles: Map<String, DesktopSubscriptionProfile>,
    access: SingboxSettingsAccess,
    selection: SingboxSubscriptionSelection,
) {
    if (access.canEditChain && id in selection.chainProfileIds) {
        if (id in profiles) {
            selection.onChainProfileToggle(id, false)
        } else {
            selection.onRemoveMissingChainProfile(id, selection.chainProfileIds)
        }
    }
}

private fun pinDesktopSingboxProfile(
    id: String,
    pin: Boolean,
    groups: List<DesktopSubscriptionGroup>,
    profiles: Map<String, DesktopSubscriptionProfile>,
    access: SingboxSettingsAccess,
    selection: SingboxSubscriptionSelection,
) {
    val group = groups.firstOrNull { it.profiles.any { profile -> profile.id == id } }
    if (group != null && access.canSelectCached(group.id)) {
        profiles[id]?.let { selection.onPinProfile(it, pin) }
    } else if (group == null && !pin && access.canSelectAutomatic) {
        if (id != selection.pinnedProfileId) return
        selection.onUnpinMissingProfile(id)
    }
}

private fun addDesktopSingboxChainProfile(
    id: String,
    access: SingboxSettingsAccess,
    selection: SingboxSubscriptionSelection,
) {
    if (
        canToggleChainProfile(
            id, selection.selectedSubscriptionProfileId, -1,
            selection.chainProfileIds.size >= MAX_SINGBOX_CHAIN_PROFILES, access.canEditChain,
        )
    ) {
        selection.onChainProfileToggle(id, true)
    }
}

private fun showDesktopManualLinks(
    show: Boolean,
    access: SingboxSettingsAccess,
    dialogs: DesktopSingboxDialogsState,
    actions: SingboxSubscriptionActions,
    onDialogChange: (Boolean) -> Unit,
) {
    if (!show && !actions.onCancelManualImport()) return
    dialogs.manualDialog = show && access.canEditSubscriptions
    onDialogChange(dialogs.manualDialog)
    if (!show) {
        dialogs.manualSavePending = false
        dialogs.manualInput = ""
        dialogs.manualName = ""
        actions.onClearManualImportError()
    }
}

private fun confirmDesktopManualLinks(
    access: SingboxSettingsAccess,
    dialogs: DesktopSingboxDialogsState,
    actions: SingboxSubscriptionActions,
    onDialogChange: (Boolean) -> Unit,
) {
    if (!access.canEditSubscriptions) return
    dialogs.manualSavePending = true
    if (actions.onImportManualLinks(dialogs.manualName, dialogs.manualInput)) {
        dialogs.manualSavePending = false
        dialogs.manualDialog = false
        onDialogChange(false)
        dialogs.manualInput = ""
        dialogs.manualName = ""
    }
}

private fun SubscriptionEditor.openEditor(
    access: SingboxSettingsAccess,
    group: DesktopSubscriptionGroup?,
    show: Boolean = true,
) {
    if (!show || !access.canEditSubscriptions) return
    invalidateAttempt()
    editingSource = group
    name = group?.name.orEmpty()
    url = group?.url.orEmpty()
    showDialog = true
}

private fun desktopSingboxGroupAction(
    id: String,
    action: String,
    groups: List<DesktopSubscriptionGroup>,
    access: SingboxSettingsAccess,
    actions: SingboxSubscriptionActions,
    dialogs: DesktopSingboxDialogsState,
) {
    val group = groups.firstOrNull { it.id == id } ?: return
    when (action) {
        "details" -> dialogs.detailsId = id
        "edit" -> dialogs.editor.openEditor(access, group)
        "up" -> if (access.canEditSubscriptions) actions.onMoveSubscription(id, -1)
        "down" -> if (access.canEditSubscriptions) actions.onMoveSubscription(id, 1)
        "auto" -> if (access.canEditSubscriptions) actions.onToggleAutoUpdate(id, !group.autoUpdate)
    }
}

@Composable
private fun desktopSingboxGroups(
    groups: List<DesktopSubscriptionGroup>,
    inputs: DesktopSingboxMainInputs,
    expandedGroupId: String?,
): List<SingboxMainGroup> {
    val state = inputs.subscriptions
    val selection = inputs.selection
    val access = inputs.access
    return groups.map { group ->
        val pending = group.profiles.any { it.id in state.probe.pending }
        val options = desktopSingboxGroupOptions(group, groups.lastIndex, access.canEditSubscriptions)
        SingboxMainGroup(
            id = group.id,
            title = group.name,
            status = desktopSubscriptionStatus(group),
            expanded = expandedGroupId == group.id,
            failed = group.lastRefreshErrorCode != null,
            refreshing = state.refreshingSubscriptionId == group.id,
            pinging = pending,
            hasRefreshSource = !group.local,
            countryCodes = ru.ozero.singboxfmt.singboxCountryChoices(
                group.profiles.map { it.name }, selection.excludedCountriesByGroup[group.id].orEmpty(),
            ),
            excludedCountries = selection.excludedCountriesByGroup[group.id].orEmpty(),
            autoSelected = selection.automaticSelected && selection.autoGroupId == group.id,
            policyEnabled = access.canSelectCached(group.id),
            error = group.lastRefreshErrorCode?.let {
                desktopSubscriptionRefreshError(it, LocalDesktopLanguageTag.current)
            },
            profiles = sortDesktopSubscriptionProfiles(
                group.profiles, selection.sortSubscriptionProfilesByName, state.probe.results,
            ).map { profile ->
                val display = profile.name.toSingboxProfileDisplay()
                val result = state.probe.results[profile.id]
                SingboxMainProfile(
                    id = profile.id,
                    title = display.title,
                    subtitle = display.subtitle,
                    selected = selection.selectedSubscriptionProfileId == profile.id,
                    pinned = selection.pinnedProfileId == profile.id,
                    pinEnabled = access.canSelectCached(group.id),
                    pending = profile.id in state.probe.pending,
                    status = singboxProbeLabel(profile.id, state.probe),
                    latencyMs = result?.latencyMs,
                    probeFailed = result != null && result.latencyMs == null,
                    enabled = access.canSelectCached(group.id),
                    testTag = DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + group.id + ":" + profile.id,
                )
            },
            extraActions = options,
            pingEnabled = access.canProbe && group.profiles.isNotEmpty(),
            refreshEnabled = access.canEditSubscriptions,
            deleteEnabled = access.canEditSubscriptions,
            testTag = DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX + group.id,
            toggleTag = "singbox-group-toggle-${group.id}",
            menuTag = "singbox-group-menu-${group.id}",
        )
    }
}

@Composable
private fun desktopSingboxGroupOptions(
    group: DesktopSubscriptionGroup,
    lastIndex: Int,
    canEdit: Boolean,
): List<SingboxMainMenuAction> {
    val options = mutableListOf(
        SingboxMainMenuAction("details", desktopString("desktop_singbox_details")),
        SingboxMainMenuAction("edit", desktopString("fptn_token_edit"), canEdit),
        SingboxMainMenuAction("up", desktopString("desktop_singbox_move_up"), canEdit && group.userOrder > 0),
        SingboxMainMenuAction(
            "down", desktopString("desktop_singbox_move_down"), canEdit && group.userOrder < lastIndex,
        ),
    )
    if (!group.local) {
        val label = if (group.autoUpdate) "desktop_singbox_auto_disable" else "desktop_singbox_auto_enable"
        options += SingboxMainMenuAction("auto", desktopString(label), canEdit)
    }
    return options
}

@Composable
private fun desktopSingboxMainLabels(): SingboxMainLabels {
    val languageTag = LocalDesktopLanguageTag.current
    return SingboxMainLabels(
        title = desktopString("settings_singbox_title"),
        groupSettings = desktopString("settings_title"),
        autoTitle = desktopString("singbox_auto_mode_title"),
        chainTitle = desktopString("singbox_chain_title"),
        chainSummary = desktopString("singbox_chain_summary"),
        chainEmpty = desktopString("singbox_chain_empty"),
        chainAdd = desktopString("singbox_chain_add"),
        chainRemove = desktopString("singbox_chain_remove"),
        ping = desktopString("singbox_group_ping"),
        refresh = desktopString("singbox_group_refresh"),
        delete = desktopString("singbox_group_delete"),
        noProfiles = desktopString("singbox_no_profiles_hint"),
        addMenu = desktopString("saved_strategy_add_button"),
        addSubscription = desktopString("singbox_add_menu_subscription"),
        addManual = desktopString("singbox_add_menu_manual"),
        addFile = desktopString("singbox_add_menu_file"),
        pingAll = desktopString("singbox_ping_all_button"),
        refreshAll = desktopString("singbox_refresh_all_button"),
        cancel = desktopString("singbox_cancel"),
        save = desktopString("singbox_save_button"),
        missingGroupMessage = desktopString("desktop_action_subscription_source_unavailable"),
        deleteTitle = desktopString("singbox_group_delete_confirm_title"),
        deleteMessage = { name -> DesktopStrings.get("singbox_group_delete_confirm_message", languageTag, name) },
        insecureTitle = desktopString("singbox_insecure_retry_title"),
        insecureMessage = desktopString("singbox_insecure_retry_message"),
        insecureConfirm = desktopString("singbox_insecure_retry_confirm"),
        probeTitle = desktopString("singbox_probe_all_privacy_title"),
        probeMessage = desktopString("singbox_probe_all_privacy_message"),
        probeConfirm = desktopString("singbox_probe_all_privacy_confirm"),
        addGroupTitle = desktopString("singbox_add_group_title"),
        addGroupConfirm = desktopString("singbox_add_group_button"),
        groupName = desktopString("singbox_group_name_hint"),
        groupUrl = desktopString("singbox_group_url_hint"),
        groupNamePlaceholder = desktopString("singbox_group_name_auto_hint"),
        manualName = desktopString("singbox_manual_links_name_hint"),
        groupAuto = desktopString("engine_chip_auto"),
        excluded = desktopString("singbox_exclude_countries"),
        pin = desktopString("saved_strategy_pin"),
        unpin = desktopString("saved_strategy_unpin"),
    )
}
