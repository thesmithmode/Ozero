package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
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
        .flatMap { it.profiles }.distinctBy(DesktopSubscriptionProfile::id)
    if (targets.isEmpty()) return
    val ipv6Enabled = userPreferences.ipv6Enabled
    val timeout = userPreferences.singboxProbeTimeoutSeconds
    val validIds = groups.flatMap { it.profiles }.mapTo(HashSet(), DesktopSubscriptionProfile::id)
    val reservation = engineSwitch.reserveIdleProbe() ?: return
    singboxProbeReservation = reservation
    val generation = ++singboxProbeGeneration
    singboxProbeResults = if (singboxProbeIpv6 == ipv6Enabled) {
        singboxProbeResults.filterKeys { it in validIds }
    } else {
        emptyMap()
    }
    singboxProbeIpv6 = ipv6Enabled
    singboxProbePendingIds = targets.mapTo(HashSet(), DesktopSubscriptionProfile::id)
    singboxProbeTotal = targets.size
    singboxProbeError = null
    singboxProbeRunning = true
    singboxProbeJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
        try {
            runInterruptible(Dispatchers.IO) {
                singboxServerProbe.run(targets, ipv6Enabled, timeout) { results ->
                    SwingUtilities.invokeLater {
                        if (generation == singboxProbeGeneration && userPreferences.ipv6Enabled == ipv6Enabled) {
                            singboxProbeResults = singboxProbeResults + results
                            singboxProbePendingIds = singboxProbePendingIds - results.keys
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            singboxProbeError = failure.message ?: "Не удалось проверить серверы sing-box."
        }
    }
    singboxProbeJob?.invokeOnCompletion {
        // Also runs if the coroutine was cancelled before its body entered.
        SwingUtilities.invokeLater { finishSingboxProbe(generation, reservation) }
    }
    singboxProbeJob?.start()
}

private fun DesktopAppState.finishSingboxProbe(generation: Long, reservation: AutoCloseable) {
    if (generation != singboxProbeGeneration || singboxProbeReservation !== reservation) return
    singboxProbeCleanupPending = singboxServerProbe.busy
    if (!singboxProbeCleanupPending) {
        reservation.close()
        singboxProbeReservation = null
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
                singboxProbeError = "Не удалось остановить тестовый sing-box. Повторите остановку."
            }
        }
        singboxProbeJob?.invokeOnCompletion {
            SwingUtilities.invokeLater {
                if (generation == singboxProbeGeneration && singboxProbeReservation === reservation) {
                    finishSingboxProbe(generation, reservation)
                    if (!singboxProbeCleanupPending) singboxProbeError = null
                }
            }
        }
        singboxProbeJob?.start()
    }
}

internal fun DesktopAppState.saveSingboxProbeTimeout(seconds: Int) {
    if (seconds !in 1..10 || userPreferences.singboxProbeTimeoutSeconds == seconds) return
    if (settingsChangeBlocked || desktopBackupRestoring || subscriptionCatalogCommitting) return
    savePreferenceChange(
        userPreferences.copy(singboxProbeTimeoutSeconds = seconds),
        "Не удалось сохранить таймаут проверки sing-box.",
    )
}
