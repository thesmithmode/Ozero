package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import java.io.File
import java.lang.ref.WeakReference
import javax.swing.SwingUtilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.opera.OperaDesktopRegion
import ru.ozero.desktop.engines.opera.OperaDesktopServerListState
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpGeneratorPreset
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.cancelWarpConnectAttempt
import ru.ozero.desktop.session.DesktopTrafficHistoryUpdate
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopTrafficHistoryRead
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.nextDesktopWarpProfileSlotName
import ru.ozero.desktop.settings.persistDesktopWarpProfiles
import ru.ozero.desktop.settings.resolveDesktopWarpProfile
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.enginewarp.DnsPresets

internal val DesktopAppState.policyDnsServerAddress get() = run {
    DnsPresets.ALL.first { it.id == userPreferences.dnsPresetId }.servers.first { '.' in it }
}

internal val DesktopAppState.savedWarpProfileId get() = userPreferences.selectedServerId
    ?.takeIf { userPreferences.lastEngineId == WARP_ENGINE_ID && it.startsWith(WARP_PROFILE_ID_PREFIX) }
    ?.removePrefix(WARP_PROFILE_ID_PREFIX)

internal val DesktopAppState.selectedWarpProfile get() = resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId)

internal val DesktopAppState.selectedWarpProfileId get() = selectedWarpProfile?.id

internal val DesktopAppState.desktopDnsSettings get() = desktopDnsSettings(dnsSaveErrorMessage)

internal fun DesktopAppState.desktopDnsSettings(error: DesktopLocalizedMessageState) = DesktopDnsSettings(
    selectedPresetId = userPreferences.dnsPresetId,
    onPresetSelected = { presetId ->
        val updated = userPreferences.copy(dnsPresetId = presetId)
        runCatching { preferencesStore.save(updated) }
            .onSuccess {
                userPreferences = updated
                dnsSaveError = null
                profileSaveErrorMessage.clearOwnedResource("dns")
            }
            .onFailure { error.setOwnedResource("dns", "desktop_action_dns_save_failed") }
    },
)

internal val DesktopAppState.warpSessionBusy get() = warpConnectionSnapshot.operationPending ||
    warpConnectionSnapshot.sessionPresent

internal val DesktopAppState.checkOperaServers: (String) -> Unit get() = { regionName ->
    val region = OperaDesktopRegion.entries.firstOrNull { it.name == regionName }
    if (region != null) {
        val generation = operaServerListGeneration.incrementAndGet()
        operaServerListJob?.cancel()
        operaServerList = OperaDesktopServerListState(region = region.name, loading = true)
        operaServerListJob = coroutineScope.launch(Dispatchers.IO) {
            try {
                val servers = DesktopProxyEngineFactory.listOperaServers(region)
                withContext(Dispatchers.Main) {
                    if (operaServerListGeneration.get() == generation) {
                        operaServerList = OperaDesktopServerListState(region = region.name, servers = servers)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    if (operaServerListGeneration.get() == generation) {
                        operaServerList = OperaDesktopServerListState(region = region.name, failed = true)
                    }
                }
            }
        }
    }
}

internal val DesktopAppState.cancelDesktopIpMetadataLookup get() = {
    val generation = desktopIpMetadataRequestGeneration.incrementAndGet()
    desktopIpMetadataLookup.getAndSet(null)?.job?.cancel()
    SwingUtilities.invokeLater {
        if (desktopIpMetadataRequestGeneration.get() == generation) desktopConnectionIpMetadata = null
    }
}

internal val DesktopAppState.cancelWarpConnect: () -> Boolean get() = {
    val attemptCancelled = engineSwitch.cancelAttempt("WARP") == true
    val engineCancelled = cancelWarpConnectAttempt(
        cancelFirstConnect = {
            warpFirstConnectCancellation.get()?.compareAndSet(false, true) ?: false
        },
        cancelRegistration = {
            (warpFirstConnectRegistration.get() ?: warpRegistrationJob)?.takeIf { !it.isCompleted }?.let { job ->
                job.cancel()
                true
            } ?: false
        },
        cancelConnection = warpConnection::cancelConnect,
        cancelPolicyRuntime = policyRuntime::cancelConnect,
    )
    attemptCancelled || engineCancelled
}

internal val DesktopAppState.savedProfileId get() = if (userPreferences.singboxAutoSelect) {
    SINGBOX_AUTOMATIC_SELECTION_ID
} else {
    userPreferences.singboxSelectionId?.takeIf { it.startsWith(SINGBOX_PROFILE_ID_PREFIX) }
}

internal val DesktopAppState.selectedSubscriptionProfileId get() = savedProfileId?.removePrefix(
    SINGBOX_PROFILE_ID_PREFIX,
)

internal val DesktopAppState.profileId get() = run {
    if (profile != null && (profile === importedSingboxProfile?.get() || userPreferences.isLocalSingboxSelection())) {
        return@run profile?.desktopSelectionId()
    }
    profile?.sourceJson?.let { source ->
        val matches = subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }
            .filter { it.profileJson == source }
        val selected = matches.firstOrNull { it.id == selectedSubscriptionProfileId } ?: matches.firstOrNull()
        selected?.let { SINGBOX_PROFILE_ID_PREFIX + it.id }
    } ?: profile?.desktopSelectionId()
}

