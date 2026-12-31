package ru.ozero.desktop.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal data class SingboxSubscriptionState(
    val subscriptions: List<DesktopSubscriptionGroup> = emptyList(),
    val subscriptionStoreAvailable: Boolean = true,
    val refreshingSubscriptionId: String? = null,
    val subscriptionError: String? = null,
    val addSubscriptionError: String? = null,
    val manualImportError: String? = null,
    val manualImportInProgress: Boolean = false,
    val anotherSessionActive: Boolean = false,
    val profileChoicesBlocked: Boolean = anotherSessionActive,
    val probe: SingboxProbePresentation = SingboxProbePresentation(),
    val tunStatusKey: String? = null,
    val backgroundRefreshError: String? = null,
)

internal data class SingboxProbePresentation(
    val results: Map<String, DesktopServerProbeResult> = emptyMap(),
    val pending: Set<String> = emptySet(),
    val total: Int = 0,
    val running: Boolean = false,
    val cleanupPending: Boolean = false,
    val error: String? = null,
    val timeoutSeconds: Int = 3,
)

internal data class SingboxSubscriptionActions(
    val onImportManualLinks: (String, String) -> Boolean = { _, _ -> false },
    val onCancelManualImport: () -> Boolean = { true },
    val onClearManualImportError: () -> Unit = {},
    val onAddSubscription: (String, String) -> Boolean = { _, _ -> false },
    val onRestoreSubscription: (DesktopSingboxPresetGroup) -> Boolean = { false },
    val onImportCyberportalCatalog: (() -> Boolean, () -> Unit) -> Unit = { _, _ -> },
    val onClearAddSubscriptionError: () -> Unit = {},
    val onEditSubscription: (String, String, String) -> Boolean = { _, _, _ -> false },
    val onRefreshSubscription: (String) -> Unit = {},
    val onRefreshAllSubscriptions: () -> Unit = {},
    val onCancelRefresh: (() -> Unit)? = null,
    val onRemoveSubscription: (String) -> Unit = {},
    val onMoveSubscription: (String, Int) -> Unit = { _, _ -> },
    val onAllowInsecureTlsRetry: (DesktopSubscriptionGroup) -> Unit = {},
    val onDisableInsecureTls: (String) -> Unit = {},
    val onToggleAutoUpdate: (String, Boolean) -> Unit = { _, _ -> },
    val onProbe: (String?) -> Unit = {},
    val onStopProbe: () -> Unit = {},
    val onProbeTimeout: (Int) -> Unit = {},
)

internal data class SingboxSubscriptionSelection(
    val byeDpiChainEnabled: Boolean = false,
    val byeDpiChainAvailable: Boolean = true,
    val onByeDpiChainChange: (Boolean) -> Unit = {},
    val selectedSubscriptionProfileId: String? = null,
    val chainProfileIds: List<String> = emptyList(),
    val onChainProfileToggle: (String, Boolean) -> Unit = { _, _ -> },
    val onMoveChainProfile: (String, Int) -> Unit = { _, _ -> },
    val onRemoveMissingChainProfile: (String, List<String>) -> Unit = { _, _ -> },
    val sortSubscriptionProfilesByName: Boolean = false,
    val onSubscriptionProfileSortChanged: (Boolean) -> Unit = {},
    val onSelectSubscriptionProfile: (DesktopSubscriptionProfile) -> Unit = {},
    val autoGroupId: String? = null,
    val excludedCountriesByGroup: Map<String, Set<String>> = emptyMap(),
    val pinnedProfileId: String? = null,
    val onSelectAutoGroup: (String) -> Unit = {},
    val onSetExcludedCountries: (String, Set<String>, (Boolean) -> Unit) -> Unit = { _, _, done -> done(false) },
    val onPinProfile: (DesktopSubscriptionProfile, Boolean) -> Unit = { _, _ -> },
    val onUnpinMissingProfile: (String) -> Unit = {},
    val automaticSelected: Boolean = false,
    val automaticUnavailable: Boolean = false,
    val onSelectAutomatic: () -> Unit = {},
)

internal data class SingboxSettingsAccess(
    val sessionIdle: Boolean,
    val refreshingId: String?,
    val storeAvailable: Boolean,
    val choicesAvailable: Boolean = sessionIdle,
) {
    val canImport: Boolean get() = sessionIdle && refreshingId == null
    val canSelectAutomatic: Boolean get() = choicesAvailable && storeAvailable
    val canEditChain: Boolean get() = choicesAvailable && storeAvailable && refreshingId == null
    val canEditSubscriptions: Boolean get() = canEditChain
    val canProbe: Boolean get() = canImport && storeAvailable

    fun canSelectCached(groupId: String): Boolean =
        choicesAvailable && storeAvailable && refreshingId != groupId

    companion object {
        fun from(snapshot: SingboxDesktopConnection.Snapshot, state: SingboxSubscriptionState): SingboxSettingsAccess =
            SingboxSettingsAccess(
                !state.anotherSessionActive &&
                    !state.probe.running &&
                    !state.probe.cleanupPending &&
                    snapshot.state == DesktopVpnController.State.STOPPED &&
                    !snapshot.operationPending &&
                    !snapshot.disconnecting,
                state.refreshingSubscriptionId,
                state.subscriptionStoreAvailable,
                choicesAvailable(snapshot, state),
            )
    }
}

private fun choicesAvailable(snapshot: SingboxDesktopConnection.Snapshot, state: SingboxSubscriptionState): Boolean =
    !state.profileChoicesBlocked &&
        !state.probe.running &&
        !state.probe.cleanupPending &&
        snapshot.state in setOf(
            DesktopVpnController.State.STOPPED, DesktopVpnController.State.ACTIVE_UNVERIFIED,
            DesktopVpnController.State.VERIFIED,
        ) &&
        !snapshot.operationPending &&
        !snapshot.disconnecting

internal fun canToggleChainProfile(
    profileId: String,
    selectedProfileId: String?,
    chainOrder: Int,
    chainFull: Boolean,
    enabled: Boolean,
): Boolean = enabled && selectedProfileId != null && profileId != selectedProfileId && (chainOrder >= 0 || !chainFull)

internal class DesktopSingboxDialogsState {
    val editor = SubscriptionEditor()
    var manualDialog by mutableStateOf(false)
    var manualName by mutableStateOf("")
    var manualInput by mutableStateOf("")
    var manualSavePending by mutableStateOf(false)
    var detailsId by mutableStateOf<String?>(null)
    var profileDialog by mutableStateOf(false)
    var statusDialog by mutableStateOf(false)
}

internal data class SingboxNavigationActions(
    val onAdvancedBack: () -> Unit = {},
    val onBack: () -> Unit = {},
    val onOpenAdvanced: () -> Unit = {},
)

internal data class SingboxDnsSelection(
    val presetId: String = "cf",
    val onPresetSelected: (String) -> Unit = {},
)
