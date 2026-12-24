package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.byedpi.ByeDpiStrategyScanUnavailable
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCatalog
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult

internal data class DesktopByeDpiStrategyState(
    val running: Boolean = false,
    val cleanupPending: Boolean = false,
    val groupName: String? = null,
    val total: Int = 0,
    val results: List<DesktopByeDpiStrategyResult> = emptyList(),
    val error: String? = null,
)

private const val BYEDPI_PROBE_BUSY_MESSAGE =
    "Идёт подбор стратегий ByeDPI. Остановите его перед подключением VPN."

internal val DesktopAppState.byeDpiStrategyBlocksConnection: Boolean
    get() = byeDpiStrategyState.running || byeDpiStrategyState.cleanupPending || byeDpiStrategyScan.busy

internal val DesktopAppState.desktopProbeBlocksConnection: Boolean
    get() = singboxProbeBlocksConnection || byeDpiStrategyBlocksConnection

internal val DesktopAppState.desktopProbeBusyMessage: String
    get() = if (byeDpiStrategyBlocksConnection) BYEDPI_PROBE_BUSY_MESSAGE else SINGBOX_PROBE_BUSY_MESSAGE

internal fun DesktopAppState.startByeDpiStrategyProbe(groupId: String) {
    if (desktopBackupRecoveryRequired ||
        desktopProbeBlocksConnection ||
        cachedSingboxSelectionBlocked(includeLive = true) ||
        !byeDpiCapabilities.availableForFullTunnel
    ) {
        return
    }
    if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) return
    val groupName = DesktopByeDpiStrategyCatalog.choices.firstOrNull { it.first == groupId }?.second ?: return
    val reservation = engineSwitch.reserveIdleProbe() ?: return
    byeDpiStrategyReservation = reservation
    byeDpiStrategyState = DesktopByeDpiStrategyState(running = true, groupName = groupName)
    byeDpiStrategyJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
        try {
            runInterruptible(Dispatchers.IO) {
                val candidates = DesktopByeDpiStrategyCatalog.candidates()
                val hosts = DesktopByeDpiStrategyCatalog.domainLists().first { it.id == groupId }.domains
                SwingUtilities.invokeLater {
                    if (byeDpiStrategyReservation === reservation) {
                        byeDpiStrategyState = byeDpiStrategyState.copy(total = candidates.size)
                    }
                }
                byeDpiStrategyScan.run(candidates, hosts, timeoutSeconds = 5) { result ->
                    SwingUtilities.invokeLater {
                        if (byeDpiStrategyReservation === reservation) {
                            byeDpiStrategyState =
                                byeDpiStrategyState.copy(results = byeDpiStrategyState.results + result)
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unavailable: ByeDpiStrategyScanUnavailable) {
            val message = when (unavailable.reason) {
                ByeDpiStrategyScanUnavailable.Reason.FOREIGN_OR_UNKNOWN_VPN ->
                    "Обнаружен сторонний VPN или не удалось проверить сетевые маршруты. Подбор отменён."
                ByeDpiStrategyScanUnavailable.Reason.NO_RESOLVED_SITES ->
                    "DNS не смог разрешить ни один выбранный сайт. Ни одна стратегия не была запущена."
            }
            byeDpiStrategyState = byeDpiStrategyState.copy(error = message)
        } catch (_: Exception) {
            byeDpiStrategyState = byeDpiStrategyState.copy(error = "Не удалось завершить подбор стратегий ByeDPI.")
        }
    }
    byeDpiStrategyJob?.invokeOnCompletion {
        SwingUtilities.invokeLater { finishByeDpiStrategyProbe(reservation) }
    }
    byeDpiStrategyJob?.start()
}

private fun DesktopAppState.finishByeDpiStrategyProbe(reservation: AutoCloseable) {
    if (byeDpiStrategyReservation !== reservation) return
    val pending = byeDpiStrategyScan.busy
    if (!pending) {
        reservation.close()
        byeDpiStrategyReservation = null
    }
    byeDpiStrategyState = byeDpiStrategyState.copy(running = false, cleanupPending = pending)
    byeDpiStrategyJob = null
}

internal fun DesktopAppState.stopByeDpiStrategyProbe() {
    if (byeDpiStrategyState.running) {
        // If a worker owns the scan it already interrupted its blocking operation.
        // A second coroutine interrupt could arrive while that worker closes its lease.
        if (!byeDpiStrategyScan.cancel()) byeDpiStrategyJob?.cancel()
    } else if (byeDpiStrategyState.cleanupPending) {
        val reservation = checkNotNull(byeDpiStrategyReservation)
        byeDpiStrategyState = byeDpiStrategyState.copy(running = true)
        byeDpiStrategyJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(Dispatchers.IO) { byeDpiStrategyScan.retryCleanup() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                byeDpiStrategyState = byeDpiStrategyState.copy(error = "Не удалось остановить тестовый ByeDPI.")
            }
        }
        byeDpiStrategyJob?.invokeOnCompletion {
            SwingUtilities.invokeLater { finishByeDpiStrategyProbe(reservation) }
        }
        byeDpiStrategyJob?.start()
    }
}

internal fun DesktopAppState.applyByeDpiStrategyResult(result: DesktopByeDpiStrategyResult) {
    if (desktopProbeBlocksConnection ||
        settingsChangeBlocked ||
        result !in byeDpiStrategyState.results ||
        result.successfulSites == 0
    ) {
        return
    }
    val arguments = result.candidate.arguments ?: return
    val updated = byeDpiSettings.copy(args = arguments)
    runCatching { byeDpiSettingsStore.save(updated) }
        .onSuccess {
            byeDpiSettings = updated
            byeDpiSettingsError = null
            byeDpiStrategyState = byeDpiStrategyState.copy(error = null)
        }
        .onFailure { byeDpiStrategyState = byeDpiStrategyState.copy(error = "Не удалось сохранить стратегию ByeDPI.") }
}
