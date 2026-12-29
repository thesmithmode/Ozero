package ru.ozero.desktop

import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopFptnSniSettings
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.settings.applyWindowsBackupRegistration
import ru.ozero.desktop.settings.canJournalXdgRegistration
import ru.ozero.desktop.settings.checkPlatform
import ru.ozero.desktop.settings.enableVerified
import ru.ozero.desktop.settings.prepareWindowsBackupRegistration
import ru.ozero.desktop.settings.restoreWindowsBackupRegistration
import ru.ozero.desktop.settings.restoreXdgBackupSnapshot
import ru.ozero.desktop.settings.snapshotXdgRegistration
import ru.ozero.desktop.settings.syncXdgBackupRegistration

private class NoSelectedBackupCategories : Exception()

// A regular class: archive payloads, token material and parsed profiles must not appear in toString.
internal class PreparedDesktopRestore(
    val backup: DesktopBackupData,
    val preferences: DesktopUserPreferences,
    val localProfile: SingboxDesktopProfile?,
    val activeProfile: SingboxDesktopProfile?,
    val masque: DesktopMasqueSettings,
    val token: FptnDesktopToken?,
) {
    var loginNotice: String? = null

    fun summary(requested: Set<BackupCategory>): DesktopMessageParts {
        val missingGfVpn = BackupCategory.GFVPN in backup.categories && backup.gfVpnSettings == null
        val fullSelection = requested == BackupCategory.standard || requested.size == BackupCategory.entries.size
        if (fullSelection && !missingGfVpn && backup.categories.containsAll(requested)) {
            return DesktopMessageParts(listOf(DesktopMessagePart("desktop_backup_restored")))
        }
        val applied = BackupCategory.entries.filter {
            it in backup.categories && (it != BackupCategory.GFVPN || !missingGfVpn)
        }.map { category ->
            when {
                category != BackupCategory.CORE || backup.containsSubscriptionSection -> category.labelKey()
                backup.containsFptnTokenSection -> "desktop_backup_core_fptn"
                else -> "desktop_backup_core_legacy"
            }
        }
        val absent = BackupCategory.entries.filter { it in requested && it !in backup.categories }
        val parts = buildList {
            if (applied.isNotEmpty()) add(DesktopMessagePart("desktop_backup_applied", labels = applied))
            if (missingGfVpn) add(DesktopMessagePart("desktop_backup_missing_gfvpn"))
            if (absent.isNotEmpty()) {
                add(DesktopMessagePart("desktop_backup_absent", labels = absent.map { it.labelKey() }))
            }
        }
        return DesktopMessageParts(parts)
    }
}

private fun BackupCategory.labelKey() = "desktop_backup_category_" + name.lowercase()

internal fun desktopRestoreErrorKey(failure: Throwable): String = when (failure) {
    is NoSelectedBackupCategories -> "desktop_backup_none_selected"
    is DesktopBackupStoreWriteException -> "desktop_backup_write_failed"
    is DesktopBackupRollbackException -> "desktop_backup_rollback_failed"
    else -> "desktop_backup_restore_failed"
}

private class RestoredSingbox(val local: SingboxDesktopProfile?, val active: SingboxDesktopProfile?)

private fun DesktopBackupData.singboxSelection(): RestoredSingbox {
    if (preferences.singboxAutoSelect) return RestoredSingbox(null, null)
    val explicit = localSingboxProfileJson?.let { SingboxDesktopProfile.parse(it) }
    val candidate = explicit ?: singboxProfileJson?.let { SingboxDesktopProfile.parse(it) }
    val selectedLocal = candidate?.takeIf {
        preferences.isLocalSingboxSelection() && preferences.singboxSelectionId == it.desktopSelectionId()
    }
    val local = if (preferences.lastEngineId != SINGBOX_ENGINE_ID) explicit ?: selectedLocal else selectedLocal
    val subscriptionId = preferences.selectedSingboxSubscriptionId()
    val selectedSubscription = if (subscriptionId != null) {
        subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }
            .firstOrNull { it.id == subscriptionId }?.let { SingboxDesktopProfile.parse(it.profileJson) }
    } else {
        null
    }
    return RestoredSingbox(local, selectedLocal ?: selectedSubscription)
}

