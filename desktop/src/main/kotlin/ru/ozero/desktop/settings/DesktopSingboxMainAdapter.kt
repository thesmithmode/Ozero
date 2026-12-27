package ru.ozero.desktop.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.settings.engines.SingboxMainActions
import ru.ozero.app.ui.settings.engines.SingboxMainChainEntry
import ru.ozero.app.ui.settings.engines.SingboxMainGroup
import ru.ozero.app.ui.settings.engines.SingboxMainLabels
import ru.ozero.app.ui.settings.engines.SingboxMainMenuAction
import ru.ozero.app.ui.settings.engines.SingboxMainProfile
import ru.ozero.app.ui.settings.engines.SingboxMainScreen
import ru.ozero.app.ui.settings.engines.SingboxMainState
import ru.ozero.app.ui.settings.engines.singboxChainPresentation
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
    val importFile: () -> Unit,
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
) {
    val state = inputs.subscriptions
    val selection = inputs.selection
    val access = inputs.access
    val groups = state.subscriptions.sortedBy(DesktopSubscriptionGroup::userOrder)
    val profiles = groups.flatMap { it.profiles }.associateBy { it.id }
    var expanded by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var addMenu by remember { mutableStateOf(false) }
    val chainPresentation = singboxChainPresentation(
        groups.flatMap { it.profiles }, { it.id }, selection.selectedSubscriptionProfileId, selection.chainProfileIds,
        blockingMissingIds = if (state.subscriptionStoreAvailable) {
            selection.chainProfileIds.filterNot { it in profiles }.toSet()
        } else {
            emptySet()
        },
    )
    val canReorder = access.canEditSubscriptions && chainPresentation.canReorder
    val chain = chainPresentation.chain.mapIndexed { index, item ->
        SingboxMainChainEntry(
            id = item.id,
            name = item.profile?.name
                ?: desktopSingboxText("Недоступный узел ${index + 1}", "Unavailable node ${index + 1}"),
            stepLabel = desktopString("singbox_chain_step", index + 1),
            enabled = canReorder,
            removeEnabled = access.canEditSubscriptions,
            testTagPrefix = "desktop-singbox-chain-${item.id}-",
        )
    }
    val uiGroups = desktopSingboxGroups(groups, inputs, expanded)
    val labels = desktopSingboxMainLabels()
    SingboxMainScreen(
        modifier = modifier,
        listState = scrollState,
        state = SingboxMainState(
            groups = uiGroups,
            autoSelected = selection.automaticSelected && selection.autoGroupId == null,
            currentServer = when {
                !selection.automaticSelected ->
                    selection.selectedSubscriptionProfileId?.let { profiles[it] }?.name?.let {
                        singboxCurrentServer(it, desktopString("singbox_current_server", "%s"))
                    }
                else -> null
            },
            chain = chain,
            chainAddable = chainPresentation.addable.map {
                SingboxMainChainEntry(
                    it.id, it.name,
                    enabled = canToggleChainProfile(
                        it.id, selection.selectedSubscriptionProfileId, -1,
                        selection.chainProfileIds.size >= MAX_SINGBOX_CHAIN_PROFILES, access.canEditSubscriptions,
                    ),
                )
            },
            showChain = profiles.isNotEmpty() || chain.isNotEmpty(),
            pinging = state.probe.running || state.probe.cleanupPending,
            refreshing = state.refreshingSubscriptionId != null,
            canRefreshAll = access.canEditSubscriptions && groups.any { !it.local },
            showAddMenu = addMenu,
            showAddGroup = false,
            addGroupName = "", addGroupUrl = "", addGroupError = null,
            showManualLinks = dialogs.manualDialog, manualInput = dialogs.manualInput,
            manualGroupName = dialogs.manualName,
            manualError = state.manualImportError,
            savingManual = !access.canEditSubscriptions, showInsecureConfirmation = false,
            menuActions = listOf(
                SingboxMainMenuAction("profile", desktopSingboxText("Локальный профиль", "Local profile")),
                SingboxMainMenuAction("status", desktopSingboxText("Состояние", "Status")),
            ),
            missingPinnedProfileId = selection.pinnedProfileId?.takeIf { it !in profiles },
            unpinMissingEnabled = access.canSelectAutomatic,
            autoEnabled = access.canSelectAutomatic,
            chainEnabled = access.canEditSubscriptions,
            byeDpiChainEnabled = selection.byeDpiChainEnabled,
            byeDpiChainAvailable = selection.byeDpiChainAvailable,
            byeDpiChainEditable = access.sessionIdle,
            pingAllEnabled = access.canEditSubscriptions && groups.isNotEmpty(),
            addEnabled = access.canImport || access.canEditSubscriptions,
            addSubscriptionEnabled = access.canEditSubscriptions,
            manualLinksEnabled = access.canEditSubscriptions,
            importFileEnabled = access.canImport,
            showAuto = true,
            virtualizeProfiles = true,
            canCancelRefresh = false,
            listTag = DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG,
        ),
        labels = labels,
        actions = desktopSingboxActions(
            inputs, actions, dialogs, groups, profiles, { id ->
                expanded = expanded + (id to !(expanded[id] ?: true))
            }, selection.chainProfileIds.size,
            onBack, onOpenAdvanced, { addMenu = it },
        ),
        extraDialogs = extraDialogs,
    )
}

