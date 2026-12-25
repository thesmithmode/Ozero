package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.byedpi.ByeDpiStrategyScanUnavailable
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyHistory
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCatalog
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopSavedByeDpiStrategies
import ru.ozero.desktop.settings.DesktopStrings

private const val BYEDPI_PROBE_BUSY_MESSAGE =
    "Идёт подбор стратегий ByeDPI. Остановите его перед подключением VPN."

internal val DesktopAppState.byeDpiStrategyBlocksConnection: Boolean
    get() = byeDpiStrategyState.running || byeDpiStrategyState.cleanupPending || byeDpiStrategyScan.busy

internal val DesktopAppState.desktopProbeBlocksConnection: Boolean
    get() = singboxProbeBlocksConnection || byeDpiStrategyBlocksConnection

internal val DesktopAppState.desktopProbeBusyMessage: String
    get() = if (byeDpiStrategyBlocksConnection) BYEDPI_PROBE_BUSY_MESSAGE else SINGBOX_PROBE_BUSY_MESSAGE

/** Load historical results without overwriting a scan that started while the file was being read. */
internal suspend fun DesktopAppState.loadByeDpiStrategyHistory(explicit: Boolean = false) {
    val before = byeDpiStrategyState
    if (byeDpiStrategyBlocksConnection) return
    if (!explicit && (byeDpiStrategyHistoryChecked || before.groupId != null)) return
    val loaded = try {
        withContext(Dispatchers.IO) { byeDpiStrategyHistoryStore.load() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        if (byeDpiStrategyState === before) {
            byeDpiStrategyState = before.copy(historyWarning = DesktopByeDpiStrategyState.HistoryWarning.READ_FAILED)
        }
        byeDpiStrategyHistoryChecked = true
        return
    }
    byeDpiStrategyHistoryChecked = true
    if (byeDpiStrategyState !== before || byeDpiStrategyBlocksConnection) return
    if (loaded == null) {
        if (explicit) {
            byeDpiStrategyState = before.copy(historyWarning = DesktopByeDpiStrategyState.HistoryWarning.NO_SAVED_SCAN)
        }
        return
    }
    val groupName = DesktopByeDpiStrategyCatalog.selectedGroup(loaded.groupId)?.name ?: return
    byeDpiStrategyState = DesktopByeDpiStrategyState(
        groupName = groupName, groupId = loaded.groupId,
        completedAtMillis = loaded.completedAtMillis, total = loaded.results.size, results = loaded.results,
    )
}

internal fun DesktopAppState.showPreviousByeDpiStrategyHistory() {
    coroutineScope.launch { loadByeDpiStrategyHistory(explicit = true) }
}

internal fun DesktopAppState.startByeDpiStrategyProbe(groupId: String) {
    if (desktopBackupRecoveryRequired || !byeDpiCapabilities.availableForFullTunnel) return
    if (desktopProbeBlocksConnection || cachedSingboxSelectionBlocked(includeLive = true)) return
    if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) return
    val group = try {
        DesktopByeDpiStrategyCatalog.selectedGroup(groupId)
    } catch (_: Exception) {
        val language = DesktopStrings.resolveTag(userPreferences.languageTag)
        byeDpiStrategyState = byeDpiStrategyState.copy(
            error = DesktopStrings.get("desktop_bye_strategy_assets_missing", language),
        )
        return
    } ?: return
    val reservation = engineSwitch.reserveIdleProbe() ?: return
    byeDpiStrategyReservation = reservation
    byeDpiStrategyState = DesktopByeDpiStrategyState(running = true, groupName = group.name, groupId = groupId)
    byeDpiStrategyJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
        try {
            runInterruptible(Dispatchers.IO) {
                val candidates = DesktopByeDpiStrategyCatalog.candidates()
                SwingUtilities.invokeLater {
                    if (byeDpiStrategyReservation === reservation) {
                        byeDpiStrategyState = byeDpiStrategyState.copy(total = candidates.size)
                    }
                }
                val measured = mutableListOf<DesktopByeDpiStrategyResult>()
                byeDpiStrategyScan.run(candidates, group.domains, timeoutSeconds = 5) { result ->
                    measured += result
                    SwingUtilities.invokeLater {
                        if (byeDpiStrategyReservation === reservation) {
                            byeDpiStrategyState =
                                byeDpiStrategyState.copy(results = byeDpiStrategyState.results + result)
                        }
                    }
                }
                if (measured.size == candidates.size) {
                    saveCompletedByeDpiStrategyHistory(reservation, groupId, measured)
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

private fun DesktopAppState.saveCompletedByeDpiStrategyHistory(
    reservation: AutoCloseable,
    groupId: String,
    measured: List<DesktopByeDpiStrategyResult>,
) {
    val snapshot = DesktopByeDpiStrategyHistory(groupId, System.currentTimeMillis(), measured.toList())
    val saved = runCatching { byeDpiStrategyHistoryStore.save(snapshot) }.isSuccess
    SwingUtilities.invokeLater {
        if (byeDpiStrategyReservation === reservation) {
            byeDpiStrategyHistoryChecked = true
            byeDpiStrategyState = byeDpiStrategyState.copy(
                completedAtMillis = snapshot.completedAtMillis,
                historyWarning = if (saved) null else DesktopByeDpiStrategyState.HistoryWarning.SAVE_FAILED,
            )
        }
    }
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
    if (desktopProbeBlocksConnection || settingsChangeBlocked) return
    if (result !in byeDpiStrategyState.results || result.successfulSites == 0) return
    val arguments = result.candidate.arguments ?: return
    if (!saveStrategySettings { it.copy(args = arguments, useUiMode = false) }) {
        byeDpiStrategyState = byeDpiStrategyState.copy(error = "Не удалось сохранить стратегию ByeDPI.")
    }
}

internal fun DesktopAppState.editByeDpiSavedStrategy(id: String?, name: String, arguments: String): Boolean =
    saveStrategySettings {
        it.copy(savedStrategies = DesktopSavedByeDpiStrategies.edit(it.savedStrategies, id, name, arguments))
    }

internal fun DesktopAppState.pinByeDpiSavedStrategy(id: String, pinned: Boolean): Boolean =
    saveStrategySettings { settings ->
        settings.copy(
            savedStrategies = settings.savedStrategies.map {
                if (it.id == id) it.copy(pinned = pinned) else it
            }
        )
    }

internal fun DesktopAppState.deleteByeDpiSavedStrategy(id: String): Boolean =
    saveStrategySettings { settings ->
        settings.copy(savedStrategies = settings.savedStrategies.filterNot { it.id == id })
    }

internal fun DesktopAppState.applyByeDpiSavedStrategy(id: String): Boolean =
    saveStrategySettings { settings ->
        settings.copy(args = settings.savedStrategies.single { it.id == id }.args, useUiMode = false)
    }

private fun DesktopAppState.saveStrategySettings(update: (DesktopByeDpiSettings) -> DesktopByeDpiSettings): Boolean {
    if (desktopProbeBlocksConnection || settingsChangeBlocked || cachedSingboxSelectionBlocked(includeLive = true)) {
        return false
    }
    val current = byeDpiSettings
    return runCatching {
        val updated = update(current)
        if (updated != current) byeDpiSettingsStore.save(updated)
        byeDpiSettings = updated
        byeDpiSettingsError = null
        byeDpiStrategyState = byeDpiStrategyState.copy(error = null)
    }.isSuccess
}