private fun DesktopUserPreferences.warpSlotId(): String? =
    selectedServerId?.takeIf { lastEngineId == WARP_ENGINE_ID && it.startsWith(WARP_PROFILE_ID_PREFIX) }
        ?.removePrefix(WARP_PROFILE_ID_PREFIX)

private fun DesktopAppState.restoredPreferences(
    backup: DesktopBackupData,
    selectedSingbox: SingboxDesktopProfile?,
    token: FptnDesktopToken?,
    onboardingImport: Boolean,
): DesktopUserPreferences {
    val source = backup.preferences
    val selected = when (source.lastEngineId) {
        WARP_ENGINE_ID -> backup.warpProfiles.any { it.id == source.warpSlotId() }
        GFVPN_ENGINE_ID -> desktopGfVpnServers.any { it.id == source.selectedServerId }
        SINGBOX_ENGINE_ID -> source.singboxAutoSelect || selectedSingbox != null
        else -> true
    }
    return source.copy(
        autoConnect = !onboardingImport && source.autoConnect,
        urNetworkTermsAccepted = !onboardingImport && source.urNetworkTermsAccepted,
        selectedServerId = source.selectedServerId.takeIf { selected },
        singboxSelectionId = source.singboxSelectionId.takeIf {
            source.singboxAutoSelect ||
                selectedSingbox != null ||
                (
                    source.singboxPinnedProfileId != null &&
                        source.singboxPinnedProfileId == source.selectedSingboxSubscriptionId()
                    )
        },
        fptnSniDomain = if (backup.containsFptnTokenSection) source.fptnSniDomain else userPreferences.fptnSniDomain,
        fptnBypassMethod = if (backup.containsFptnTokenSection) {
            source.fptnBypassMethod
        } else {
            userPreferences.fptnBypassMethod
        },
        fptnReconnectOnNetworkChange = if (backup.containsFptnTokenSection) {
            source.fptnReconnectOnNetworkChange
        } else {
            userPreferences.fptnReconnectOnNetworkChange
        },
        fptnReconnectOnIpChange = if (backup.containsFptnTokenSection) {
            source.fptnReconnectOnIpChange
        } else {
            userPreferences.fptnReconnectOnIpChange
        },
        fptnMaxReconnectAttempts = if (backup.containsFptnTokenSection) {
            source.fptnMaxReconnectAttempts
        } else {
            userPreferences.fptnMaxReconnectAttempts
        },
        fptnReconnectPauseSeconds = if (backup.containsFptnTokenSection) {
            source.fptnReconnectPauseSeconds
        } else {
            userPreferences.fptnReconnectPauseSeconds
        },
        fptnResetServerOnDisconnect = if (backup.containsFptnTokenSection) {
            source.fptnResetServerOnDisconnect
        } else {
            userPreferences.fptnResetServerOnDisconnect
        },
        fptnServerId = if (backup.containsFptnTokenSection) {
            FptnDesktopServerSelection.pinnedId(source.fptnServerId, token?.servers.orEmpty())
        } else {
            userPreferences.fptnServerId
        },
    )
}

private fun restoreToken(raw: String): FptnDesktopToken =
    when (val parsed = FptnDesktopTokenParser.parse(raw)) {
        is FptnTokenParseResult.Parsed -> parsed.token
        FptnTokenParseResult.InvalidToken, FptnTokenParseResult.UnsupportedScheme ->
            throw IllegalArgumentException("Backup FPTN token is invalid")
    }