internal val DesktopAppState.savedDesktopServerId get() = userPreferences.selectedServerId?.takeIf { selectedId ->
    userPreferences.lastEngineId == GFVPN_ENGINE_ID && desktopGfVpnServers.any { it.id == selectedId }
}

// Enqueue before dispatching to IO so an older snapshot cannot overwrite a later clear or refresh.
private fun DesktopAppState.launchDiagnosticOperation(operation: suspend () -> Unit) {
    diagnosticQueue.submit(coroutineScope, operation)
}

private suspend fun DesktopAppState.publishDiagnosticWrite() {
    val visible = withContext(Dispatchers.Main) {
        desktopLogError = null
        settingsDestination == SettingsDestination.Logs
    }
    if (!visible) return
    val entries = readDesktopLog()
    withContext(Dispatchers.Main) {
        if (settingsDestination == SettingsDestination.Logs) desktopLogEntries = entries
    }
}

internal val DesktopAppState.recordDesktopEvent: (DesktopLogStore.Level, String, String) -> Unit get() = {
        level,
        component,
        message
    ->
    launchDiagnosticOperation {
        try {
            desktopLogStore.append(level, component, message)
            publishDiagnosticWrite()
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Desktop", "Write diagnostic event", failure)
            withContext(Dispatchers.Main) {
                logErrorMessage.setResource("desktop_logs_write_failed")
            }
        }
    }
}

internal val DesktopAppState.recordDesktopFailure: (String, String, Throwable) -> Unit get() = {
        component,
        message,
        failure
    ->
    launchDiagnosticOperation {
        try {
            DesktopConnectionDiagnostics.recordFailure(desktopLogStore, component, message, failure)
            publishDiagnosticWrite()
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Desktop", "Write diagnostic failure", failure)
            withContext(Dispatchers.Main) {
                logErrorMessage.setResource("desktop_logs_write_failed")
            }
        }
    }
}

internal val DesktopAppState.refreshDesktopLogs: () -> Unit get() = {
    launchDiagnosticOperation {
        try {
            val entries = readDesktopLog()
            withContext(Dispatchers.Main) {
                desktopLogEntries = entries
                desktopLogError = null
            }
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Desktop", "Read diagnostics", failure)
            withContext(Dispatchers.Main) {
                logErrorMessage.setResource("desktop_logs_read_failed")
            }
        }
    }
}

internal val DesktopAppState.clearDesktopLogs: () -> Unit get() = {
    launchDiagnosticOperation {
        try {
            desktopLogStore.clear()
            withContext(Dispatchers.Main) {
                desktopLogEntries = emptyList()
                desktopLogError = null
            }
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Desktop", "Clear diagnostics", failure)
            withContext(Dispatchers.Main) {
                logErrorMessage.setResource("desktop_logs_clear_failed")
            }
        }
    }
}

