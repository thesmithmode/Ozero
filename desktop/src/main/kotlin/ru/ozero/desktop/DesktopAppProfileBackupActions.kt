package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Arrays
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopFptnSniSettings
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.settings.editDesktopWarpProfile
import ru.ozero.desktop.settings.nextDesktopWarpProfileSlotName
import ru.ozero.enginewarp.WarpEditDraft

internal val DesktopAppState.saveDesktopServerSelection get() = {
    val selectedId = selectedDesktopServerId
    if (selectedId != null && desktopGfVpnServers.any { it.id == selectedId }) {
        val updatedPreferences = userPreferences.copy(
            lastEngineId = GFVPN_ENGINE_ID,
            selectedServerId = selectedId,
        )
        try {
            preferencesStore.save(updatedPreferences)
            userPreferences = updatedPreferences
            desktopServerSelectionError = null
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Desktop", "Save gfVPN server selection", failure)
            desktopServerSelectionError = "Не удалось сохранить выбор сервера в настройках ПК."
        }
    }
}

internal val DesktopAppState.clearDesktopServerSelection get() = {
    val updatedPreferences = userPreferences.copy(
        lastEngineId = GFVPN_ENGINE_ID,
        selectedServerId = null,
    )
    try {
        preferencesStore.save(updatedPreferences)
        userPreferences = updatedPreferences
        selectedDesktopServerId = null
        desktopServerSelectionError = null
    } catch (failure: Exception) {
        DesktopApplicationExceptionLogging.recordCaught("Desktop", "Clear gfVPN server selection", failure)
        desktopServerSelectionError = "Не удалось очистить выбор сервера в настройках ПК."
    }
}

internal val DesktopAppState.importWarpProfile get() = {
    val selectedFile = ui.chooseWarpProfileFile()
    if (selectedFile != null) {
        warpProfileError = null
        if (!selectedFile.name.endsWith(".conf", ignoreCase = true)) {
            warpProfileError = "Выберите файл WARP с расширением .conf."
        } else {
            try {
                val bytes = selectedFile.inputStream().use { it.readNBytes(MAX_WARP_PROFILE_BYTES + 1) }
                if (bytes.size > MAX_WARP_PROFILE_BYTES) {
                    warpProfileError = "Файл WARP .conf превышает допустимый размер."
                } else {
                    val source = Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString()
                    when (val result = DesktopWarpProfile.parse(source)) {
                        is DesktopWarpProfileResult.Parsed -> {
                            if (warpProfiles.size >= MAX_DESKTOP_WARP_PROFILES) {
                                warpProfileError = "Достигнут лимит сохранённых WARP-профилей."
                            } else {
                                val fileLabel = selectedFile.name
                                    .substringBeforeLast('.', selectedFile.name)
                                    .filterNot { Character.isISOControl(it) }
                                    .trim()
                                    .take(64)
                                val slot = DesktopWarpProfileSlot(
                                    name = fileLabel.ifBlank { nextDesktopWarpProfileSlotName(warpProfiles) },
                                    profile = result.profile,
                                )
                                saveWarpProfiles(warpProfiles + slot) { saveWarpProfileSelection(slot.id) }
                            }
                        }
                        DesktopWarpProfileResult.InvalidProfile -> {
                            warpProfileError = "Не удалось разобрать WARP .conf. Проверьте файл и попробуйте снова."
                        }
                        DesktopWarpProfileResult.TooLarge -> {
                            warpProfileError = "Файл WARP .conf превышает допустимый размер."
                        }
                    }
                }
            } catch (_: CharacterCodingException) {
                warpProfileError = "WARP .conf должен быть в кодировке UTF-8."
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Desktop", "Import WARP profile", failure)
                warpProfileError = "Не удалось прочитать WARP .conf."
            }
        }
    }
}

internal val DesktopAppState.createWarpProfileCopy get() = {
    val selectedSlot = selectedWarpProfile
    if (selectedSlot != null) {
        if (warpProfiles.size >= MAX_DESKTOP_WARP_PROFILES) {
            warpProfileError = "Достигнут лимит сохранённых WARP-профилей."
        } else {
            val slot = DesktopWarpProfileSlot(
                name = nextDesktopWarpProfileSlotName(warpProfiles),
                profile = selectedSlot.profile,
            )
            saveWarpProfiles(warpProfiles + slot) { saveWarpProfileSelection(slot.id) }
        }
    }
}