private fun removeChainProfile(
    id: String,
    access: SingboxSettingsAccess,
    selection: SingboxSubscriptionSelection,
    profiles: Map<String, DesktopSubscriptionProfile>,
) {
    if (access.canEditSubscriptions) {
        if (id in profiles) {
            selection.onChainProfileToggle(id, false)
        } else {
            selection.onRemoveMissingChainProfile(id)
        }
    }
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
    chainSize: Int,
    onBack: () -> Unit,
    onOpenAdvanced: () -> Unit,
    setAddMenu: (Boolean) -> Unit,
): SingboxMainActions {
    val selection = inputs.selection
    val access = inputs.access
    val editor = dialogs.editor
    val canReorder = access.canEditSubscriptions &&
        singboxChainPresentation(
            profiles.values.toList(), { it.id }, selection.selectedSubscriptionProfileId, selection.chainProfileIds,
        ).canReorder
    return SingboxMainActions(
        back = onBack,
        openAdvanced = onOpenAdvanced,
        selectAuto = { if (access.canSelectAutomatic) selection.onSelectAutomatic() },
        selectProfile = { id -> selectDesktopSingboxProfile(id, profiles, groups, access, selection) },
        selectAutoGroup = { id -> if (access.canSelectCached(id)) selection.onSelectAutoGroup(id) },
        setExcludedCountries = { id, countries ->
            if (access.canSelectCached(id)) selection.onSetExcludedCountries(id, countries)
        },
        pinProfile = { id, pin -> pinDesktopSingboxProfile(id, pin, groups, profiles, access, selection) },
        toggleGroup = toggleGroup,
        refreshGroup = { id -> if (access.canEditSubscriptions) actions.subscriptions.onRefreshSubscription(id) },
        pingGroup = { id -> if (access.canEditSubscriptions) actions.subscriptions.onProbe(id) },
        deleteGroup = { id ->
            if (access.canEditSubscriptions && groups.any { it.id == id }) {
                actions.subscriptions.onRemoveSubscription(id)
            }
        },
        cancelRefresh = {},
        cancelPing = actions.subscriptions.onStopProbe,
        refreshAll = { if (access.canEditSubscriptions) actions.subscriptions.onRefreshAllSubscriptions() },
        pingAll = { if (access.canEditSubscriptions) actions.subscriptions.onProbe(null) },
        chainAdd = { id -> addDesktopSingboxChainProfile(id, chainSize, access, selection) },
        byeDpiChainChange = { enabled ->
            if (access.sessionIdle && (!enabled || selection.byeDpiChainAvailable)) {
                selection.onByeDpiChainChange(enabled)
            }
        },
        chainRemove = { id -> removeChainProfile(id, access, selection, profiles) },
        chainMove = { id, delta ->
            if (canReorder && id in selection.chainProfileIds && delta in listOf(-1, 1)) {
                selection.onMoveChainProfile(id, delta)
            }
        },
        showAddMenu = setAddMenu,
        showAddGroup = { show ->
            if (show && access.canEditSubscriptions) {
                editor.editingSource = null
                editor.name = ""
                editor.url = ""
                editor.showDialog = true
            }
        },
        addGroupName = {},
        addGroupUrl = {},
        confirmAddGroup = {},
        showManualLinks = { show ->
            setAddMenu(false)
            showDesktopManualLinks(show, access, dialogs, actions.subscriptions)
        },
        manualInput = {
            if (access.canEditSubscriptions) {
                dialogs.manualInput = it
                actions.subscriptions.onClearManualImportError()
            }
        },
        manualGroupName = { if (access.canEditSubscriptions) dialogs.manualName = it },
        confirmManual = { confirmDesktopManualLinks(access, dialogs, actions.subscriptions) },
        importFile = {
            if (access.canImport) {
                actions.importFile()
                dialogs.profileDialog = true
            }
        },
        confirmInsecure = {},
        menuAction = {
            when (it) {
                "profile" -> dialogs.profileDialog = true
                "status" -> dialogs.statusDialog = true
            }
        },
        groupExtra = { id, action ->
            desktopSingboxGroupAction(id, action, groups, access, actions.subscriptions, dialogs)
        },
    )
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
    chainSize: Int,
    access: SingboxSettingsAccess,
    selection: SingboxSubscriptionSelection,
) {
    if (
        canToggleChainProfile(
            id, selection.selectedSubscriptionProfileId, -1,
            chainSize >= MAX_SINGBOX_CHAIN_PROFILES, access.canEditSubscriptions,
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
) {
    dialogs.manualDialog = show && access.canEditSubscriptions
    if (!show) {
        dialogs.manualInput = ""
        dialogs.manualName = ""
        actions.onClearManualImportError()
    }
}

private fun confirmDesktopManualLinks(
    access: SingboxSettingsAccess,
    dialogs: DesktopSingboxDialogsState,
    actions: SingboxSubscriptionActions,
) {
    if (access.canEditSubscriptions && actions.onImportManualLinks(dialogs.manualName, dialogs.manualInput)) {
        dialogs.manualDialog = false
        dialogs.manualInput = ""
        dialogs.manualName = ""
    }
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
        "edit" -> if (access.canEditSubscriptions) {
            dialogs.editor.editingSource = group
            dialogs.editor.name = group.name
            dialogs.editor.url = group.url
            dialogs.editor.showDialog = true
        }
        "up" -> if (access.canEditSubscriptions) actions.onMoveSubscription(id, -1)
        "down" -> if (access.canEditSubscriptions) actions.onMoveSubscription(id, 1)
        "auto" -> if (access.canEditSubscriptions) actions.onToggleAutoUpdate(id, !group.autoUpdate)
    }
}

@Composable
private fun desktopSingboxGroups(
    groups: List<DesktopSubscriptionGroup>,
    inputs: DesktopSingboxMainInputs,
    expanded: Map<String, Boolean>,
): List<SingboxMainGroup> {
    val state = inputs.subscriptions
    val selection = inputs.selection
    val access = inputs.access
    return groups.map { group ->
        val pending = group.profiles.any { it.id in state.probe.pending }
        val options = mutableListOf(
            SingboxMainMenuAction("details", desktopSingboxText("Сведения", "Details")),
            SingboxMainMenuAction("edit", desktopSingboxText("Изменить", "Edit"), access.canEditSubscriptions),
            SingboxMainMenuAction(
                "up", desktopSingboxText("Переместить вверх", "Move up"),
                access.canEditSubscriptions && group.userOrder > 0,
            ),
            SingboxMainMenuAction(
                "down", desktopSingboxText("Переместить вниз", "Move down"),
                access.canEditSubscriptions && group.userOrder < groups.lastIndex,
            ),
        )
        if (!group.local) {
            options += SingboxMainMenuAction(
                "auto",
                if (group.autoUpdate) {
                    desktopSingboxText("Отключить автообновление", "Disable automatic updates")
                } else {
                    desktopSingboxText("Включить автообновление", "Enable automatic updates")
                },
                access.canEditSubscriptions,
            )
        }
        SingboxMainGroup(
            id = group.id,
            title = group.name,
            status = desktopSubscriptionStatus(group),
            expanded = expanded[group.id] ?: true,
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
            error = group.lastRefreshErrorCode?.let { subscriptionErrorLabel(it) },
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
                    enabled = access.canSelectCached(group.id) && selection.selectedSubscriptionProfileId != profile.id,
                    testTag = DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + group.id + ":" + profile.id,
                )
            },
            extraActions = options,
            pingEnabled = access.canEditSubscriptions && group.profiles.isNotEmpty(),
            refreshEnabled = access.canEditSubscriptions,
            deleteEnabled = access.canEditSubscriptions,
            testTag = DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX + group.id,
            toggleTag = "singbox-group-toggle-${group.id}",
            menuTag = "singbox-group-menu-${group.id}",
        )
    }
}

