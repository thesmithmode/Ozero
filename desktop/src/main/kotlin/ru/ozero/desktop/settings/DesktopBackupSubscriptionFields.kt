package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONObject

/** Strict primitive decoding for subscription records in a backup. */
internal object DesktopBackupSubscriptionFields {
    fun requiredString(value: JSONObject, key: String): String = value.opt(key) as? String
        ?: throw IOException("Backup subscription string is invalid")

    fun requiredBoolean(value: JSONObject, key: String): Boolean = value.opt(key) as? Boolean
        ?: throw IOException("Backup subscription boolean is invalid")

    fun requiredInt(value: JSONObject, key: String): Int = exactLong(value, key).let {
        if (it < Int.MIN_VALUE || it > Int.MAX_VALUE) throw IOException("Backup subscription number is invalid")
        it.toInt()
    }

    fun requiredLong(value: JSONObject, key: String): Long = exactLong(value, key)

    private fun exactLong(value: JSONObject, key: String): Long {
        val number = value.opt(key) as? Number ?: throw IOException("Backup subscription number is invalid")
        return number.toString().toLongOrNull()
            ?: throw IOException("Backup subscription number is invalid")
    }
}