internal val DesktopAppState.renameWarpProfile: (String, String) -> Unit get() = { id, name ->
    val safeName = name.trim().filterNot { Character.isISOControl(it) }.take(64)
    if (safeName.isNotBlank()) {
        saveWarpProfiles(
            warpProfiles.map { slot ->
                if (slot.id == id) slot.copy(name = safeName) else slot
            }
        )
    }
}

internal val DesktopAppState.editWarpProfile: (WarpEditDraft) -> Boolean get() = { draft ->
    if (warpRegistrationInProgress ||
        warpConnectionSnapshot.operationPending ||
        warpConnectionSnapshot.sessionPresent
    ) {
        warpProfileError = "Отключите WARP перед изменением профиля."
        false
    } else {
        val existing = warpProfiles.firstOrNull { it.id == draft.slotId }
        val edited = existing?.let { editDesktopWarpProfile(it, draft) }
        if (edited == null) {
            warpProfileError = "Проверьте поля профиля WARP и повторите сохранение."
            false
        } else {
            val updatedProfiles = warpProfiles.map { if (it.id == edited.id) edited else it }
            runCatching { warpProfileStore.save(updatedProfiles) }
                .onSuccess {
                    warpProfiles = updatedProfiles
                    warpProfileError = null
                }
                .onFailure { warpProfileError = "Не удалось безопасно сохранить профиль WARP." }
                .isSuccess
        }
    }
}

internal val DesktopAppState.deleteWarpProfile: (String) -> Unit get() = { id ->
    val remaining = warpProfiles.filterNot { it.id == id }
    // Read before saving: once the list is committed, the selection already resolves to a remaining profile.
    val deletedSelected = selectedWarpProfileId == id
    saveWarpProfiles(remaining) {
        if (deletedSelected) saveWarpProfileSelection(remaining.firstOrNull()?.id)
    }
}

internal fun CoroutineScope.launchWithPassword(password: CharArray, block: suspend () -> Unit): Job =
    launch(Dispatchers.IO) {
        block()
    }.also { job ->
        job.invokeOnCompletion { Arrays.fill(password, '\u0000') }
    }

private fun DesktopAppState.launchDesktopBackup(password: CharArray, restoring: Boolean, block: suspend () -> Unit) {
    if (restoring) ui.backupRestoration.set(true)
    desktopBackupBusy = true
    desktopBackupRestoring = restoring
    desktopBackupMessage = null
    coroutineScope.launchWithPassword(password, block).invokeOnCompletion { failure ->
        SwingUtilities.invokeLater {
            if (failure != null && desktopBackupMessage == null) {
                desktopBackupMessage = "Операция резервного копирования прервана."
            }
            desktopBackupBusy = false
            desktopBackupRestoring = false
            if (restoring) ui.backupRestoration.set(false)
        }
    }
}

internal val DesktopAppState.backupImportBlocked: Boolean get() = backupImportBlocked(includeLive = true)

internal val DesktopAppState.settingsChangeBlocked: Boolean get() = backupImportBlocked(includeLive = false)

private fun DesktopAppState.backupImportBlocked(includeLive: Boolean): Boolean {
    // The monitor may not have published the latest state when an action is requested.
    // Rendering uses the observed snapshots and never waits on controller locks.
    val liveWarp = if (includeLive) warpConnection.snapshot() else warpConnectionSnapshot
    val liveProxy = if (includeLive) policyRuntime.snapshot() else proxyConnectionSnapshot
    val liveConnection = if (includeLive) connection.snapshot() else connectionSnapshot
    val liveFptn = if (includeLive) fptnConnection.snapshot() else fptnSnapshot
    return desktopBackupImportBlocked(
        vpnStates = listOf(
            connectionSnapshot.state, liveConnection.state, proxyConnectionSnapshot.state, liveProxy.state,
            byeDpiState, fptnSnapshot.state, liveFptn.state,
        ),
        operationPending = desktopBackupBusy ||
            autoConnectPending ||
            (includeLive && autoConnectCoordinator.isClosing) ||
            refreshingSubscriptionId != null ||
            warpRegistrationJob?.isActive == true ||
            connectionSnapshot.operationPending ||
            liveConnection.operationPending ||
            liveProxy.operationPending ||
            liveFptn.operationPending ||
            warpConnectionSnapshot.operationPending ||
            liveWarp.operationPending ||
            proxyConnectionSnapshot.operationPending ||
            byeDpiOperationPending ||
            fptnSnapshot.operationPending,
        warpSessionPresent = warpConnectionSnapshot.sessionPresent || liveWarp.sessionPresent,
        urNetworkState = urNetworkSnapshot.state,
        urNetworkCleanupPending = urNetworkSnapshot.cleanupPending,
    )
}

