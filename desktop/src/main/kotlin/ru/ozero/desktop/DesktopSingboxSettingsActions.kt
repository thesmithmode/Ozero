package ru.ozero.desktop

import java.lang.ref.WeakReference
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.SingboxSubscriptionActions

internal fun singboxTunStatusKey(owner: String?, access: DesktopHomeAccess): String? {
    if (owner != SINGBOX_ENGINE_ID && owner != "byedpi-singbox") return null
    return when (access) {
        DesktopHomeAccess.Confirmed -> "main_status_connected"
        DesktopHomeAccess.Checking -> "main_status_connecting"
        DesktopHomeAccess.Recovering -> "main_status_connecting"
        DesktopHomeAccess.Unconfirmed, DesktopHomeAccess.RecoveryExhausted -> null
        DesktopHomeAccess.Failed -> "main_status_failed"
        else -> null
    }
}

internal fun DesktopAppState.selectImportedSingboxProfile(importedProfile: SingboxDesktopProfile) {
    if (singboxProfileChangeBlocked()) return
    profile = importedProfile
    importedSingboxProfile = WeakReference(importedProfile)
    singboxImportError = null
    profileError = null
    profileSaveError = null
    subscriptionError = null
}

internal fun DesktopAppState.singboxSubscriptionActions() = SingboxSubscriptionActions(
    onImportManualLinks = importManualSingboxLinks,
    onClearManualImportError = { manualImportErrorKey = null },
    onAddSubscription = addSubscription,
    onRestoreSubscription = { preset -> restoreBundledSubscription(preset) },
    onImportCyberportalCatalog = { current, completed -> importCyberportalCatalog(current, completed) },
    onClearAddSubscriptionError = { addSubscriptionError = null },
    onEditSubscription = editSubscription,
    onRefreshSubscription = { id -> refreshSubscription(id, null) },
    onRefreshAllSubscriptions = refreshAllSubscriptions,
    onCancelRefresh = cancelSubscriptionRefresh,
    onRemoveSubscription = removeSubscription,
    onMoveSubscription = moveSubscription,
    onAllowInsecureTlsRetry = allowInsecureTlsRetry,
    onDisableInsecureTls = disableInsecureTls,
    onToggleAutoUpdate = toggleSubscriptionAutoUpdate,
    onProbe = ::startSingboxServerProbe,
    onStopProbe = ::stopSingboxServerProbe,
    onProbeTimeout = ::saveSingboxProbeTimeout,
)

internal fun DesktopAppState.isCurrentSingboxPreview(
    candidate: SingboxDesktopProfile,
    savedPreview: SingboxDesktopProfile?,
): Boolean {
    val active = profile
    return if (active != null) {
        active.desktopSelectionId() == candidate.desktopSelectionId() && active.sourceJson == candidate.sourceJson
    } else {
        savedPreview?.desktopSelectionId() == candidate.desktopSelectionId() &&
            savedPreview?.sourceJson == candidate.sourceJson &&
            runCatching {
                singboxProfileStore.load()?.let { stored ->
                    stored.desktopSelectionId() == candidate.desktopSelectionId() &&
                        stored.sourceJson == candidate.sourceJson
                } == true
            }.getOrDefault(false)
    }
}
