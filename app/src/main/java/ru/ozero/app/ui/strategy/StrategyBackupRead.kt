package ru.ozero.app.ui.strategy

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONTokener

/** Read portable local metadata without silently treating an unreadable source as an empty list. */
internal fun readStrategyBackupArray(file: File): JSONArray? {
    if (!file.exists()) {
        // File.exists() alone also returns false for inaccessible paths. Only a
        // readable parent that really lacks this entry establishes absence.
        val entries = file.parentFile?.list() ?: throw IOException("Cannot read local backup source")
        if (file.name !in entries) return null
    }
    if (!file.isFile) throw IOException("Cannot read local backup source")
    return decodeStrategyBackupArray(file.readBytes())
}

internal fun decodeStrategyBackupArray(bytes: ByteArray): JSONArray {
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    require('\u0000' !in text)
    val tokener = JSONTokener(text)
    val array = tokener.nextValue() as? JSONArray ?: throw IOException("Invalid local backup source")
    require(tokener.nextClean() == '\u0000')
    return array
}