internal fun DesktopAppState.restoreDesktopBackup(
    archive: DesktopBackupData,
    requested: Set<BackupCategory>,
    onboardingImport: Boolean,
    login: DesktopAutoStartManager = autoStartManager,
): PreparedDesktopRestore {
    val categories = archive.categories.intersect(requested)
    if (categories.isEmpty()) throw NoSelectedBackupCategories()
    val backup = archive.copy(categories = categories).selectedData()
    // Validate platform-specific rules before, not after, writing any section.
    if (BackupCategory.BYEDPI in categories) backup.byeDpiSettings.persistedJson()
    backup.routingConfig?.let(routingEditor::checkPlatform)
    val singbox = backup.singboxSelection()
    val token = backup.fptnToken?.let(::restoreToken)
    val masque = DesktopMasqueSettings(
        profile = backup.masqueProfileJson?.let { MasqueProfile.parse(it) },
        transport = MasqueTransport.valueOf(backup.masqueTransport),
    )
    val prepared = PreparedDesktopRestore(
        backup,
        restoredPreferences(backup, singbox.active, token, onboardingImport),
        singbox.local,
        singbox.active,
        masque,
        token,
    )
    routingBackupBoundary.restore { persistDesktopRestore(prepared, onboardingImport, login) }
    return prepared
}

private fun DesktopAppState.persistDesktopRestore(
    restored: PreparedDesktopRestore,
    onboardingImport: Boolean,
    login: DesktopAutoStartManager,
) {
    val backup = restored.backup
    DesktopBackupStoreTransaction.runDurable {
        backup.gfVpnSettings?.let { updated ->
            replace(DesktopBackupStoreKey.GFVPN, gfVpnSettingsStore::snapshot, gfVpnSettingsStore::restoreSnapshot) {
                gfVpnSettingsStore.save(updated)
            }
        }
        if (BackupCategory.CORE in backup.categories) {
            backup.routingConfig?.let { routing ->
                replace(
                    DesktopBackupStoreKey.ROUTING, routingPolicyStore::snapshot, routingPolicyStore::restoreSnapshot,
                ) {
                    routingPolicyStore.saveConfig(routing)
                }
            }
            replace(DesktopBackupStoreKey.WARP, warpProfileStore::snapshot, warpProfileStore::restore) {
                warpProfileStore.save(backup.warpProfiles)
            }
            if (backup.containsSubscriptionSection) {
                replace(DesktopBackupStoreKey.SUBSCRIPTIONS, subscriptionStore::snapshot, subscriptionStore::restore) {
                    subscriptionStore.saveForRestore(backup.subscriptionGroups)
                }
            }
            replace(DesktopBackupStoreKey.SINGBOX, singboxProfileStore::snapshot, singboxProfileStore::restore) {
                singboxProfileStore.save(restored.localProfile)
            }
        }
        if (BackupCategory.MASQUE in backup.categories) {
            replace(DesktopBackupStoreKey.MASQUE, masqueProfileStore::snapshot, masqueProfileStore::restore) {
                masqueProfileStore.save(restored.masque)
            }
        }
        if (BackupCategory.CORE in backup.categories) {
            if (backup.containsFptnTokenSection) {
                replace(DesktopBackupStoreKey.FPTN, fptnTokenStore::snapshot, fptnTokenStore::restore) {
                    if (backup.fptnToken == null) {
                        fptnTokenStore.clear()
                    } else {
                        fptnTokenStore.save(backup.fptnToken)
                    }
                }
            }
            replace(DesktopBackupStoreKey.PREFERENCES, preferencesStore::snapshot, preferencesStore::restoreSnapshot) {
                preferencesStore.save(restored.preferences, onboardingPending = onboardingImport)
            }
        }
        if (BackupCategory.BYEDPI in backup.categories) {
            replace(DesktopBackupStoreKey.BYEDPI, byeDpiSettingsStore::snapshot, byeDpiSettingsStore::restore) {
                byeDpiSettingsStore.save(backup.byeDpiSettings)
            }
        }
        // Finish all archive writes before changing the OS. Native registration is a single registry
        // operation or an atomic XDG file replacement; if it fails, roll the stores back together.
        if (!onboardingImport && BackupCategory.CORE in backup.categories) {
            if (login.isWindows()) {
                val enabled = restored.preferences.autoConnect
                val snapshot = login.prepareWindowsBackupRegistration(enabled)
                if (snapshot != null) {
                    replace(
                        DesktopBackupStoreKey.LOGIN_WINDOWS,
                        { snapshot },
                        login::restoreWindowsBackupRegistration,
                    ) {
                        login.applyWindowsBackupRegistration(snapshot)
                    }
                } else if (enabled) {
                    restored.loginNotice = login.availabilityError()
                }
            } else if (login.canJournalXdgRegistration(restored.preferences.autoConnect)) {
                replace(
                    DesktopBackupStoreKey.LOGIN_XDG, login::snapshotXdgRegistration, login::restoreXdgBackupSnapshot,
                ) {
                    restored.loginNotice = login.restoreRegistration(restored.preferences.autoConnect)
                    login.syncXdgBackupRegistration()
                }
            } else {
                restored.loginNotice = login.restoreRegistration(restored.preferences.autoConnect)
            }
        }
    }
}

