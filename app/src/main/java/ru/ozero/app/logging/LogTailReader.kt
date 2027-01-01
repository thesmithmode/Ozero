package ru.ozero.app.logging

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal object LogTailReader {
    private val empty = ByteArray(0)

    fun read(current: File?, prev: File?): String =
        readOrEmpty(prev, "") { it.readText() } + readOrEmpty(current, "") { it.readText() }

    fun readTail(current: File?, prev: File?, maxBytes: Long, separateRecords: Boolean = false): String {
        if (maxBytes <= 0) return ""
        val newest = tailOf(current, maxBytes)
        val older = tailOf(prev, maxBytes - newest.size)
        val joinsRecords = separateRecords && older.isNotEmpty() && newest.isNotEmpty()
        val boundary = if (joinsRecords && older.last() != '\n'.code.toByte()) "\n" else ""
        return String(older, Charsets.UTF_8) + boundary + String(newest, Charsets.UTF_8)
    }

    private fun tailOf(file: File?, maxBytes: Long): ByteArray {
        if (maxBytes <= 0) return empty
        return readOrEmpty(file, empty) { path ->
            RandomAccessFile(path, "r").use { reader ->
                val length = reader.length()
                val count = minOf(length, maxBytes, Int.MAX_VALUE.toLong()).toInt()
                reader.seek(length - count)
                ByteArray(count).also(reader::readFully)
            }
        }
    }

    private inline fun <T> readOrEmpty(file: File?, fallback: T, read: (File) -> T): T = try {
        if (file?.isFile == true) read(file) else fallback
    } catch (_: IOException) {
        // Rotation or clear may remove a file between the metadata check and the read.
        fallback
    } catch (_: SecurityException) {
        fallback
    }
}
