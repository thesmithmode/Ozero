package ru.ozero.corebackup

/** Kept behind the same encrypted export path as the other credential-bearing engine sections. */
data class BackupSingbox(val json: String) {
    override fun toString(): String = "BackupSingbox(redacted)"
}

interface SingboxBackupProvider {
    suspend fun export(): BackupSingbox?
    suspend fun restore(data: BackupSingbox)
}
