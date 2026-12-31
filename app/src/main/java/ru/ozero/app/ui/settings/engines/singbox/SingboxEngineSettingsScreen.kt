package ru.ozero.app.ui.settings.engines.singbox

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import java.io.FileNotFoundException
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.SingboxMainActions
import ru.ozero.app.ui.settings.engines.SingboxMainChainEntry
import ru.ozero.app.ui.settings.engines.SingboxMainGroup
import ru.ozero.app.ui.settings.engines.SingboxMainLabels
import ru.ozero.app.ui.settings.engines.SingboxMainProfile
import ru.ozero.app.ui.settings.engines.SingboxMainScreen
import ru.ozero.app.ui.settings.engines.SingboxMainState
import ru.ozero.app.ui.settings.engines.singboxChainPresentation
import ru.ozero.app.ui.settings.engines.singboxChainLabels
import ru.ozero.app.ui.settings.engines.singboxCurrentServer
import ru.ozero.app.ui.settings.engines.singboxLatencyText
import ru.ozero.app.ui.settings.engines.toSingboxProfileDisplay
import ru.ozero.app.util.InputTooLargeException
import ru.ozero.app.util.readTextBounded
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SingboxEngineSettingsScreen(
    onBack: () -> Unit,
    onOpenAdvanced: () -> Unit = {},
    viewModel: SingboxEngineSettingsViewModel = hiltViewModel(),
    chainViewModel: ByeDpiChainViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val byeDpiChain by chainViewModel.state.collectAsStateWithLifecycle()
    val importFile = rememberSingboxFileImporter(viewModel)

    val mainState = singboxMainState(state).copy(
        byeDpiChainEnabled = byeDpiChain.enabled,
        byeDpiChainAvailable = byeDpiChain.available,
        byeDpiChainEditable = byeDpiChain.idle,
    )
    val labels = singboxMainLabels()
    val countryScope = rememberCoroutineScope()
    SingboxMainScreen(
        state = mainState,
        labels = labels,
        actions = singboxMainActions(
            state, viewModel, chainViewModel, onBack, onOpenAdvanced, importFile, countryScope,
        ),
    )
}

