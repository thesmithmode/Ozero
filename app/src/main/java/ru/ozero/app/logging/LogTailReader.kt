package ru.ozero.app.logging

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal object LogTailReader {
    internal data class Window(val text: String, val mayHaveOmittedPrefix: Boolean)
    private data class FileWindow(val bytes: ByteArray, val omitted: Boolean)

    private val empty = ByteArray(0)

    fun read(current: File?, prev: File?): String =
        readOrEmpty(prev, "") { it.readText() } + readOrEmpty(current, "") { it.readText() }

    fun readTail(current: File?, prev: File?, maxBytes: Long, separateRecords: Boolean = false): String =
        window(current, prev, maxBytes, separateRecords, proveSparsePrefix = false).text

    fun window(
        current: File?,
        prev: File?,
        maxBytes: Long,
        separateRecords: Boolean,
        proveSparsePrefix: Boolean = false,
    ): Window {
        if (maxBytes <= 0) return Window("", false)
        val newest = tailOf(current, maxBytes, proveSparsePrefix)
        val older = tailOf(prev, maxBytes - newest.bytes.size, proveSparsePrefix)
        val joinRecords = separateRecords && older.bytes.isNotEmpty() && newest.bytes.isNotEmpty()
        val boundary = if (joinRecords && older.bytes.last() != '\n'.code.toByte()) "\n" else ""
        return Window(
            String(older.bytes, Charsets.UTF_8) + boundary + String(newest.bytes, Charsets.UTF_8),
            older.omitted || newest.omitted,
        )
    }

    private fun tailOf(file: File?, maxBytes: Long, proveSparsePrefix: Boolean): FileWindow {
        if (file == null) return FileWindow(empty, false)
        return try {
            if (!file.isFile) return FileWindow(empty, !definitelyAbsentOrDirectory(file))
            RandomAccessFile(file, "r").use { reader ->
                val length = reader.length()
                if (maxBytes <= 0) return FileWindow(empty, length > 0)
                val count = minOf(length, maxBytes, Int.MAX_VALUE.toLong()).toInt()
                val offset = length - count
                reader.seek(offset)
                val bytes = ByteArray(count).also(reader::readFully)
                val mayHaveOmittedPrefix =
                    offset > 0 && !(proveSparsePrefix && provesEmptyPrefix(reader, bytes, offset))
                FileWindow(bytes, mayHaveOmittedPrefix)
            }
        } catch (_: IOException) {
            FileWindow(empty, true)
        } catch (_: SecurityException) {
            FileWindow(empty, true)
        }
    }

    private fun definitelyAbsentOrDirectory(file: File): Boolean {
        if (file.isDirectory) return true
        val parent = file.absoluteFile.parentFile ?: return false
        return parent.list { _, name -> name == file.name }?.isEmpty() == true
    }

    /** A sparse legacy journal can start with NUL padding. Trust it only after reading the entire omitted prefix. */
    private fun provesEmptyPrefix(reader: RandomAccessFile, bytes: ByteArray, offset: Long): Boolean {
        if (offset > MAX_PADDING_CHECK || bytes.firstOrNull() != 0.toByte()) return false
        reader.seek(0)
        val buffer = ByteArray(8_192)
        var remaining = offset
        while (remaining > 0) {
            val count = minOf(remaining, buffer.size.toLong()).toInt()
            reader.readFully(buffer, 0, count)
            if ((0 until count).any { buffer[it] != 0.toByte() }) return false
            remaining -= count
        }
        return true
    }

    private const val MAX_PADDING_CHECK = 5_000_000L

    private inline fun <T> readOrEmpty(file: File?, fallback: T, read: (File) -> T): T = try {
        if (file?.isFile == true) read(file) else fallback
    } catch (_: IOException) {
        // Rotation or clear may remove a file between the metadata check and the read.
        fallback
    } catch (_: SecurityException) {
        fallback
    }
}