/** UI-owned publication order: IO may finish before a much older tick resumes on Main. */
private fun DesktopAppState.publishTrafficHistory(read: DesktopTrafficHistoryRead): Boolean {
    if (read.revision < lastPublishedTrafficHistoryRevision) return false
    lastPublishedTrafficHistoryRevision = read.revision
    desktopTrafficSessions = read.sessions
    return true
}

internal fun DesktopAppState.publishTrafficHistoryUpdate(update: DesktopTrafficHistoryUpdate) {
    update.liveTraffic?.let { liveTraffic = it }
    if (update.historyRead?.let { publishTrafficHistory(it) } == false) return
    if (update.errorChanged) desktopTrafficStatsError = update.error
}

internal val DesktopAppState.deleteDesktopTrafficSession: (String) -> Unit get() = { id ->
    launchDiagnosticOperation {
        val result = runCatching {
            desktopTrafficStatsStore.deleteSession(id)
            desktopTrafficStatsStore.loadForPublication()
        }
        withContext(Dispatchers.Main) {
            result.onSuccess {
                if (publishTrafficHistory(it)) desktopTrafficStatsError = null
            }.onFailure {
                desktopTrafficStatsError = "Не удалось удалить сессию из истории статистики."
            }
        }
    }
}

internal val DesktopAppState.clearDesktopTrafficSessions: () -> Unit get() = {
    launchDiagnosticOperation {
        val result = runCatching {
            desktopTrafficStatsStore.clearCompleted()
            desktopTrafficStatsStore.loadForPublication()
        }
        withContext(Dispatchers.Main) {
            result.onSuccess {
                if (publishTrafficHistory(it)) desktopTrafficStatsError = null
            }.onFailure {
                desktopTrafficStatsError = "Не удалось очистить историю статистики."
            }
        }
    }
}

internal const val WARP_CATALOG_RECOVERY =
    "Не удалось прочитать каталог WARP. Восстановите резервную копию или переместите повреждённый файл " +
        "warp-profiles.json и перезапустите приложение."

internal fun DesktopAppState.warpCatalogUsable(): Boolean {
    if (!warpProfileStoreAvailable) warpProfileError = WARP_CATALOG_RECOVERY
    return warpProfileStoreAvailable
}

internal fun DesktopAppState.saveWarpProfiles(
    profiles: List<DesktopWarpProfileSlot>,
    afterPersist: () -> Unit = {},
): Boolean {
    if (!warpCatalogUsable()) return false
    return persistDesktopWarpProfiles(
        profiles = profiles,
        persist = warpProfileStore::save,
        commit = {
            warpProfiles = it
            warpProfileError = null
        },
        afterPersist = afterPersist,
        onFailure = { failure ->
            DesktopApplicationExceptionLogging.recordCaught("Desktop", "Save WARP profile", failure)
            warpProfileError = "Не удалось сохранить профиль WARP на устройстве."
        },
    )
}

// A manual row callback may outlive the catalog or the preference generation it was rendered for.
// Keep owned import/registration persistence separate from this UI action.
internal val DesktopAppState.selectManualWarpProfile: (String) -> Unit get() = select@{ id ->
    if (desktopBackupBusy || preferenceGenerationBlocked || !warpCatalogUsable()) return@select
    val snapshot = warpConnectionSnapshot
    val idle = snapshot.state == DesktopWarpConnection.State.STOPPED ||
        snapshot.state == DesktopWarpConnection.State.FAILED
    if (warpRegistrationInProgress || proxyConnectionSnapshot.sharedPolicyOwns("warp")) return@select
    if (!idle || warpSessionBusy) return@select
    if (warpProfiles.none { it.id == id }) return@select
    saveWarpProfileSelection(id)
}

