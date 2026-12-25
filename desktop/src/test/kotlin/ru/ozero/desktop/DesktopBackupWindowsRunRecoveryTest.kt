package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopPrivateFiles
import ru.ozero.desktop.settings.WindowsRunRegistry
import ru.ozero.desktop.settings.applyWindowsBackupRegistration
import ru.ozero.desktop.settings.prepareWindowsBackupRegistration
import ru.ozero.desktop.settings.restoreWindowsBackupRegistration

internal class DesktopBackupWindowsRunRecoveryTest {
    @TempDir
    lateinit var directory: Path

    private class Registry(var value: String?) : WindowsRunRegistry {
        var writes = 0
        override fun put(name: String, command: String) {
            assertEquals(DesktopAutoStartManager.APP_VALUE_NAME, name)
            value = command
            writes++
        }
        override fun remove(name: String) {
            assertEquals(DesktopAutoStartManager.APP_VALUE_NAME, name)
            value = null
            writes++
        }
        override fun contains(name: String): Boolean = value != null
        override fun get(name: String): String? = value
    }

    private fun manager(registry: Registry): DesktopAutoStartManager {
        val launcher = directory.resolve("Ozero.exe")
        if (Files.notExists(launcher)) Files.createFile(launcher)
        launcher.toFile().setExecutable(true, true)
        return DesktopAutoStartManager("Windows", { launcher }, windowsRunRegistry = registry)
    }

    @Test
    fun `startup recovers creation replacement and removal after interrupted registry write`() {
        val previous = "\"C:\\previous\\Ozero.exe\""
        val cases = listOf(null to true, previous to true, previous to false)
        cases.forEachIndexed { index, (original, enabled) ->
            val registry = Registry(original)
            val login = manager(registry)
            val snapshot = checkNotNull(login.prepareWindowsBackupRegistration(enabled))
            val journalPath = directory.resolve("journal-$index")
            val journal = journal(journalPath, login)
            journal.record(listOf(DesktopBackupRecoveryJournal.Snapshot(DesktopBackupStoreKey.LOGIN_WINDOWS, snapshot)))
            login.applyWindowsBackupRegistration(snapshot)
            assertTrue(registry.value != original)
            journal(journalPath, login).recoverIfPresent()
            assertEquals(original, registry.value)
            assertFalse(Files.exists(journalPath))
            val writes = registry.writes
            journal(journalPath, login).recoverIfPresent()
            assertEquals(writes, registry.writes)
        }
    }

    @Test
    fun `crash after journal but before registry write is a no-op on recovery`() {
        val old = "\"C:\\previous\\Ozero.exe\""
        val registry = Registry(old)
        val login = manager(registry)
        val snapshot = checkNotNull(login.prepareWindowsBackupRegistration(true))
        val path = directory.resolve("pending")
        journal(path, login).record(
            listOf(DesktopBackupRecoveryJournal.Snapshot(DesktopBackupStoreKey.LOGIN_WINDOWS, snapshot)),
        )
        journal(path, login).recoverIfPresent()
        assertEquals(old, registry.value)
        assertEquals(0, registry.writes)
        assertFalse(Files.exists(path))
    }

    @Test
    fun `recovery retains foreign changes and journal until the conflict is resolved`() {
        val registry = Registry(null)
        val login = manager(registry)
        val snapshot = checkNotNull(login.prepareWindowsBackupRegistration(true))
        val path = directory.resolve("pending")
        journal(path, login).record(
            listOf(DesktopBackupRecoveryJournal.Snapshot(DesktopBackupStoreKey.LOGIN_WINDOWS, snapshot)),
        )
        login.applyWindowsBackupRegistration(snapshot)
        val expected = registry.value
        val foreign = "foreign application command"
        registry.value = foreign
        assertThrows(DesktopBackupRollbackException::class.java) { journal(path, login).recoverIfPresent() }
        assertEquals(foreign, registry.value)
        assertEquals(1, registry.writes)
        assertTrue(Files.exists(path))
        registry.value = expected
        journal(path, login).recoverIfPresent()
        assertNull(registry.value)
        assertFalse(Files.exists(path))
    }

    @Test
    fun `a concurrent registry change is not overwritten by apply`() {
        val registry = Registry(null)
        val login = manager(registry)
        val snapshot = checkNotNull(login.prepareWindowsBackupRegistration(true))
        registry.value = "external command"
        assertThrows(IOException::class.java) { login.applyWindowsBackupRegistration(snapshot) }
        assertEquals("external command", registry.value)
        assertEquals(0, registry.writes)
    }

    @Test
    fun `invalid snapshot never changes the registry`() {
        val registry = Registry("foreign command")
        val login = manager(registry)
        assertThrows(IOException::class.java) { login.restoreWindowsBackupRegistration(null) }
        assertThrows(IOException::class.java) { login.restoreWindowsBackupRegistration(byteArrayOf(1, 2, 3)) }
        val valid = checkNotNull(manager(Registry(null)).prepareWindowsBackupRegistration(true))
        assertNotNull(valid)
        assertThrows(IOException::class.java) { login.restoreWindowsBackupRegistration(valid + byteArrayOf(0)) }
        assertEquals("foreign command", registry.value)
        assertEquals(0, registry.writes)
    }

    @Test
    fun `legacy version one journal is still readable`() {
        // This fixed fixture was produced in the original version-one on-disk format.
        val encoded =
            "T1pCUgAAAAEAAAABAAlMT0dJTl9YREcAAAAPbGVnYWN5IHhkZyBkYXRhP/7ElsTo7aLzcxy8t+M5BX4zv1e5Pe3PWqK7dWuFSwM="
        val path = directory.resolve("legacy")
        DesktopPrivateFiles.create(path)
        DesktopPrivateFiles.secureOwnedFile(path)
        Files.write(path, Base64.getDecoder().decode(encoded))
        var restored = false
        DesktopBackupRecoveryJournal(path) { key, bytes ->
            assertEquals(DesktopBackupStoreKey.LOGIN_XDG, key)
            assertArrayEquals("legacy xdg data".toByteArray(), bytes)
            restored = true
        }.recoverIfPresent()
        assertTrue(restored)
        assertFalse(Files.exists(path))
    }

    private fun journal(path: Path, login: DesktopAutoStartManager) = DesktopBackupRecoveryJournal(path) { key, bytes ->
        assertEquals(DesktopBackupStoreKey.LOGIN_WINDOWS, key)
        login.restoreWindowsBackupRegistration(bytes)
    }
}