@Composable
private fun desktopSingboxMainLabels(): SingboxMainLabels {
    val languageTag = LocalDesktopLanguageTag.current
    return SingboxMainLabels(
        title = desktopString("settings_singbox_title"),
        groupSettings = desktopString("settings_title"),
        autoTitle = desktopString("singbox_auto_mode_title"),
        autoDescription = desktopString("singbox_auto_mode_desc"),
        chainTitle = desktopString("singbox_chain_title"),
        chainSummary = desktopString("singbox_chain_summary"),
        chainEmpty = desktopString("singbox_chain_empty"),
        chainAdd = desktopString("singbox_chain_add"),
        chainRemove = desktopString("singbox_chain_remove"),
        ping = desktopString("singbox_group_ping"),
        refresh = desktopString("singbox_group_refresh"),
        delete = desktopString("singbox_group_delete"),
        noProfiles = desktopString("singbox_no_profiles_hint"),
        addSubscription = desktopString("singbox_add_menu_subscription"),
        addManual = desktopString("singbox_add_menu_manual"),
        addFile = desktopString("singbox_add_menu_file"),
        pingAll = desktopString("singbox_ping_all_button"),
        refreshAll = desktopString("singbox_refresh_all_button"),
        cancel = desktopString("singbox_cancel"),
        save = desktopString("singbox_save_button"),
        missingGroupMessage = desktopSingboxText("Источник больше не доступен.", "The source is no longer available."),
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
