package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore

internal class DesktopBackupStoreTransactionTest {
    @TempDir
    lateinit var home: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `post-write failure returns damaged bytes or missing file exactly as found`(exists: Boolean) {
        val path = home.resolve("filter.json")
        val damaged = byteArrayOf(0, 127, -1, 65)
        if (exists) Files.write(path, damaged)
        val filter = DesktopByeDpiSettingsStore(path)
        var attempted = false
        var observed: ByteArray? = null
        val error = IOException("persist failed after replacement")

        val failure = assertThrows(DesktopBackupStoreWriteException::class.java) {
            DesktopBackupStoreTransaction.run {
                replace({ filter.snapshot().also { observed = it } }, filter::restore) {
                    filter.save(DesktopByeDpiSettings(hosts = listOf("example.org")))
                    assertEquals(listOf("example.org"), filter.load().hosts)
                    throw error
                }
                replace({
                    attempted = true
                    null
                }, { attempted = true }) { attempted = true }
            }
        }
        assertSame(error, failure.cause)
        assertFalse(attempted)
        if (exists) {
            assertArrayEquals(damaged, Files.readAllBytes(path))
            assertArrayEquals(ByteArray(damaged.size), observed)
        } else {
            assertTrue(Files.notExists(path))
        }
    }

    @Test
    fun `failed undo is reported without abandoning earlier restores`() {
        val undoOrder = mutableListOf<String>()
        val bytes = byteArrayOf(21)
        val undoError = IOException("second undo failed")
        val writeError = IOException("second write failed")
        val failure = assertThrows(DesktopBackupRollbackException::class.java) {
            DesktopBackupStoreTransaction.run {
                replace({ bytes }, { undoOrder += "first" }) {}
                replace({ null }, {
                    undoOrder += "second"
                    throw undoError
                }) { throw writeError }
            }
        }
        assertEquals(listOf("second", "first"), undoOrder)
        assertSame(writeError, failure.cause)
        assertEquals(1, failure.rollbackFailureCount)
        assertSame(undoError, writeError.suppressed.single())
        assertArrayEquals(byteArrayOf(0), bytes)
    }

    @Test
    fun `success keeps the new file and forgets its private snapshot`() {
        val path = home.resolve("filter.json")
        Files.writeString(path, "original")
        val filter = DesktopByeDpiSettingsStore(path)
        lateinit var before: ByteArray
        DesktopBackupStoreTransaction.run {
            replace({ checkNotNull(filter.snapshot()).also { before = it } }, filter::restore) {
                filter.save(DesktopByeDpiSettings(hosts = listOf("changed.example")))
            }
        }
        assertEquals(listOf("changed.example"), filter.load().hosts)
        assertArrayEquals(ByteArray("original".length), before)
    }
}
