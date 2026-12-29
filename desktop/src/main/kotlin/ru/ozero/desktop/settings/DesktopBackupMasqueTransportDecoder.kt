package ru.ozero.desktop.settings

import org.json.JSONObject
import ru.ozero.desktop.engines.masque.MasqueTransport
import java.io.IOException

internal object DesktopBackupMasqueTransportDecoder {
    fun decode(root: JSONObject, version: Int, masqueFields: JSONObject?, categories: Set<BackupCategory>): String =
        if (version >= ROUTING_VERSION) {
            val value = root.opt("masqueTransport") as? String
                ?: throw IOException("Backup MASQUE transport is invalid")
            when {
                masqueFields != null && value == masqueFields.getString("transport") -> value
                masqueFields == null && value == MasqueTransport.AUTO.name -> value
                else -> standalone(root, categories)
            }
        } else if (version == STANDALONE_TRANSPORT_VERSION) {
            standalone(root, categories)
        } else {
            masqueFields?.getString("transport") ?: MasqueTransport.AUTO.name
        }

    private fun standalone(root: JSONObject, categories: Set<BackupCategory>): String {
        val raw = root.opt("masqueTransport") as? String
        if (!root.isNull("masqueProfile") ||
            BackupCategory.MASQUE !in categories ||
            raw !in setOf(MasqueTransport.H2.name, MasqueTransport.H3.name)
        ) {
            throw IOException("Backup standalone MASQUE transport is invalid")
        }
        return requireNotNull(raw)
    }
}