internal val DesktopAppState.exportDesktopBackup get() = export@{ categories: Set<BackupCategory> ->
    if (desktopBackupBusy) return@export
    if (BackupCategory.CORE in categories && loadedSubscriptionGroups.isFailure) {
        desktopBackupMessage = "Не удалось прочитать подписки, поэтому резервная копия не создана."
    } else {
        val savedLocalProfile = if (BackupCategory.CORE in categories) {
            runCatching { singboxProfileStore.load() }.getOrElse {
                desktopBackupMessage = "Не удалось прочитать сохранённый профиль sing-box."
                return@export
            }
        } else {
            null
        }
        val target = backupDialogLauncher.chooseBackupFile(save = true)
        if (target != null) {
            val password = backupDialogLauncher.requestPassword(confirm = true)
            if (password != null) {
                if (desktopBackupBusy) {
                    Arrays.fill(password, '\u0000')
                    return@export
                }
                val backup = DesktopBackupData(
                    categories = categories,
                    preferences = userPreferences,
                    warpProfiles = warpProfiles,
                    singboxProfileJson = profile?.takeIf {
                        userPreferences.lastEngineId == SINGBOX_ENGINE_ID &&
                            userPreferences.selectedServerId == profileId &&
                            userPreferences.selectedSingboxSubscriptionId() != null
                    }?.sourceJson,
                    localSingboxProfileJson = savedLocalProfile?.sourceJson,
                    masqueProfileJson = masqueSettings.profile?.exportJson(),
                    masqueTransport = masqueSettings.transport.name,
                    fptnToken = fptnRawToken,
                    subscriptionGroups = subscriptionGroups,
                    byeDpiSettings = byeDpiSettings,
                )
                launchDesktopBackup(password, restoring = false) {
                    val saved = runCatching {
                        DesktopBackupArchive.write(target.toPath(), backup, password)
                    }.isSuccess
                    Arrays.fill(password, '\u0000')
                    withContext(NonCancellable + Dispatchers.Main) {
                        desktopBackupMessage = if (saved) {
                            "Зашифрованная резервная копия сохранена."
                        } else {
                            "Не удалось создать резервную копию. Проверьте пароль и место сохранения."
                        }
                    }
                }
            }
        }
    }
}

