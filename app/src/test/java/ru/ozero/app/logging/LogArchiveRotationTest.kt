package ru.ozero.app.logging

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogArchiveRotationTest {

    @TempDir lateinit var dir: File

    @Test
    fun anotherRotatorCanFinishAfterTheFirstSizeCheckWithoutLosingItsArchive() {
        val current = File(dir, "ozero.log")
        val archived = File(dir, "ozero.log.prev")
        makeLarge(current)
        var firstStat = true
        val delayed = object : File(current.path) {
            override fun length(): Long {
                val observed = super.length()
                if (firstStat) {
                    firstStat = false
                    LogFileStore.rotateIfTooLarge(current)
                }
                return observed
            }
        }

        LogFileStore.rotateIfTooLarge(delayed)

        assertEquals(LogFileStore.MAX_BYTES + 1, archived.length())
        assertEquals(0L, current.length())
    }

    @Test
    fun failureToRenameKeepsBothTheOldArchiveAndCurrentLog() {
        val current = object : File(dir, "ozero.log") {
            override fun renameTo(dest: File) = false
        }
        val archived = File(dir, "ozero.log.prev").apply { writeText("previous session") }
        makeLarge(current)

        LogFileStore.rotateIfTooLarge(current)

        assertTrue(archived.exists())
        assertEquals("previous session", archived.readText())
        assertEquals(LogFileStore.MAX_BYTES + 1, current.length())
    }

    @Test
    fun normalSizedLogNeedsNoArchiveOrLockFile() {
        val current = File(dir, "ozero.log").apply { writeText("current") }

        LogFileStore.rotateIfTooLarge(current)

        assertEquals(listOf(current), dir.listFiles()?.toList())
        assertFalse(File(dir, "ozero.log.prev").exists())
    }

    @Test
    fun busyLockDefersRotationUntilTheNextAttempt() {
        val current = File(dir, "ozero.log")
        val archived = File(dir, "ozero.log.prev").apply { writeText("previous session") }
        makeLarge(current)

        RandomAccessFile(File(dir, ".ozero.log.lock"), "rw").use { lockFile ->
            lockFile.channel.lock().use {
                LogFileStore.rotateIfTooLarge(current)
                assertEquals("previous session", archived.readText())
                assertEquals(LogFileStore.MAX_BYTES + 1, current.length())
            }
        }

        LogFileStore.rotateIfTooLarge(current)

        assertEquals(LogFileStore.MAX_BYTES + 1, archived.length())
        assertEquals(0L, current.length())
    }

    private fun makeLarge(file: File) {
        RandomAccessFile(file, "rw").use { it.setLength(LogFileStore.MAX_BYTES + 1) }
    }
}
