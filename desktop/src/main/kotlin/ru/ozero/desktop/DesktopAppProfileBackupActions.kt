package ru.ozero.desktop

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.util.Arrays
import javax.swing.SwingUtilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.engines.warp.UnsupportedDesktopWarpPeerException
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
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

private fun DesktopAppState.warpCatalogEditAllowed(
    blockedMessage: String = "Отключите WARP перед изменением профиля.",
): Boolean {
    if (!warpCatalogUsable()) return false
    val busy = listOf(warpConnectionSnapshot, warpConnection.snapshot()).any { snapshot ->
        val idleState = snapshot.state == DesktopWarpConnection.State.STOPPED ||
            snapshot.state == DesktopWarpConnection.State.FAILED
        snapshot.operationPending || snapshot.sessionPresent || !idleState
    }
    val blocked = desktopBackupBusy || desktopBackupRestoring || warpRegistrationInProgress || busy
    if (blocked) warpProfileError = blockedMessage
    return !blocked
}

private const val WARP_IMPORT_BUSY = "Дождитесь завершения операции и отключите WARP перед импортом профиля."

internal val DesktopAppState.importWarpProfile get() = { startWarpProfileImport() }

private fun readSelectedWarpProfile(file: File): DesktopWarpProfileResult {
    val path = file.toPath()
    if (!Files.isRegularFile(path)) throw IOException("Not a regular profile file")
    val bytes = Files.newInputStream(path).use { it.readNBytes(MAX_WARP_PROFILE_BYTES + 1) }
    if (bytes.size > MAX_WARP_PROFILE_BYTES) return DesktopWarpProfileResult.TooLarge
    val source = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
    return DesktopWarpProfile.parse(source)
}

internal fun DesktopAppState.startWarpProfileImport(
    read: (File) -> DesktopWarpProfileResult = ::readSelectedWarpProfile,
) {
    if (warpProfileImportJob?.isActive == true || !warpCatalogEditAllowed(WARP_IMPORT_BUSY)) return
    val selectedFile = ui.chooseWarpProfileFile(userPreferences.languageTag) ?: return
    // The modal picker can dispatch another action before it returns.
    if (warpProfileImportJob?.isActive == true || !warpCatalogEditAllowed(WARP_IMPORT_BUSY)) return
    if (!selectedFile.name.endsWith(".conf", ignoreCase = true)) {
        warpProfileError = "Выберите файл WARP с расширением .conf."
        return
    }
    val originalCatalog = warpProfiles
    val originalSelection = selectedWarpProfileId
    warpProfileError = null
    warpProfileImportJob = coroutineScope.launch(Dispatchers.Main) {
        val result = readDesktopProfileFile(selectedFile, read)
        if (!warpCatalogEditAllowed(WARP_IMPORT_BUSY)) return@launch
        if (warpProfiles !== originalCatalog || selectedWarpProfileId != originalSelection) return@launch
        result.fold(
            onSuccess = { applyWarpProfileImport(selectedFile.name, it) },
            onFailure = { failure ->
                warpProfileError = if (failure is CharacterCodingException) {
                    "WARP .conf должен быть в кодировке UTF-8."
                } else {
                    DesktopApplicationExceptionLogging.recordCaught("Desktop", "Import WARP profile", failure)
                    "Не удалось прочитать WARP .conf."
                }
            },
        )
    }
}

private fun DesktopAppState.applyWarpProfileImport(fileName: String, result: DesktopWarpProfileResult) {
    when (result) {
        is DesktopWarpProfileResult.Parsed -> {
            if (warpProfiles.size >= MAX_DESKTOP_WARP_PROFILES) {
                warpProfileError = "Достигнут лимит сохранённых WARP-профилей."
            } else {
                val fileLabel = fileName.substringBeforeLast('.', fileName)
                    .filterNot { Character.isISOControl(it) }
                    .trim()
                    .take(64)
                val slot = DesktopWarpProfileSlot(
                    name = fileLabel.ifBlank { nextDesktopWarpProfileSlotName(warpProfiles) },
                    profile = result.profile,
                )
                saveWarpProfiles(warpProfiles + slot) {
                    saveWarpProfileSelection(slot.id)
                    warpImportSuccessCount++
                }
            }
        }
        DesktopWarpProfileResult.InvalidProfile -> {
            warpProfileError = "Не удалось разобрать WARP .conf. Проверьте файл и попробуйте снова."
        }
        DesktopWarpProfileResult.TooLarge -> {
            warpProfileError = "Файл WARP .conf превышает допустимый размер."
        }
        DesktopWarpProfileResult.UnsupportedPeerConfiguration -> {
            warpProfileError = DesktopStrings.get(
                "desktop_warp_unsupported_peer", DesktopStrings.resolveTag(userPreferences.languageTag),
            )
        }
    }
}

