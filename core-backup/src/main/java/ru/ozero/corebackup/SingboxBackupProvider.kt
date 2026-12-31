package ru.ozero.corebackup

import org.json.JSONArray
import org.json.JSONObject

/** Kept behind the same encrypted export path as the other credential-bearing engine sections. */
data class BackupSingbox(val json: String) {
    companion object {
        fun group(
            id: Long, name: String, url: String, builtIn: Boolean, autoUpdate: Boolean,
            delay: Int, whenConnected: Boolean, profiles: JSONArray,
        ): JSONObject = JSONObject().put("id", id).put("name", name).put("url", url)
            .put("builtIn", builtIn).put("autoUpdate", autoUpdate)
            .put("delay", delay).put("whenConnected", whenConnected).put("profiles", profiles)
    }

    override fun toString(): String = "BackupSingbox(redacted)"
}

interface SingboxBackupProvider {
    suspend fun export(): BackupSingbox?
    suspend fun restore(data: BackupSingbox)

    /** Prepare and validate the restore before the caller changes settings that support it. */
    suspend fun prepareRestore(data: BackupSingbox): suspend () -> Unit = { restore(data) }
}
