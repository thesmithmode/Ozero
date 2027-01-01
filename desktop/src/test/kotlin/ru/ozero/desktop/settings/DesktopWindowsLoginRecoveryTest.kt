package ru.ozero.desktop.settings

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopWindowsLoginRecoveryTest {
    @TempDir
    lateinit var root: Path

    private class Registry(var value: String? = null) : WindowsRunRegistry {
        val attempts = mutableListOf<String?>()
        var accept = true

        override fun put(name: String, command: String) = change(name, command)

        override fun remove(name: String) = change(name, null)

        override fun get(name: String): String? {
            assertEquals(DesktopAutoStartManager.APP_VALUE_NAME, name)
            return value
        }

        override fun contains(name: String): Boolean = get(name) != null

        private fun change(name: String, command: String?) {
            assertEquals(DesktopAutoStartManager.APP_VALUE_NAME, name)
            attempts += command
            if (accept) value = command
        }
    }

    private fun manager(registry: Registry, os: String = "Windows"): DesktopAutoStartManager {
        val launcher = root.resolve("Ozero.exe")
        if (Files.notExists(launcher)) {
            Files.createFile(launcher)
            launcher.toFile().setExecutable(true, true)
        }
        return DesktopAutoStartManager(os, { launcher }, windowsRunRegistry = registry)
    }

    @Test
    fun `a changed startup entry survives both apply and interrupted rollback`() {
        val old = "\"C:\\Previous\\Ozero.exe\""
        val registry = Registry(old)
        val manager = manager(registry)
        val update = requireNotNull(manager.prepareWindowsBackupRegistration(true))
        val custom = "my startup choice"
        registry.value = custom
        assertThrows(IOException::class.java) { manager.applyWindowsBackupRegistration(update) }
        assertThrows(IOException::class.java) { manager.restoreWindowsBackupRegistration(update) }
        assertEquals(custom, registry.value)
        assertTrue(registry.attempts.isEmpty())

        registry.value = old
        manager.applyWindowsBackupRegistration(update)
        assertTrue(manager.isRegisteredForCurrentLauncher())
        manager.restoreWindowsBackupRegistration(update)
        manager.restoreWindowsBackupRegistration(update)
        assertEquals(old, registry.value)
        assertEquals(2, registry.attempts.size)
    }

    @Test
    fun `silent registration failures are detected and the same snapshot can be retried`() {
        val registry = Registry()
        val manager = manager(registry)
        val enable = requireNotNull(manager.prepareWindowsBackupRegistration(true))
        registry.accept = false
        assertThrows(IOException::class.java) { manager.applyWindowsBackupRegistration(enable) }
        assertNull(registry.value)
        registry.accept = true
        manager.applyWindowsBackupRegistration(enable)
        assertTrue(manager.isRegisteredForCurrentLauncher())
        assertNull(manager.prepareWindowsBackupRegistration(true))

        registry.accept = false
        assertThrows(IOException::class.java) { manager.restoreWindowsBackupRegistration(enable) }
        assertNotNull(registry.value)
        registry.accept = true
        manager.restoreWindowsBackupRegistration(enable)
        assertFalse(manager.isEnabled())
        assertNull(manager.prepareWindowsBackupRegistration(false))
    }

    @Test
    fun `invalid or unrelated journals cannot edit the user's current startup entry`() {
        val old = "\"C:\\Previous\\Ozero.exe\""
        val registry = Registry(old)
        val manager = manager(registry)
        val valid = requireNotNull(manager.prepareWindowsBackupRegistration(false))
        val malformed =
            listOf(
                null,
                valid.copyOf(valid.size - 1),
                valid + 0,
                ByteArray(131_084),
                journal(2, old, null),
                journal(1, old, old),
                journal(1, "not Ozero", null),
                journal(1, null, "not Ozero"),
            )
        malformed.forEach { snapshot ->
            assertThrows(IOException::class.java) { manager.restoreWindowsBackupRegistration(snapshot) }
            assertEquals(old, registry.value)
        }
        assertThrows(IOException::class.java) { manager(registry, "Linux").restoreWindowsBackupRegistration(valid) }
        assertTrue(registry.attempts.isEmpty())
    }

    @Test
    fun `preparation preserves a custom login choice and refuses an unrelated packaged launcher`() {
        val custom = "my startup choice"
        val registry = Registry(custom)
        val manager = manager(registry)
        val failure = assertThrows(IOException::class.java) { manager.prepareWindowsBackupRegistration(true) }
        assertEquals(DesktopAutoStartManager.REGISTRATION_MISMATCH, failure.message)
        assertEquals(custom, registry.value)
        registry.value = null
        val unrelated = Files.createFile(root.resolve("Other.exe"))
        unrelated.toFile().setExecutable(true, true)
        val renamed = DesktopAutoStartManager("Windows", { unrelated }, windowsRunRegistry = registry)
        assertThrows(IOException::class.java) { renamed.prepareWindowsBackupRegistration(true) }
        assertThrows(IllegalStateException::class.java) {
            manager(registry, "Linux").prepareWindowsBackupRegistration(true)
        }
        assertNull(registry.value)
        assertTrue(registry.attempts.isEmpty())
    }

    private fun journal(version: Int, before: String?, after: String?): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { output ->
            output.writeInt(version)
            for (value in listOf(before, after)) {
                output.writeBoolean(value != null)
                if (value != null) output.writeUTF(value)
            }
        }
        return buffer.toByteArray()
    }
}