@Composable
private fun rememberSingboxFileImporter(viewModel: SingboxEngineSettingsViewModel): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var importJob by remember { mutableStateOf<Job?>(null) }
    var fileError by remember { mutableStateOf<Int?>(null) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importJob?.cancel()
        fileError = null
        val dialogGeneration = viewModel.manualImport.fileDialogGeneration()
        importJob = scope.launch {
            try {
                val (text, fileName) = runInterruptible(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    val contents = resolver.openInputStream(uri)?.use {
                        it.readTextBounded(MAX_SINGBOX_IMPORT_BYTES)
                    } ?: throw FileNotFoundException()
                    contents to resolver.importDisplayName(uri)
                }
                viewModel.onImportFromFile(text, fileName, dialogGeneration)
            } catch (_: InputTooLargeException) {
                if (isActive) fileError = R.string.singbox_file_import_too_large
            } catch (_: IOException) {
                if (isActive) fileError = R.string.singbox_file_import_failed
            } catch (_: SecurityException) {
                if (isActive) fileError = R.string.singbox_file_import_failed
            } catch (_: SQLiteException) {
                if (isActive) fileError = R.string.singbox_file_import_failed
            }
        }
    }

    fileError?.let { message ->
        AlertDialog(
            onDismissRequest = { fileError = null },
            text = { Text(stringResource(message)) },
            confirmButton = {
                TextButton(onClick = { fileError = null }) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }

    return {
        launchSingboxDocumentPicker({ filePickerLauncher.launch(it) }) {
            fileError = R.string.singbox_file_import_failed
        }
    }
}

private fun launchSingboxDocumentPicker(launch: (Array<String>) -> Unit, onUnavailable: () -> Unit) {
    try {
        launch(arrayOf("text/*", "application/octet-stream"))
    } catch (_: ActivityNotFoundException) {
        onUnavailable()
    } catch (_: SecurityException) {
        onUnavailable()
    }
}

private fun singboxMainActions(
    state: SingboxSettingsUiState,
    viewModel: SingboxEngineSettingsViewModel,
    chainViewModel: ByeDpiChainViewModel,
    onBack: () -> Unit,
    onOpenAdvanced: () -> Unit,
    importFile: () -> Unit,
    countryScope: kotlinx.coroutines.CoroutineScope,
): SingboxMainActions {
    return SingboxMainActions(
        back = onBack,
        openAdvanced = onOpenAdvanced,
        selectAuto = { viewModel.onSetAutoSelect(true) },
        selectProfile = { id ->
            state.groupProfiles.values.asSequence().flatten()
                .firstOrNull { it.id.toString() == id }?.let(viewModel::onProfileSelect)
        },
        selectAutoGroup = { viewModel.onSelectAutoGroup(it.toLong()) },
        setExcludedCountries = { group, countries, done ->
            val result = viewModel.onSetExcludedCountries(group.toLong(), countries)
            countryScope.launch {
                val saved = try {
                    result.await()
                } catch (cancelled: CancellationException) {
                    if (isActive) done(false)
                    throw cancelled
                }
                done(saved)
            }
        },
        pinProfile = { id, pinned ->
            val profileId = id.toLong()
            if (pinned) {
                state.groupProfiles.values.asSequence().flatten()
                    .firstOrNull { it.id == profileId }?.let(viewModel::onPinProfile)
            } else {
                viewModel.onUnpinProfile(profileId)
            }
        },
        toggleGroup = { viewModel.onGroupExpand(it.toLong()) },
        refreshGroup = { viewModel.onRefresh(it.toLong()) },
        pingGroup = { viewModel.onPing(it.toLong()) },
        deleteGroup = { id -> state.groups.firstOrNull { it.id.toString() == id }?.let(viewModel::onDeleteGroup) },
        cancelRefresh = { viewModel.onCancel(refresh = true) },
        cancelPing = { viewModel.onCancel(ping = true) },
        refreshAll = { viewModel.onRefresh() },
        pingAll = { viewModel.onPing() },
        chainAdd = { id ->
            state.allProfiles.firstOrNull { it.id.toString() == id }?.let(viewModel::onChainProfileAdd)
        },
        chainRemove = { viewModel.onChainProfileRemove(it.toLong()) },
        chainMove = { id, delta -> viewModel.onChainProfileMove(id.toLong(), delta) },
        byeDpiChainChange = chainViewModel::setEnabled,
        showAddMenu = viewModel::onShowAddMenu,
        showAddGroup = viewModel::onAddGroupDialog,
        addGroupName = { viewModel.onAddGroupFieldChanged(name = it) },
        addGroupUrl = { viewModel.onAddGroupFieldChanged(url = it) },
        confirmAddGroup = viewModel::onAddGroupConfirm,
        showManualLinks = viewModel::onShowAddManualLinksDialog,
        manualInput = { viewModel.onManualLinksFieldChanged(input = it) },
        manualGroupName = { viewModel.onManualLinksFieldChanged(groupName = it) },
        confirmManual = { viewModel.onConfirmManualLinks() },
        importFile = importFile,
        confirmInsecure = viewModel::onConfirmInsecureRefresh,
    )
}

@Composable
private fun singboxMainState(state: SingboxSettingsUiState): SingboxMainState {
    val profiles = state.allProfiles.associateByTo(mutableMapOf()) { it.id }
    state.pinnedProfileId?.let { profiles.remove(it) }
    state.pinnedProfile?.let { profiles[it.id] = it }
    val chainPresentation = singboxChainPresentation(
        state.allProfiles, { it.id }, state.selectedProfileId, state.chainProfileIds,
    ).withEligibleAndroidAdditions()
    return SingboxMainState(
        groups = singboxMainGroups(state),
        autoSelected = state.isAutoSelectMode && state.autoGroupId == null,
        currentServer = if (state.isAutoSelectMode) {
            null
        } else {
            state.selectedProfileId?.let(profiles::get)?.let {
                singboxCurrentServer(it.name, stringResource(R.string.singbox_current_server, "%s"))
            }
        },
        chain = chainPresentation.chain.mapIndexed { index, item ->
            val (name, step) = singboxChainLabels(
                item.profile?.name, state.unavailableChainNames[item.id], item.id.toString(),
                stringResource(R.string.singbox_chain_step, index + 1),
            )
            SingboxMainChainEntry(
                item.id.toString(), name, step,
                enabled = chainPresentation.canReorder,
                removeEnabled = true,
                testTagPrefix = "android-singbox-chain-${item.id}-",
            )
        },
        chainAddable = chainPresentation.addable.map { SingboxMainChainEntry(it.id.toString(), it.name) },
        showChain = state.allProfiles.isNotEmpty() || chainPresentation.chain.isNotEmpty(),
        pinging = state.isPinging.isNotEmpty(),
        refreshing = state.isRefreshing.isNotEmpty(),
        canRefreshAll = state.groups.any(SubscriptionGroup::hasRefreshSource),
        showAddMenu = state.showAddMenu, showAddGroup = state.showAddGroupDialog,
        addGroupName = state.addGroupName, addGroupUrl = state.addGroupUrl,
        addGroupConfirmEnabled = !state.savingAddGroup,
        addGroupError = state.addGroupError?.let {
            stringResource(
                when (it) {
                    "invalid_url" -> R.string.singbox_refresh_error_invalid_url
                    "network" -> R.string.singbox_refresh_error_network
                    "storage" -> R.string.singbox_manual_links_error_storage
                    else -> R.string.singbox_add_error_empty_fields
                },
            )
        },
        showManualLinks = state.showAddManualLinksDialog, manualInput = state.manualLinksInput,
        manualGroupName = state.manualLinksGroupName,
        manualError = state.manualLinksError?.let {
            stringResource(
                when (it) {
                    "empty" -> R.string.singbox_manual_links_error_empty
                    "unsupported" -> R.string.singbox_manual_links_error_unsupported
                    "storage" -> R.string.singbox_manual_links_error_storage
                    else -> R.string.singbox_manual_links_error_parse
                },
            )
        },
        savingManual = state.savingManualLinks, showInsecureConfirmation = state.pendingInsecureRefreshGroupId != null,
        virtualizeProfiles = true,
    )
}

@Composable
private fun singboxMainGroups(state: SingboxSettingsUiState): List<SingboxMainGroup> {
    return state.groups.map { group ->
        val error = state.groupRefreshErrors[group.id] ?: group.lastRefreshErrorCode
        SingboxMainGroup(
            id = group.id.toString(), title = group.name, status = subscriptionGroupStatusText(group),
            menuTag = "singbox-group-menu-${group.id}",
            expanded = state.expandedGroupId == group.id, failed = group.lastRefreshErrorCode != null,
            refreshing = group.id in state.isRefreshing, pinging = group.id in state.isPinging,
            hasRefreshSource = group.hasRefreshSource,
            countryCodes = ru.ozero.singboxfmt.singboxCountryChoices(
                (state.groupProfiles[group.id] ?: emptyList()).map { it.name },
                state.excludedCountriesByGroup[group.id].orEmpty(),
            ),
            excludedCountries = state.excludedCountriesByGroup[group.id].orEmpty(),
            autoSelected = state.isAutoSelectMode && state.autoGroupId == group.id,
            error = error?.let { stringResource(R.string.singbox_refresh_error, singboxRefreshErrorText(it)) },
            profiles = singboxGroupProfiles(state, group),
        )
    }
}

@Composable
private fun singboxGroupProfiles(state: SingboxSettingsUiState, group: SubscriptionGroup): List<SingboxMainProfile> {
    return (state.groupProfiles[group.id] ?: emptyList()).map { profile ->
        val display = profile.name.toSingboxProfileDisplay()
        val status = when {
            profile.latencyMs >= 0 -> singboxLatencyText(profile.latencyMs.toLong())
            profile.latencyMs == SingboxProbeService.LATENCY_FAILED ->
                singboxProbeErrorText(profile.probeError)
            else -> stringResource(R.string.singbox_latency_untested)
        }
        SingboxMainProfile(
            profile.id.toString(), display.title, display.subtitle,
            selected = profile.id == state.selectedProfileId &&
                (profile.id != state.pinnedProfileId || profile.id == state.pinnedProfile?.id),
            pinned = profile.id == state.pinnedProfile?.id,
            testing = profile.id in state.testingProfileIds,
            pending = profile.id in state.pendingProfileIds,
            status = status, latencyMs = profile.latencyMs.takeIf { it >= 0 }?.toLong(),
            probeFailed = profile.latencyMs == SingboxProbeService.LATENCY_FAILED,
        )
    }
}

@Composable
private fun singboxMainLabels(): SingboxMainLabels {
    val context = LocalContext.current
    return SingboxMainLabels(
        title = stringResource(R.string.settings_singbox_title),
        groupSettings = stringResource(R.string.settings_title),
        autoTitle = stringResource(R.string.singbox_auto_mode_title),
        chainTitle = stringResource(R.string.singbox_chain_title),
        chainSummary = stringResource(R.string.singbox_chain_summary),
        chainEmpty = stringResource(R.string.singbox_chain_empty),
        chainAdd = stringResource(R.string.singbox_chain_add),
        chainRemove = stringResource(R.string.singbox_chain_remove),
        ping = stringResource(R.string.singbox_group_ping),
        refresh = stringResource(R.string.singbox_group_refresh),
        delete = stringResource(R.string.singbox_group_delete),
        noProfiles = stringResource(R.string.singbox_no_profiles_hint),
        addMenu = stringResource(R.string.saved_strategy_add_button),
        addSubscription = stringResource(R.string.singbox_add_menu_subscription),
        addManual = stringResource(R.string.singbox_add_menu_manual),
        addFile = stringResource(R.string.singbox_add_menu_file),
        pingAll = stringResource(R.string.singbox_ping_all_button),
        refreshAll = stringResource(R.string.singbox_refresh_all_button),
        cancel = stringResource(R.string.singbox_cancel),
        save = stringResource(R.string.singbox_save_button),
        deleteTitle = stringResource(R.string.singbox_group_delete_confirm_title),
        deleteMessage = { context.getString(R.string.singbox_group_delete_confirm_message, it) },
        insecureTitle = stringResource(R.string.singbox_insecure_retry_title),
        insecureMessage = stringResource(R.string.singbox_insecure_retry_message),
        insecureConfirm = stringResource(R.string.singbox_insecure_retry_confirm),
        probeTitle = stringResource(R.string.singbox_probe_all_privacy_title),
        probeMessage = stringResource(R.string.singbox_probe_all_privacy_message),
        probeConfirm = stringResource(R.string.singbox_probe_all_privacy_confirm),
        addGroupTitle = stringResource(R.string.singbox_add_group_title),
        addGroupConfirm = stringResource(R.string.singbox_add_group_button),
        groupName = stringResource(R.string.singbox_group_name_hint),
        groupUrl = stringResource(R.string.singbox_group_url_hint),
        groupNamePlaceholder = stringResource(R.string.singbox_group_name_auto_hint),
        manualName = stringResource(R.string.singbox_manual_links_name_hint),
        groupAuto = stringResource(R.string.engine_chip_auto),
        excluded = stringResource(R.string.singbox_exclude_countries),
        pin = stringResource(R.string.saved_strategy_pin),
        unpin = stringResource(R.string.saved_strategy_unpin),
    )
}

@Composable
private fun subscriptionGroupStatusText(group: SubscriptionGroup): String {
    val updated = group.lastUpdated.takeIf { it > 0L }?.let { timestamp ->
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timestamp))
    }
    val refreshErrorCode = group.lastRefreshErrorCode
    return when {
        refreshErrorCode != null && updated != null -> stringResource(
            R.string.singbox_group_status_error_after_update,
            updated,
            group.lastServerCount,
            singboxRefreshErrorText(refreshErrorCode),
        )
        refreshErrorCode != null -> stringResource(
            R.string.singbox_group_status_error,
            singboxRefreshErrorText(refreshErrorCode),
        )
        updated != null -> stringResource(R.string.singbox_group_status_updated, updated, group.lastServerCount)
        else -> stringResource(R.string.singbox_group_status_never)
    }
}