private fun DesktopAutoStartManager.restoreRegistration(enabled: Boolean): String? {
    // A packaged launcher is needed to create a registration, not to remove an existing one.
    if (enabled) {
        availabilityError()?.let { return it }
        if (!isRegisteredForCurrentLauncher()) enableVerified()
    } else if (isEnabled()) {
        disable()
    }
    return null
}

private fun DesktopAppState.applyCoreRestore(restored: PreparedDesktopRestore) {
    val backup = restored.backup
    val preferences = restored.preferences
    backup.routingConfig?.let(routingEditor::displayRestoredConfig)
    warpProfiles = backup.warpProfiles
    warpProfileStoreAvailable = true
    warpProfileError = null
    singboxImportError = null
    if (backup.containsSubscriptionSection) {
        subscriptionGroups = backup.subscriptionGroups
        subscriptionStoreAvailable = true
        subscriptionError = null
    }
    val editor = DesktopFptnSniSettings.restoredEditorState(preferences)
    fptnSni = editor.saved
    fptnSniDraft = editor.draft
    fptnSniError = editor.error
    if (backup.containsFptnTokenSection) {
        fptnRawToken = backup.fptnToken
        fptnToken = restored.token
        selectedFptnServer = FptnDesktopServerSelection.resolve(
            preferences.fptnServerId,
            restored.token?.servers.orEmpty(),
        ).server
        fptnImportError = null
        fptnConnectionError = null
        fptnServerPreferenceError = null
    }
    userPreferences = preferences
    if (!preferences.autoConnect) autoConnectStartupHandled = true
    setLoginNotice(restored.loginNotice)
    persistedLocalSingboxProfile = restored.localProfile
    profile = restored.activeProfile
    profileError = null
    profileSaveError = null
    // Candidate IDs were validated against the restored catalog before the first store write.
    selectedDesktopServerId = preferences.selectedServerId.takeIf { preferences.lastEngineId == GFVPN_ENGINE_ID }
    preferredWarpProfileId = preferences.warpSlotId() ?: backup.warpProfiles.firstOrNull()?.id
}

internal fun DesktopAppState.applyDesktopRestore(restored: PreparedDesktopRestore) {
    val backup = restored.backup
    backup.gfVpnSettings?.let { updated ->
        gfVpnSettings = updated
        gfVpnLatencies = emptyMap()
        gfVpnError = null
        gfVpnMessage = null
    }
    if (BackupCategory.CORE in backup.categories) applyCoreRestore(restored)
    if (BackupCategory.MASQUE in backup.categories) {
        masqueSettings = restored.masque
        masqueError = null
    }
    if (BackupCategory.BYEDPI in backup.categories) {
        byeDpiSettings = backup.byeDpiSettings
        byeDpiSettingsError = null
    }
}
