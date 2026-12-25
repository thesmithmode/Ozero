package ru.ozero.app.di

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import ru.ozero.app.ui.strategy.DomainList
import ru.ozero.app.ui.strategy.DomainListStore
import ru.ozero.app.ui.strategy.PreparedStrategyBackupWrite
import ru.ozero.app.ui.strategy.SavedStrategy
import ru.ozero.app.ui.strategy.SavedStrategyStore
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.app.ui.strategy.StrategyTestSettingsStore
import ru.ozero.corebackup.BackupDomainList
import ru.ozero.corebackup.BackupSavedStrategy
import ru.ozero.corebackup.BackupStrategy
import ru.ozero.corebackup.BackupStrategySettings
import ru.ozero.corebackup.StrategyBackupProvider

class StrategyBackupProviderImpl @JvmOverloads constructor(
    private val settingsStore: StrategyTestSettingsStore,
    private val domainListStore: DomainListStore,
    private val savedStrategyStore: SavedStrategyStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : StrategyBackupProvider {

    private val importMutex = Mutex()

    override suspend fun export(): BackupStrategy = withContext(ioDispatcher) {
        val s = readForExport("strategy settings", settingsStore::loadForBackup)
        val domainLists = readForExport("domain lists", domainListStore::loadForBackup)
        val savedStrategies = readForExport("saved strategies", savedStrategyStore::loadForBackup)
        BackupStrategy(
            settings = BackupStrategySettings(
                requestsPerDomain = s.requestsPerDomain,
                concurrentLimit = s.concurrentLimit,
                timeoutSeconds = s.timeoutSeconds,
                delayBetweenMs = s.delayBetweenMs,
                useCustomStrategies = s.useCustomStrategies,
                customStrategies = s.customStrategies.ifBlank { null },
                evolutionMode = s.evolutionMode,
                evolutionPopulationSize = s.evolutionPopulationSize,
                evolutionMaxGenerations = s.evolutionMaxGenerations,
                evolutionMutationRate = s.evolutionMutationRate,
                evolutionEliteCount = s.evolutionEliteCount,
                evolutionTargetFitness = s.evolutionTargetFitness,
            ),
            domainLists = domainLists.map { it.toBackup() },
            savedStrategies = savedStrategies.map { it.toBackup() },
        )
    }

    private inline fun <T> readForExport(section: String, read: () -> T): T = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // The UI displays this message. Do not disclose source paths or stored values.
        throw IOException("Cannot read local $section for backup")
    }

    override suspend fun importWithCommit(strategy: BackupStrategy, commit: suspend () -> Unit) = importMutex.withLock {
        currentCoroutineContext().ensureActive()
        val attempted = mutableListOf<PreparedStrategyBackupWrite>()
        try {
            // These stores have synchronous commits and file synchronization. Keep the
            // caller responsive, and retain every attempted owner across dispatch/cancel.
            withContext(ioDispatcher) {
                for (write in prepareWrites(strategy)) {
                    currentCoroutineContext().ensureActive()
                    attempted += write
                    write.write()
                }
            }
            currentCoroutineContext().ensureActive()
            commit()
        } catch (failure: Exception) {
            // Keep the result observable in a cancelled caller. Returning directly
            // from a different dispatcher would allow prompt cancellation to discard it.
            val rollbackFailed = withContext(NonCancellable) {
                withContext(ioDispatcher) { rollbackWrites(attempted) }
            }
            if (rollbackFailed) throw StrategyBackupRollbackException()
            throw failure
        }
    }

    private fun rollbackWrites(attempted: List<PreparedStrategyBackupWrite>): Boolean {
        var failed = false
        for (write in attempted.asReversed()) {
            if (runCatching { write.rollback() }.isFailure) failed = true
        }
        return failed
    }

    private fun prepareWrites(strategy: BackupStrategy): List<PreparedStrategyBackupWrite> = buildList {
        strategy.settings?.let { settings ->
            add(settingsStore.prepareBackupWrite { current -> current.merge(settings) })
        }
        if (strategy.domainLists.isNotEmpty()) {
            add(domainListStore.prepareBackupWrite(strategy.domainLists.map { it.toDomain() }))
        }
        if (strategy.savedStrategies.isNotEmpty()) {
            add(savedStrategyStore.prepareBackupWrite(strategy.savedStrategies.map { it.toSaved() }))
        }
    }

    private fun StrategyTestSettings.merge(ss: BackupStrategySettings): StrategyTestSettings =
        copy(
            requestsPerDomain = ss.requestsPerDomain ?: requestsPerDomain,
            concurrentLimit = ss.concurrentLimit ?: concurrentLimit,
            timeoutSeconds = ss.timeoutSeconds ?: timeoutSeconds,
            delayBetweenMs = ss.delayBetweenMs ?: delayBetweenMs,
            useCustomStrategies = ss.useCustomStrategies ?: useCustomStrategies,
            customStrategies = ss.customStrategies ?: customStrategies,
            evolutionMode = ss.evolutionMode ?: evolutionMode,
            evolutionPopulationSize = ss.evolutionPopulationSize ?: evolutionPopulationSize,
            evolutionMaxGenerations = ss.evolutionMaxGenerations ?: evolutionMaxGenerations,
            evolutionMutationRate = ss.evolutionMutationRate ?: evolutionMutationRate,
            evolutionEliteCount = ss.evolutionEliteCount ?: evolutionEliteCount,
            evolutionTargetFitness = ss.evolutionTargetFitness ?: evolutionTargetFitness,
        ).normalized()

    private fun DomainList.toBackup() = BackupDomainList(
        id = id, name = name, domains = domains, isActive = isActive, isBuiltIn = isBuiltIn,
    )

    private fun SavedStrategy.toBackup() = BackupSavedStrategy(
        id = id, command = command, name = name, isPinned = isPinned,
    )

    private fun BackupDomainList.toDomain() = DomainList(
        id = id, name = name, domains = domains, isActive = isActive, isBuiltIn = isBuiltIn,
    )

    private fun BackupSavedStrategy.toSaved() = SavedStrategy(
        id = id, command = command, name = name, isPinned = isPinned,
    )
}

class StrategyBackupRollbackException : IOException("Не удалось восстановить прежние локальные данные подбора.")