internal val DesktopAppState.importDesktopBackup get() = import@{
    if (backupImportBlocked) {
        desktopBackupMessage = "Перед восстановлением завершите все операции VPN и подписок."
    } else {
        val source = backupDialogLauncher.chooseBackupFile(save = false)
        if (source != null) {
            val password = backupDialogLauncher.requestPassword(confirm = false)
            if (password != null) {
                // A modal dialog can run the event loop while a connection or refresh starts.
                if (backupImportBlocked) {
                    Arrays.fill(password, '\u0000')
                    desktopBackupMessage = "Перед восстановлением завершите все операции VPN и подписок."
                    return@import
                }
                val originalProfiles = warpProfiles
                val originalMasqueSettings = masqueSettings
                val originalFptnToken = fptnRawToken
                val originalSubscriptionGroups = subscriptionGroups
                val originalUserPreferences = userPreferences
                val onboardingImport = onboarding
                val originalByeDpiSettings = byeDpiSettings
                launchDesktopBackup(password, restoring = true) {
                    val restored = runCatching {
                        val backup = DesktopBackupArchive.read(source.toPath(), password)
                        val restoredSingboxProfile = backup.singboxProfileJson
                            ?.let { SingboxDesktopProfile.parse(it) }
                        val explicitLocalProfile = backup.localSingboxProfileJson
                            ?.let { SingboxDesktopProfile.parse(it) }
                        val selectedLocalProfile = (explicitLocalProfile ?: restoredSingboxProfile)?.takeIf {
                            backup.preferences.isLocalSingboxSelection() &&
                                backup.preferences.selectedServerId == it.desktopSelectionId()
                        }
                        val localSingboxProfile = explicitLocalProfile?.takeIf {
                            backup.preferences.lastEngineId != SINGBOX_ENGINE_ID ||
                                (
                                    backup.preferences.isLocalSingboxSelection() &&
                                        backup.preferences.selectedServerId == it.desktopSelectionId()
                                    )
                        } ?: selectedLocalProfile
                        val selectedSubscriptionProfile = if (backup.preferences.lastEngineId == SINGBOX_ENGINE_ID) {
                            val selectedId = backup.preferences.selectedSingboxSubscriptionId()
                            backup.subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }
                                .firstOrNull { it.id == selectedId }
                                ?.let { SingboxDesktopProfile.parse(it.profileJson) }
                        } else {
                            null
                        }
                        val restoredMasqueSettings = DesktopMasqueSettings(
                            profile = backup.masqueProfileJson?.let { MasqueProfile.parse(it) },
                            transport = MasqueTransport.valueOf(backup.masqueTransport),
                        )
                        val restoredFptnToken = backup.fptnToken?.let { rawToken ->
                            when (val parsed = FptnDesktopTokenParser.parse(rawToken)) {
                                is FptnTokenParseResult.Parsed -> parsed.token
                                FptnTokenParseResult.InvalidToken,
                                FptnTokenParseResult.UnsupportedScheme ->
                                    throw IllegalArgumentException("Backup FPTN token is invalid")
                            }
                        }
                        val selectedId = backup.preferences.selectedServerId
                            ?.takeIf {
                                backup.preferences.lastEngineId == WARP_ENGINE_ID &&
                                    it.startsWith(WARP_PROFILE_ID_PREFIX)
                            }
                            ?.removePrefix(WARP_PROFILE_ID_PREFIX)
                        var preferences = if (onboardingImport) {
                            backup.preferences.copy(autoConnect = false, urNetworkTermsAccepted = false)
                        } else {
                            backup.preferences
                        }
                        val restoredFptnSelection = FptnDesktopServerSelection.resolve(
                            preferences.fptnServerId,
                            restoredFptnToken?.servers.orEmpty(),
                        )
                        preferences = preferences.copy(fptnServerId = restoredFptnSelection.serverId)
                        if (preferences.lastEngineId == WARP_ENGINE_ID &&
                            backup.warpProfiles.none { it.id == selectedId }
                        ) {
                            preferences = preferences.copy(selectedServerId = null)
                        } else if (preferences.lastEngineId == GFVPN_ENGINE_ID &&
                            desktopGfVpnServers.none { it.id == preferences.selectedServerId }
                        ) {
                            preferences = preferences.copy(selectedServerId = null)
                        } else if (preferences.lastEngineId == SINGBOX_ENGINE_ID &&
                            selectedLocalProfile == null &&
                            backup.subscriptionGroups.none { group ->
                                group.profiles.any { profile ->
                                    preferences.selectedServerId == SINGBOX_PROFILE_ID_PREFIX + profile.id
                                }
                            }
                        ) {
                            preferences = preferences.copy(selectedServerId = null)
                        }
                        val originalSingboxProfile = if (BackupCategory.CORE in backup.categories) {
                            singboxProfileStore.snapshot()
                        } else {
                            null
                        }
                        try {
                            if (BackupCategory.CORE in backup.categories) {
                                warpProfileStore.save(backup.warpProfiles)
                                subscriptionStore.save(backup.subscriptionGroups)
                                singboxProfileStore.save(localSingboxProfile)
                            }
                            if (BackupCategory.MASQUE in backup.categories) {
                                masqueProfileStore.save(restoredMasqueSettings)
                            }
                            if (BackupCategory.CORE in backup.categories) {
                                if (backup.fptnToken == null) {
                                    fptnTokenStore.clear()
                                } else {
                                    fptnTokenStore.save(backup.fptnToken)
                                }
                            }
                            if (BackupCategory.CORE in backup.categories) {
                                preferencesStore.save(preferences, onboardingPending = onboardingImport)
                            }
                            if (BackupCategory.BYEDPI in backup.categories) {
                                byeDpiSettingsStore.save(backup.byeDpiSettings)
                            }
                        } catch (failure: Exception) {
                            val rollbackFailures = mutableListOf<Throwable>()
                            fun rollback(action: () -> Unit) {
                                runCatching(action).onFailure(rollbackFailures::add)
                            }
                            if (BackupCategory.CORE in backup.categories) {
                                rollback { warpProfileStore.save(originalProfiles) }
                                rollback { subscriptionStore.save(originalSubscriptionGroups) }
                                rollback { singboxProfileStore.restore(originalSingboxProfile) }
                            }
                            if (BackupCategory.MASQUE in backup.categories) {
                                rollback { masqueProfileStore.save(originalMasqueSettings) }
                            }
                            if (BackupCategory.CORE in backup.categories) {
                                rollback {
                                    if (originalFptnToken == null) {
                                        fptnTokenStore.clear()
                                    } else {
                                        fptnTokenStore.save(originalFptnToken)
                                    }
                                }
                            }
                            if (BackupCategory.CORE in backup.categories) {
                                rollback {
                                    preferencesStore.save(originalUserPreferences, onboardingPending = onboardingImport)
                                }
                            }
                            if (BackupCategory.BYEDPI in backup.categories) {
                                rollback { byeDpiSettingsStore.save(originalByeDpiSettings) }
                            }
                            if (rollbackFailures.isNotEmpty()) {
                                rollbackFailures.forEach(failure::addSuppressed)
                                throw DesktopBackupRollbackException(failure, rollbackFailures.size)
                            }
                            throw failure
                        } finally {
                            originalSingboxProfile?.fill(0)
                        }
                        Triple(
                            backup,
                            preferences,
                            Triple(
                                selectedLocalProfile ?: selectedSubscriptionProfile,
                                restoredMasqueSettings,
                                restoredFptnToken,
                            ),
                        )
                    }
                    Arrays.fill(password, '\u0000')
                    withContext(NonCancellable + Dispatchers.Main) {
                        restored.onSuccess { (backup, preferences, restoredProfiles) ->
                            val (restoredSingboxProfile, restoredMasqueSettings, restoredFptnToken) =
                                restoredProfiles
                            if (BackupCategory.CORE in backup.categories) {
                                warpProfiles = backup.warpProfiles
                                subscriptionGroups = backup.subscriptionGroups
                                subscriptionError = null
                            }
                            if (BackupCategory.MASQUE in backup.categories) {
                                masqueSettings = restoredMasqueSettings
                                masqueError = null
                            }
                            if (BackupCategory.CORE in backup.categories) {
                                fptnRawToken = backup.fptnToken
                                fptnToken = restoredFptnToken
                                val restoredFptnSniEditor = DesktopFptnSniSettings.restoredEditorState(preferences)
                                fptnSni = restoredFptnSniEditor.saved
                                fptnSniDraft = restoredFptnSniEditor.draft
                                fptnSniError = restoredFptnSniEditor.error
                                selectedFptnServer = FptnDesktopServerSelection.resolve(
                                    preferences.fptnServerId,
                                    restoredFptnToken?.servers.orEmpty(),
                                ).server
                                fptnImportError = null
                                fptnConnectionError = null
                                fptnServerPreferenceError = null
                            }
                            if (BackupCategory.BYEDPI in backup.categories) {
                                byeDpiSettings = backup.byeDpiSettings
                                byeDpiSettingsError = null
                            }
                            if (BackupCategory.CORE in backup.categories) {
                                userPreferences = preferences
                                profile = restoredSingboxProfile
                                profileError = null
                                profileSaveError = null
                                selectedDesktopServerId = preferences.selectedServerId
                                    ?.takeIf {
                                        preferences.lastEngineId == GFVPN_ENGINE_ID &&
                                            desktopGfVpnServers.any { server -> server.id == it }
                                    }
                                val selectedId = preferences.selectedServerId
                                    ?.takeIf {
                                        preferences.lastEngineId == WARP_ENGINE_ID &&
                                            it.startsWith(WARP_PROFILE_ID_PREFIX)
                                    }
                                    ?.removePrefix(WARP_PROFILE_ID_PREFIX)
                                preferredWarpProfileId = selectedId
                                    ?.takeIf { id -> backup.warpProfiles.any { it.id == id } }
                                    ?: backup.warpProfiles.firstOrNull()?.id
                            }
                            desktopBackupMessage = "Резервная копия восстановлена."
                        }.onFailure { failure ->
                            desktopBackupMessage = if (failure is DesktopBackupRollbackException) {
                                "Импорт прерван, и откат настроек тоже не завершён. Перезапустите приложение и проверьте сохранённые настройки."
                            } else {
                                "Не удалось восстановить копию. Проверьте файл и пароль."
                            }
                        }
                    }
                }
            }
        }
    }
}
