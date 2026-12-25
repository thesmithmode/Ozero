package ru.ozero.corebackup

interface StrategyBackupProvider {
    suspend fun export(): BackupStrategy

    suspend fun import(strategy: BackupStrategy) = importWithCommit(strategy) {}

    /**
     * Restore the selected local strategy data, then commit the caller's local settings.
     * If either step fails, restore the exact prior strategy state before propagating the
     * failure. Report an unsuccessful rollback rather than pretending the import succeeded.
     */
    suspend fun importWithCommit(strategy: BackupStrategy, commit: suspend () -> Unit)
}