internal fun DesktopAppState.saveWarpProfileSelection(id: String?, firstConnect: Boolean = false) {
    val updatedPreferences = userPreferences.copy(
        lastEngineId = WARP_ENGINE_ID,
        selectedServerId = id?.let { "$WARP_PROFILE_ID_PREFIX$it" },
    )
    try {
        preferencesStore.save(updatedPreferences)
        preferredWarpProfileId = id
        publishUserPreferences(updatedPreferences, firstWarpProfileId = id.takeIf { firstConnect })
        warpProfileError = null
    } catch (failure: Exception) {
        DesktopApplicationExceptionLogging.recordCaught("Desktop", "Save WARP profile selection", failure)
        warpProfileError = "Не удалось сохранить выбранный WARP-профиль в настройках ПК."
    }
}

internal suspend fun DesktopAppState.persistRegisteredWarpProfile(
    generatedProfile: DesktopWarpProfile,
    firstConnectCurrent: (() -> Boolean)? = null,
): DesktopWarpProfileSlot {
    suspend fun ensureCurrent() {
        currentCoroutineContext().ensureActive()
        if (firstConnectCurrent?.invoke() == false) throw CancellationException("WARP selection changed")
    }

    ensureCurrent()
    val firstConnect = firstConnectCurrent != null
    check(warpProfileStoreAvailable) { WARP_CATALOG_RECOVERY }
    val currentProfiles = warpProfiles
    check(!firstConnect || currentProfiles.isEmpty())
    val existing = currentProfiles.firstOrNull {
        it.profile.runtimeConfig() == generatedProfile.runtimeConfig()
    }
    val slot = existing ?: run {
        if (currentProfiles.size >= MAX_DESKTOP_WARP_PROFILES) {
            throw WarpProfileLimitException()
        }
        DesktopWarpProfileSlot(
            name = nextDesktopWarpProfileSlotName(currentProfiles),
            profile = generatedProfile,
        ).also { created ->
            val nextProfiles = currentProfiles + created
            // A committed catalog must reach the UI even if the registration is cancelled on the way back.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { warpProfileStore.save(nextProfiles) }
                if (firstConnect) publishFirstWarpProfile(created) else warpProfiles = nextProfiles
            }
            ensureCurrent()
        }
    }
    saveWarpProfileSelection(slot.id, firstConnect)
    check(userPreferences.selectedServerId == "$WARP_PROFILE_ID_PREFIX${slot.id}") {
        "Не удалось сохранить выбранный WARP-профиль на устройстве."
    }
    return slot
}

internal suspend fun DesktopAppState.registerAndSaveWarpProfile(
    onProgress: ((String) -> Unit)? = null,
): DesktopWarpProfileSlot =
    warpFirstConnect.register({ persistRegisteredWarpProfile(it) }, onProgress)

internal fun DesktopAppState.beginWarpRegistration() {
    warpRegistrationInProgress = true
    warpRegistrationProgress = null
    warpRegistrationCurrent = 0
    warpRegistrationTotal = 0
    warpProfileError = null
}

internal fun DesktopAppState.updateWarpRegistration(progress: String) {
    warpRegistrationProgress = progress
    warpRegistrationCurrent = progress.substringBefore('/').toIntOrNull() ?: 0
    warpRegistrationTotal = progress.substringAfter('/', "").substringBefore('/').toIntOrNull() ?: 0
}

internal fun DesktopAppState.finishWarpRegistration() {
    warpRegistrationInProgress = false
    warpRegistrationProgress = null
    warpRegistrationJob = null
    warpCooldownRemainingMs = warpAutoConfig.remainingCooldownMs()
}

internal class WarpProfileLimitException : IllegalStateException("Достигнут лимит сохранённых WARP-профилей.")

internal fun warpRegistrationErrorKey(failure: Throwable, publicGenerator: Boolean): String = when {
    failure is WarpProfileLimitException -> "desktop_operation_warp_limit"
    publicGenerator -> "desktop_operation_warp_public_registration_failed"
    else -> "desktop_operation_warp_registration_failed"
}

