package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult
import ru.ozero.desktop.settings.DesktopSubscriptionProfile

internal const val SINGBOX_PROBE_BUSY_MESSAGE =
    "Идёт проверка серверов sing-box. Остановите её перед подключением VPN."

internal val DesktopAppState.singboxProbeBlocksConnection: Boolean
    get() = singboxProbeRunning || singboxProbeCleanupPending || singboxServerProbe.busy

internal fun DesktopAppState.startSingboxServerProbe(groupId: String? = null) {
    if (singboxProbeBlocksConnection || cachedSingboxSelectionBlocked(includeLive = true)) return
    if (desktopBackupRecoveryRequired || refreshingSubscriptionId != null || !subscriptionStoreAvailable) return
    val groups = subscriptionGroups
    val targets = groups.filter { groupId == null || it.id == groupId }
        .flatMap { group -> group.profiles.map { group.id to it } }.distinctBy { it.second.id }
    if (targets.isEmpty()) return
    val ipv6Enabled = userPreferences.ipv6Enabled
    val timeout = userPreferences.singboxProbeTimeoutSeconds
    val validIds = groups.flatMap { it.profiles }.mapTo(HashSet(), DesktopSubscriptionProfile::id)
    val reservation = engineSwitch.reserveIdleProbe() ?: return
    singboxProbeReservation = reservation
    val generation = ++singboxProbeGeneration
    val configuration = autoHistory.revision()
    singboxProbeResults = if (singboxProbeIpv6 == ipv6Enabled) {
        singboxProbeResults.filterKeys { it in validIds }
    } else {
        emptyMap()
    }
    singboxProbeIpv6 = ipv6Enabled
    singboxProbePendingIds = targets.mapTo(HashSet()) { it.second.id }
    singboxProbeTotal = targets.size
    singboxProbeError = null
    singboxProbeRunning = true
    singboxProbeJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
        try {
            singboxCandidateMemory.scan(targets, ipv6Enabled, current = {
                generation == singboxProbeGeneration &&
                    autoHistory.isCurrent(configuration) &&
                    subscriptionGroups === groups &&
                    userPreferences.ipv6Enabled == ipv6Enabled
            }) { record ->
                singboxServerProbe.run(targets.map { it.second }, ipv6Enabled, timeout) { results ->
                    record(results)
                    SwingUtilities.invokeLater {
                        applySingboxProbeResults(generation, ipv6Enabled, results)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reportSingboxProbeFailure(failure)
        }
    }
    singboxProbeJob?.invokeOnCompletion {
        // Also runs if the coroutine was cancelled before its body entered.
        SwingUtilities.invokeLater { finishSingboxProbe(generation, reservation) }
    }
    singboxProbeJob?.start()
}

private fun DesktopAppState.applySingboxProbeResults(
    generation: Long,
    ipv6Enabled: Boolean,
    results: Map<String, DesktopServerProbeResult>,
) {
    if (generation == singboxProbeGeneration && userPreferences.ipv6Enabled == ipv6Enabled) {
        singboxProbeResults = singboxProbeResults + results
        singboxProbePendingIds = singboxProbePendingIds - results.keys
    }
}

private fun DesktopAppState.reportSingboxProbeFailure(failure: Exception) {
    if (singboxServerProbe.busy) {
        singboxProbeErrorMessage.setResource("desktop_operation_singbox_stop_failed")
    } else {
        singboxProbeError = failure.message ?: "Не удалось проверить серверы sing-box."
    }
}

private fun DesktopAppState.finishSingboxProbe(generation: Long, reservation: AutoCloseable) {
    if (generation != singboxProbeGeneration || singboxProbeReservation !== reservation) return
    singboxProbeCleanupPending = singboxServerProbe.busy
    if (!singboxProbeCleanupPending) {
        reservation.close()
        singboxProbeReservation = null
        singboxProbeErrorMessage.clearResource("desktop_operation_singbox_stop_failed")
    } else {
        singboxServerProbe.whenIdle {
            SwingUtilities.invokeLater { finishSingboxProbe(generation, reservation) }
        }
    }
    singboxProbeRunning = false
    singboxProbePendingIds = emptySet()
    singboxProbeJob = null
}

internal fun DesktopAppState.stopSingboxServerProbe() {
    if (singboxProbeRunning) {
        // Only interrupt the coroutine directly before the scanner has claimed ownership.
        if (!singboxServerProbe.cancel()) singboxProbeJob?.cancel()
    } else if (singboxProbeCleanupPending) {
        val reservation = checkNotNull(singboxProbeReservation)
        val generation = singboxProbeGeneration
        singboxProbeRunning = true
        singboxProbeJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(Dispatchers.IO) { singboxServerProbe.retryCleanup() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                singboxProbeErrorMessage.setResource("desktop_operation_singbox_stop_failed")
            }
        }
        singboxProbeJob?.invokeOnCompletion {
            SwingUtilities.invokeLater {
                if (generation == singboxProbeGeneration && singboxProbeReservation === reservation) {
                    finishSingboxProbe(generation, reservation)
                }
            }
        }
        singboxProbeJob?.start()
    }
}

internal fun DesktopAppState.saveSingboxProbeTimeout(seconds: Int) {
    if (seconds !in 1..10) return
    if (!preferencesStore.initialReadFailed && userPreferences.singboxProbeTimeoutSeconds == seconds) return
    if (settingsChangeBlocked || desktopBackupRestoring || subscriptionCatalogCommitting) return
    saveLocalizedPreferenceChange(
        { it.copy(singboxProbeTimeoutSeconds = seconds) },
        "desktop_pref_probe",
    )
}