@Composable
private fun singboxRefreshErrorText(errorCode: String): String = when (errorCode) {
    SubscriptionRefreshErrorCode.TLS_CERTIFICATE -> stringResource(R.string.singbox_refresh_error_tls_certificate)
    SubscriptionRefreshErrorCode.DNS -> stringResource(R.string.singbox_refresh_error_dns)
    SubscriptionRefreshErrorCode.TIMEOUT -> stringResource(R.string.singbox_refresh_error_timeout)
    SubscriptionRefreshErrorCode.HTTP -> stringResource(R.string.singbox_refresh_error_http)
    SubscriptionRefreshErrorCode.NO_PROFILES -> stringResource(R.string.singbox_refresh_error_no_profiles)
    SubscriptionRefreshErrorCode.BODY_TOO_LARGE -> stringResource(R.string.singbox_refresh_error_body_too_large)
    SubscriptionRefreshErrorCode.INVALID_URL -> stringResource(R.string.singbox_refresh_error_invalid_url)
    SubscriptionRefreshErrorCode.NETWORK -> stringResource(R.string.singbox_refresh_error_network)
    else -> stringResource(R.string.singbox_refresh_error_unknown)
}

@Composable
internal fun singboxProbeErrorText(probeError: String?): String =
    when (probeError) {
        SingboxProbeService.PROBE_ERROR_UNSUPPORTED -> stringResource(R.string.singbox_latency_unsupported)
        SingboxProbeService.PROBE_ERROR_TIMEOUT -> stringResource(R.string.singbox_latency_timeout)
        SingboxProbeService.PROBE_ERROR_RUNTIME_BUSY -> stringResource(R.string.singbox_latency_runtime_busy)
        SingboxProbeService.PROBE_ERROR_TLS -> stringResource(R.string.singbox_latency_tls)
        SingboxProbeService.PROBE_ERROR_FAILED -> stringResource(R.string.singbox_latency_failed)
        else -> stringResource(R.string.singbox_latency_failed)
    }

private fun ContentResolver.importDisplayName(uri: Uri): String? {
    // Document IDs are opaque. A missing metadata column must not discard a readable file.
    val label = try {
        query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        null
    }
    return label?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')
}

private const val MAX_SINGBOX_IMPORT_BYTES = 2 * 1024 * 1024