internal val DesktopAppState.generateWarpProfile: () -> Unit get() = {
    if (warpCatalogUsable() && !warpRegistrationInProgress && warpCooldownRemainingMs == 0L) {
        beginWarpRegistration()
        val registration = coroutineScope.launch {
            try {
                registerAndSaveWarpProfile(::updateWarpRegistration)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                recordDesktopFailure("WARP", "Profile registration failed", failure)
                DesktopApplicationExceptionLogging.recordCaught("Desktop", "Generate WARP profile", failure)
                warpProfileErrorMessage.setResource(warpRegistrationErrorKey(failure, false))
            }
        }
        warpRegistrationJob = registration
        // Cancellation can happen while launch is still queued, before its body has run.
        registration.invokeOnCompletion {
            SwingUtilities.invokeLater {
                if (warpRegistrationJob === registration) finishWarpRegistration()
            }
        }
    }
}

/** Public generator access happens only after the WARP screen's consent dialog is accepted. */
internal val DesktopAppState.generateWarpProfileFromCyberportal: (DesktopWarpGeneratorPreset) -> Unit
    get() = { preset ->
        if (warpCatalogUsable() && !warpRegistrationInProgress && warpCooldownRemainingMs == 0L) {
            beginWarpRegistration()
            val registration = coroutineScope.launch {
                try {
                    val generated = warpAutoConfig.generateFromCyberportal(preset).getOrThrow()
                    persistRegisteredWarpProfile(generated.profile)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    recordDesktopFailure("WARP", "Public profile generation failed", failure)
                    DesktopApplicationExceptionLogging.recordCaught("Desktop", "Generate public WARP profile", failure)
                    warpProfileErrorMessage.setResource(warpRegistrationErrorKey(failure, true))
                }
            }
            warpRegistrationJob = registration
            registration.invokeOnCompletion {
                SwingUtilities.invokeLater {
                    if (warpRegistrationJob === registration) finishWarpRegistration()
                }
            }
        }
    }

internal val DesktopAppState.cancelWarpProfileGeneration: () -> Unit get() = {
    warpRegistrationJob?.cancel()
}

internal val DesktopAppState.importSingboxProfile: () -> Boolean get() = { startSingboxProfileImport() }

internal fun DesktopAppState.startSingboxProfileImport(
    readGroupFile: (File) -> ByteArray = ::readDesktopSingboxGroupFile,
    read: (File) -> SingboxDesktopProfile = { SingboxDesktopProfile.read(it.toPath()) },
): Boolean {
    if (singboxProfileImportJob?.isActive == true || singboxProfileChangeBlocked()) return false
    val file = ui.chooseSingboxProfileFile(userPreferences.languageTag) ?: return false
    if (singboxProfileImportJob?.isActive == true || singboxProfileChangeBlocked()) return false
    if (file.extension.equals("txt", ignoreCase = true)) {
        startDesktopSingboxGroupFileImport(file, readGroupFile)
        return false
    }
    val originalProfile = profile
    val originalSelection = userPreferences.singboxSelectionId
    val originalEngine = userPreferences.lastEngineId
    singboxImportError = null
    profileSaveError = null
    singboxProfileImportJob = coroutineScope.launch(Dispatchers.Main) {
        val result = readDesktopProfileFile(file, read)
        // The rest of the application stays interactive while the selected file is read.
        if (profile !== originalProfile || userPreferences.singboxSelectionId != originalSelection) return@launch
        if (userPreferences.lastEngineId != originalEngine || singboxProfileChangeBlocked()) return@launch
        result.fold(
            onSuccess = {
                profile = it
                importedSingboxProfile = WeakReference(it)
            },
            onFailure = { failure ->
                if (failure is IllegalArgumentException) {
                    singboxImportError = failure.message ?: "Профиль sing-box не поддерживается."
                } else {
                    DesktopApplicationExceptionLogging.recordCaught("Desktop", "Read sing-box profile", failure)
                    singboxImportError = "Не удалось прочитать JSON-файл профиля."
                }
            },
        )
    }
    return true
}