internal val DesktopAppState.createWarpProfileCopy get() = copy@{
    if (!warpCatalogEditAllowed()) return@copy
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

internal val DesktopAppState.editWarpProfile: (WarpEditDraft) -> Boolean get() = { draft ->
    if (!warpCatalogEditAllowed()) {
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

internal val DesktopAppState.deleteWarpProfile: (String) -> Unit get() = delete@{ id ->
    if (!warpCatalogEditAllowed() || warpProfiles.none { it.id == id }) return@delete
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
    // This operation owns the exact shutdown guard it acquired, even if the
    // composition's overrides are replaced before durable IO completes.
    val restorationGuard = if (restoring) ui.backupRestoration else null
    restorationGuard?.set(true)
    desktopBackupBusy = true
    desktopBackupRestoring = restoring
    desktopBackupMessage = null
    coroutineScope.launchWithPassword(password, block).invokeOnCompletion { failure ->
        SwingUtilities.invokeLater {
            if (failure != null && desktopBackupMessage == null) {
                backupMessage.setResource("desktop_backup_interrupted")
            }
            desktopBackupBusy = false
            // Keep all mutation guards engaged until startup recovers the journal, but
            // release the window shutdown guard so the application can be restarted.
            desktopBackupRestoring = desktopBackupRecoveryRequired
            restorationGuard?.set(false)
        }
    }
}

internal val DesktopAppState.backupImportBlocked: Boolean get() =
    desktopBackupRecoveryRequired || backupImportBlocked(includeLive = true)

internal val DesktopAppState.settingsChangeBlocked: Boolean get() =
    desktopBackupRecoveryRequired || backupImportBlocked(includeLive = false)

internal fun DesktopAppState.cachedSingboxSelectionBlocked(includeLive: Boolean): Boolean =
    desktopBackupRestoring ||
        subscriptionCatalogCommitting ||
        backupImportBlocked(includeLive, includeSubscriptionRefresh = false)

internal fun DesktopAppState.singboxChoicesBlocked(includeLive: Boolean): Boolean =
    desktopBackupRecoveryRequired ||
        desktopBackupRestoring ||
        subscriptionCatalogCommitting ||
        backupImportBlocked(includeLive, includeSubscriptionRefresh = false, vpnStates = ::stableChoiceStates)

private fun stableChoiceStates(states: Collection<DesktopVpnController.State>): Collection<DesktopVpnController.State> =
    states.map { state ->
        when (state) {
            DesktopVpnController.State.ACTIVE_UNVERIFIED, DesktopVpnController.State.VERIFIED ->
                DesktopVpnController.State.STOPPED
            else -> state
        }
    }

private fun DesktopAppState.observedBackupOperationPending(): Boolean =
    desktopProbeBlocksConnection ||
        connectionSnapshot.operationPending ||
        connectionSnapshot.disconnecting ||
        proxyConnectionSnapshot.operationPending ||
        proxyConnectionSnapshot.disconnecting ||
        warpConnectionSnapshot.operationPending ||
        byeDpiOperationPending ||
        fptnSnapshot.operationPending

private fun DesktopAppState.backupSettingsOperationPending(
    includeLive: Boolean,
    includeSubscriptionRefresh: Boolean,
): Boolean =
    desktopBackupBusy ||
        gfVpnBusy ||
        gfVpnAutoRefreshPending ||
        masqueBusy ||
        autoConnectPending ||
        (includeLive && autoConnectCoordinator.isClosing) ||
        (includeSubscriptionRefresh && refreshingSubscriptionId != null) ||
        warpRegistrationJob?.isActive == true ||
        observedBackupOperationPending()

private fun DesktopAppState.liveUrnetworkBlocksBackup(includeLive: Boolean): Boolean {
    if (!includeLive) return false
    val snapshot = urNetworkConnection.snapshot()
    return desktopUrnetworkBlocksBackup(snapshot.state, snapshot.cleanupPending)
}

private fun DesktopAppState.backupImportBlocked(
    includeLive: Boolean,
    includeSubscriptionRefresh: Boolean = true,
    vpnStates: (Collection<DesktopVpnController.State>) -> Collection<DesktopVpnController.State> = { it },
): Boolean {
    // The monitor may not have published the latest state when an action is requested.
    // Rendering uses the observed snapshots and never waits on controller locks.
    val liveWarp = if (includeLive) warpConnection.snapshot() else warpConnectionSnapshot
    val liveProxy = if (includeLive) policyRuntime.snapshot() else proxyConnectionSnapshot
    val liveConnection = if (includeLive) connection.snapshot() else connectionSnapshot
    val liveFptn = if (includeLive) fptnConnection.snapshot() else fptnSnapshot
    val liveUrnetworkBlocked = liveUrnetworkBlocksBackup(includeLive)
    val liveByeDpi = if (includeLive) byeDpiRuntime.state else byeDpiState
    return desktopBackupImportBlocked(
        vpnStates = vpnStates(
            listOf(
                manualProxySnapshot.state,
                if (includeLive) manualProxyOwner.snapshot().state else manualProxySnapshot.state,
                connectionSnapshot.state, liveConnection.state, proxyConnectionSnapshot.state, liveProxy.state,
                byeDpiState, liveByeDpi, fptnSnapshot.state, liveFptn.state,
            ),
        ),
        operationPending = backupSettingsOperationPending(includeLive, includeSubscriptionRefresh) ||
            liveUrnetworkBlocked ||
            liveConnection.operationPending ||
            liveConnection.disconnecting ||
            liveProxy.operationPending ||
            liveProxy.disconnecting ||
            liveFptn.operationPending ||
            liveWarp.operationPending,
        warpSessionPresent = warpConnectionSnapshot.sessionPresent || liveWarp.sessionPresent,
        urNetworkState = urNetworkSnapshot.state,
        urNetworkCleanupPending = urNetworkSnapshot.cleanupPending,
    )
}

private class UnreadableBackupSource(val section: String, failure: Exception) : Exception(failure)

private inline fun <T> readBackupSource(section: String, read: () -> T): T =
    try {
        read()
    } catch (failure: Exception) {
        throw UnreadableBackupSource(section, failure)
    }

// Startup may use empty UI state when a settings file is unreadable. Never export
// that fallback as if it were the user's stored configuration.
private fun DesktopAppState.readCoreBackupSources(): DesktopBackupData {
    val preferences = readBackupSource("desktop_backup_source_app", preferencesStore::loadForBackup)
    val groups = readBackupSource("desktop_backup_source_subscriptions", subscriptionStore::load)
    val localProfile = readBackupSource("desktop_backup_source_singbox", singboxProfileStore::load)
    val selected = preferences.selectedSingboxSubscriptionId()
    val selectedProfile = if (preferences.isLocalSingboxSelection()) {
        localProfile?.takeIf { it.desktopSelectionId() == preferences.singboxSelectionId }?.sourceJson
    } else {
        selected?.let { id -> groups.asSequence().flatMap { it.profiles.asSequence() }.firstOrNull { it.id == id } }
            ?.takeIf { it.importedXhttpJson == null }
            ?.profileJson
    }
    return DesktopBackupData(
        preferences = preferences,
        routingConfig = readBackupSource("desktop_backup_source_routing", routingPolicyStore::backupConfig),
        warpProfiles = readBackupSource("desktop_backup_source_warp", warpProfileStore::load),
        fptnToken = readBackupSource("desktop_backup_source_fptn", fptnTokenStore::load)?.rawToken,
        subscriptionGroups = groups,
        singboxProfileJson = selectedProfile,
        localSingboxProfileJson = localProfile?.sourceJson,
    )
}

private fun DesktopAppState.readSelectedBackupSources(categories: Set<BackupCategory>): DesktopBackupData {
    val data = if (BackupCategory.CORE in categories) {
        readCoreBackupSources().also { core ->
            if (core.preferences.isLocalSingboxSelection() && core.singboxProfileJson == null) {
                throw UnreadableBackupSource(
                    "desktop_backup_source_singbox",
                    IOException("Selected local sing-box profile is unavailable"),
                )
            }
        }
    } else {
        DesktopBackupData(DesktopUserPreferences(), emptyList())
    }
    val masque = if (BackupCategory.MASQUE in categories) {
        readBackupSource("desktop_backup_source_masque", masqueProfileStore::load)
    } else {
        null
    }
    return data.copy(
        categories = categories,
        gfVpnSettings = if (BackupCategory.GFVPN in categories) {
            readBackupSource("desktop_backup_source_gfvpn") { gfVpnSettingsStore.savedSettings(strictBackup = true) }
        } else {
            null
        },
        masqueProfileJson = masque?.profile?.exportJson(),
        masqueTransport = (masque?.transport ?: MasqueTransport.AUTO).name,
        byeDpiSettings = if (BackupCategory.BYEDPI in categories) {
            readBackupSource("desktop_backup_source_byedpi", byeDpiSettingsStore::load)
        } else {
            data.byeDpiSettings
        },
    )
}

private fun DesktopAppState.canStartBackupExport(categories: Set<BackupCategory>): Boolean {
    if (desktopBackupBusy || desktopBackupRecoveryRequired) return false
    if (BackupCategory.CORE in categories) {
        if (refreshingSubscriptionId != null || subscriptionCatalogCommitting) {
            backupMessage.setResource("desktop_backup_wait_subscriptions")
            return false
        }
        val profileJobs = listOf(warpProfileImportJob, fptnTokenImportJob, singboxProfileImportJob, warpRegistrationJob)
        if (warpRegistrationInProgress || masqueBusy || profileJobs.any { it?.isActive == true }) {
            backupMessage.setResource("desktop_backup_wait_profiles")
            return false
        }
    }
    return true
}

private fun DesktopAppState.unreadableBackupSource(section: String) {
    val failure = DesktopMessagePart("desktop_backup_unreadable", labels = listOf(section))
    backupMessage.setParts(DesktopMessageParts(listOf(failure)))
}

internal val DesktopAppState.exportDesktopBackup get() = export@{ categories: Set<BackupCategory> ->
    if (!canStartBackupExport(categories)) return@export
    if (BackupCategory.CORE in categories && !subscriptionStoreAvailable) {
        unreadableBackupSource("desktop_backup_source_subscriptions")
    } else {
        if (BackupCategory.CORE in categories) {
            runCatching { singboxProfileStore.load() }.getOrElse {
                backupMessage.setResource("desktop_backup_singbox_failed")
                return@export
            }
        }
        val target = backupDialogLauncher.chooseBackupFile(save = true)
        if (target != null) {
            val password = backupDialogLauncher.requestPassword(confirm = true)
            if (password != null) {
                if (!canStartBackupExport(categories)) {
                    Arrays.fill(password, '\u0000')
                    return@export
                }
                launchDesktopBackup(password, restoring = false) {
                    val saved = runCatching {
                        DesktopBackupArchive.write(target.toPath(), readSelectedBackupSources(categories), password)
                    }
                    Arrays.fill(password, '\u0000')
                    withContext(NonCancellable + Dispatchers.Main) {
                        when (val failure = saved.exceptionOrNull()) {
                            null -> backupMessage.setResource("desktop_backup_saved")
                            is UnreadableBackupSource -> unreadableBackupSource(failure.section)
                            else -> backupMessage.setResource("desktop_backup_save_failed")
                        }
                    }
                }
            }
        }
    }
}

internal val DesktopAppState.importDesktopBackup get() = {
    importDesktopBackupCategories(BackupCategory.standard)
}

private fun DesktopAppState.canStartBackupImport(): Boolean {
    if (desktopBackupRecoveryRequired) return false
    if (warpProfileImportJob?.isActive == true) {
        backupMessage.setResource("desktop_backup_wait_import", "WARP")
        return false
    }
    if (fptnTokenImportJob?.isActive == true) {
        backupMessage.setResource("desktop_backup_wait_import", "FPTN")
        return false
    }
    if (singboxProfileImportJob?.isActive == true) {
        backupMessage.setResource("desktop_backup_wait_import", "sing-box")
        return false
    }
    if (!backupImportBlocked) return true
    backupMessage.setResource("desktop_backup_wait_operations")
    return false
}

internal fun DesktopAppState.importDesktopBackupCategories(requested: Set<BackupCategory>) {
    if (requested.isNotEmpty()) openBackup(requested, null)
}

internal fun DesktopAppState.previewDesktopBackup(publish: (DesktopBackupPreview) -> Unit) {
    openBackup(emptySet(), publish)
}

private sealed interface OpenedBackup {
    val available: Set<BackupCategory>

    class Desktop(val data: DesktopBackupData) : OpenedBackup {
        override val available get() = data.categories
    }

    class Android(val document: AndroidConnectionBackup.Document) : OpenedBackup {
        override val available get() = androidArchive { document.availableCategories() }
    }
}

private inline fun <T> androidArchive(block: () -> T): T = try {
    block()
} catch (failure: NoPortableAndroidConnectionsException) {
    throw failure
} catch (failure: Exception) {
    throw InvalidAndroidConnectionArchive(failure)
}

private class BackupImportContext(
    val onboarding: Boolean,
    val language: String,
    val dialogs: DesktopBackupDialogLauncher,
)

private fun DesktopAppState.openBackup(
    requested: Set<BackupCategory>,
    publish: ((DesktopBackupPreview) -> Unit)?,
) {
    if (!canStartBackupImport()) return
    val source = backupDialogLauncher.chooseBackupFile(save = false)?.toPath() ?: return
    val android = AndroidConnectionBackup.isAndroidArchive(source)
    val password = if (android) CharArray(0) else backupDialogLauncher.requestPassword(confirm = false) ?: return
    // The modal dialog can dispatch a new connection or refresh before it closes.
    if (!canStartBackupImport()) {
        password.fill('\u0000')
        return
    }
    val context = BackupImportContext(
        onboarding, DesktopStrings.resolveTag(userPreferences.languageTag), backupDialogLauncher,
    )
    launchDesktopBackup(password, restoring = publish == null) {
        val opened = try {
            if (android) {
                OpenedBackup.Android(androidArchive { AndroidConnectionBackup.open(source) })
            } else {
                try {
                    OpenedBackup.Desktop(DesktopBackupArchive.read(source, password, emptySet()))
                } finally {
                    password.fill(0.toChar())
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            withContext(Dispatchers.Main) { publishBackupImport(Result.failure(failure), requested) }
            return@launchDesktopBackup
        }
        if (publish == null) {
            importOpenedBackup(opened, requested, context)
            return@launchDesktopBackup
        }
        val available = try {
            opened.available
        } catch (failure: Exception) {
            withContext(Dispatchers.Main) { publishBackupImport(Result.failure(failure), requested) }
            return@launchDesktopBackup
        }
        withContext(Dispatchers.Main) {
            // Keep the authenticated snapshot. The selected file may change while the dialog is open.
            publish(
                DesktopBackupPreview(available) { selected ->
                    if (selected.isNotEmpty() && available.containsAll(selected) && canStartBackupImport()) {
                        launchDesktopBackup(CharArray(0), restoring = true) {
                            importOpenedBackup(opened, selected, context)
                        }
                    }
                },
            )
        }
    }
}

private suspend fun DesktopAppState.importOpenedBackup(
    opened: OpenedBackup,
    requested: Set<BackupCategory>,
    context: BackupImportContext,
) {
    val result = try {
        Result.success(prepareBackupImport(opened, requested, context))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
    withContext(NonCancellable + Dispatchers.Main) { publishBackupImport(result, requested) }
}

private class InvalidAndroidConnectionArchive(cause: Exception) : Exception(cause)

private class BackupImportConfirmationDeclined : Exception()

private class ImportedDesktopBackup(
    val restored: PreparedDesktopRestore,
    val transfer: AndroidConnectionTransfer?,
)

private suspend fun DesktopAppState.prepareBackupImport(
    opened: OpenedBackup,
    requested: Set<BackupCategory>,
    context: BackupImportContext,
): ImportedDesktopBackup {
    val importLanguage = context.language
    val backupDialogs = context.dialogs
    val transfer = if (opened is OpenedBackup.Android) {
        val existing = if (BackupCategory.CORE in requested) {
            readCoreBackupSources()
        } else {
            DesktopBackupData(userPreferences, emptyList())
        }
        val connectionSettings = if (BackupCategory.BYEDPI in requested) {
            existing.copy(byeDpiSettings = readBackupSource("desktop_backup_source_byedpi", byeDpiSettingsStore::load))
        } else {
            existing
        }
        androidArchive { opened.document.restore(connectionSettings, requested) }
    } else {
        null
    }
    val warnings = buildList {
        val groups = transfer?.routingGroupsNeedingConfirmation ?: 0
        if (groups > 0) {
            add(DesktopStrings.get("desktop_android_backup_routing_groups_warning", importLanguage, groups))
        }
        val warpProfiles = transfer?.warpProfilesWithDefaultRoutes ?: 0
        if (warpProfiles > 0) {
            add(DesktopStrings.get("desktop_android_backup_warp_routes_warning", importLanguage, warpProfiles))
        }
    }
    if (warnings.isNotEmpty()) {
        val accepted = withContext(Dispatchers.Main) {
            backupDialogs.confirmImportWarning(
                DesktopStrings.get("desktop_android_backup_import_warning_title", importLanguage),
                warnings.joinToString("\n\n"),
                DesktopStrings.get("desktop_android_backup_import_continue", importLanguage),
                DesktopStrings.get("desktop_android_backup_import_cancel", importLanguage),
            )
        }
        if (!accepted) throw BackupImportConfirmationDeclined()
    }
    val archive = when (opened) {
        is OpenedBackup.Android -> requireNotNull(transfer).data
        is OpenedBackup.Desktop -> opened.data.also {
            if (BackupCategory.BYEDPI in requested) DesktopBackupArchive.validateByeDpiPlatform(it.byeDpiSettings)
        }
    }
    return ImportedDesktopBackup(restoreDesktopBackup(archive, requested, context.onboarding), transfer)
}

private fun DesktopAppState.publishBackupImport(result: Result<ImportedDesktopBackup>, requested: Set<BackupCategory>) {
    result.onSuccess { imported ->
        applyDesktopRestore(imported.restored)
        val summary = imported.transfer?.let(::androidConnectionTransferMessage) ?: imported.restored.summary(requested)
        backupMessage.setParts(summary)
    }.onFailure { failure ->
        if (failure is DesktopBackupRollbackException) desktopBackupRecoveryRequired = true
        val key = when (failure) {
            is UnsupportedDesktopWarpPeerException -> "desktop_warp_unsupported_peer"
            is InvalidAndroidConnectionArchive -> "desktop_android_backup_invalid"
            is NoPortableAndroidConnectionsException -> "desktop_android_backup_no_connections"
            is BackupImportConfirmationDeclined -> "desktop_android_backup_import_cancelled"
            is UnreadableBackupSource -> "desktop_android_backup_current_unreadable"
            else -> desktopRestoreErrorKey(failure)
        }
        backupMessage.setResource(key)
    }
}

private fun androidConnectionTransferMessage(transfer: AndroidConnectionTransfer): DesktopMessageParts {
    val parts = buildList {
        add(DesktopMessagePart("desktop_android_backup_restored"))
        if (transfer.pausedConnectedOnlyRefresh) {
            add(DesktopMessagePart("desktop_android_backup_refresh_paused"))
        }
        if (transfer.byeDpiSkipped > 0) {
            add(DesktopMessagePart("desktop_android_backup_byedpi_skipped", transfer.byeDpiSkipped))
        }
        if (transfer.omittedProfiles > 0) {
            add(DesktopMessagePart("desktop_android_backup_profiles_omitted", transfer.omittedProfiles))
        }
        if (transfer.routingGroupsNeedingConfirmation > 0) {
            add(
                DesktopMessagePart(
                    "desktop_android_backup_routing_groups_changed",
                    transfer.routingGroupsNeedingConfirmation,
                ),
            )
        }
    }
    return DesktopMessageParts(parts)
}
