package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.WindowsRunRegistry
import ru.ozero.desktop.settings.restoreWindowsBackupRegistration
import ru.ozero.enginescore.settings.ByeDpiUiSettings

internal class DesktopBackupLoginRegistrationTest : MainOrchestrationFixture() {
    private class Registry(enabled: Boolean) : WindowsRunRegistry {
        // A positive enabled fixture represents an actual prior managed Ozero registration.
        var command: String? = if (enabled) "\"C:\\fixture\\old\\Ozero.exe\"" else null
        val enabled: Boolean get() = command != null
        var fail = false
        var failAfterWrite = false
        var crashAfterWrite = false
        var changes = 0

        override fun put(name: String, command: String) = update(command)
        override fun remove(name: String) = update(null)
        override fun contains(name: String): Boolean = enabled
        override fun get(name: String): String? = command

        private fun update(value: String?) {
            if (fail) throw IOException("test login registry unavailable")
            command = value
            changes++
            if (crashAfterWrite) throw AssertionError("simulated process interruption")
            if (failAfterWrite) {
                failAfterWrite = false
                throw IOException("test failure after registry write")
            }
        }
    }

    private val core = setOf(BackupCategory.CORE)
    private fun archive(enabled: Boolean) = DesktopBackupData(
        DesktopUserPreferences(autoConnect = enabled),
        emptyList(),
    )

    private fun manager(registry: Registry): DesktopAutoStartManager {
        val launcher = Files.createFile(home.resolve("Ozero.exe"))
        launcher.toFile().setExecutable(true, true)
        return DesktopAutoStartManager("Windows", { launcher }, windowsRunRegistry = registry)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `selected Linux ByeDPI fails before writing while core only restore succeeds`() {
        val registry = Registry(false)
        val login = manager(registry)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val previous = DesktopUserPreferences(manualEngineId = "WARP")
            val previousByeDpi = DesktopByeDpiSettings(args = "-s7 -An")
            state.preferencesStore.save(previous)
            state.byeDpiSettingsStore.save(previousByeDpi)
            val imported = DesktopBackupData(
                DesktopUserPreferences(manualEngineId = "FPTN"),
                emptyList(),
                categories = setOf(BackupCategory.CORE, BackupCategory.MASQUE, BackupCategory.BYEDPI),
                byeDpiSettings = DesktopByeDpiSettings(
                    useUiMode = true,
                    uiSettings = ByeDpiUiSettings.DEFAULT.copy(tcpFastOpen = true, dropSack = true),
                ),
            )
            val unsupported = listOf(
                imported,
                imported.copy(byeDpiSettings = DesktopByeDpiSettings(args = "-F -An")),
            )
            for (backup in unsupported) {
                assertThrows(IllegalArgumentException::class.java) {
                    state.restoreDesktopBackup(backup, setOf(BackupCategory.CORE, BackupCategory.BYEDPI), false, login)
                }
                assertEquals(previous, state.preferencesStore.load())
                assertEquals(previousByeDpi, state.byeDpiSettingsStore.load())
                assertEquals(0, registry.changes)
            }

            state.restoreDesktopBackup(imported, core, false, login)
            assertEquals("FPTN", state.preferencesStore.load().manualEngineId)
            assertEquals(previousByeDpi, state.byeDpiSettingsStore.load())
        }
    }

    @Test
    fun `restore repairs a moved launcher and does not repeat the registration`() {
        val registry = Registry(true)
        val login = manager(registry)
        registry.command = "\"${home.resolve("old/Ozero.exe")}\""
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            repeat(2) { state.applyDesktopRestore(state.restoreDesktopBackup(archive(true), core, false, login)) }
            assertEquals("\"${home.resolve("Ozero.exe")}\"", registry.command)
            assertEquals(1, registry.changes)
            assertNull(state.autoStartError)
        }
    }

    @Test
    fun `failed replacement preserves the previous command and preferences`() {
        val registry = Registry(true).apply { fail = true }
        val login = manager(registry)
        val oldCommand = "\"${home.resolve("old/Ozero.exe")}\""
        registry.command = oldCommand
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val previous = DesktopUserPreferences(manualEngineId = "FPTN")
            state.preferencesStore.save(previous)
            assertThrows(DesktopBackupStoreWriteException::class.java) {
                state.restoreDesktopBackup(archive(true), core, false, login)
            }
            assertEquals(oldCommand, registry.command)
            assertEquals(previous, state.preferencesStore.load())
            assertEquals(0, registry.changes)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `refused XDG replacement preserves the existing file and preferences`() {
        val launcher = Files.createFile(home.resolve("Ozero"))
        launcher.toFile().setExecutable(true, true)
        val config = home.resolve("config")
        val entry = Files.createDirectories(config.resolve("autostart")).resolve("ozero.desktop")
        val original = "[Desktop Entry]\nName=User entry\nExec=custom\n"
        Files.writeString(entry, original)
        val login = DesktopAutoStartManager("Linux", { launcher }, { config })
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val previous = DesktopUserPreferences(manualEngineId = "FPTN")
            state.preferencesStore.save(previous)
            assertThrows(DesktopBackupStoreWriteException::class.java) {
                state.restoreDesktopBackup(archive(true), core, false, login)
            }
            assertEquals(original, Files.readString(entry))
            assertEquals(previous, state.preferencesStore.load())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `failed XDG replacement preserves the previous managed entry and preferences`() {
        val oldLauncher = Files.createFile(Files.createDirectories(home.resolve("old")).resolve("Ozero"))
        val launcher = Files.createFile(Files.createDirectories(home.resolve("new")).resolve("Ozero"))
        oldLauncher.toFile().setExecutable(true, true)
        launcher.toFile().setExecutable(true, true)
        val config = home.resolve("config")
        DesktopAutoStartManager("Linux", { oldLauncher }, { config }).enable()
        val directory = config.resolve("autostart")
        val entry = directory.resolve("ozero.desktop")
        val original = Files.readString(entry)
        val permissions = Files.getPosixFilePermissions(directory)
        try {
            Files.setPosixFilePermissions(
                directory,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
            )
            assumeFalse(Files.isWritable(directory), "Directory permissions do not prevent writes for this user")
            val login = DesktopAutoStartManager("Linux", { launcher }, { config })
            DesktopAppTestFixture(home).use { fixture ->
                val state = fixture.contentState()
                val previous = DesktopUserPreferences(manualEngineId = "FPTN")
                state.preferencesStore.save(previous)
                assertThrows(DesktopBackupStoreWriteException::class.java) {
                    state.restoreDesktopBackup(archive(true), core, false, login)
                }
                assertEquals(original, Files.readString(entry))
                assertEquals(previous, state.preferencesStore.load())
            }
        } finally {
            Files.setPosixFilePermissions(directory, permissions)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `confirmed restore changes actual login state once, even when saved intent already matches`(enabled: Boolean) {
        val registry = Registry(!enabled)
        val login = manager(registry)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.preferencesStore.save(DesktopUserPreferences(autoConnect = enabled))
            repeat(2) {
                state.applyDesktopRestore(state.restoreDesktopBackup(archive(enabled), core, false, login))
            }
            assertNull(state.autoStartError)
            assertEquals(enabled, registry.enabled)
            assertEquals(enabled, state.preferencesStore.load().autoConnect)
            assertEquals(1, registry.changes)
        }
    }

    @Test
    fun `registration failure rolls back the archive and can be retried`() {
        val registry = Registry(false).apply { fail = true }
        val login = manager(registry)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val previous = DesktopUserPreferences(manualEngineId = "FPTN")
            state.preferencesStore.save(previous)
            assertThrows(DesktopBackupStoreWriteException::class.java) {
                state.restoreDesktopBackup(archive(true), core, false, login)
            }
            assertEquals(previous, state.preferencesStore.load())
            assertFalse(registry.enabled)
            registry.fail = false
            state.applyDesktopRestore(state.restoreDesktopBackup(archive(true), core, false, login))
            assertTrue(registry.enabled)
            assertTrue(state.userPreferences.autoConnect)
        }
    }

    @Test
    fun `validated core restore repairs malformed startup only after durable login commit`() {
        val registry = Registry(false).apply { failAfterWrite = true }
        val login = manager(registry)
        val file = DesktopPaths.current.preferences()
        Files.createDirectories(file.parent)
        val malformed = "#Ozero desktop user preferences v2\nautoConnect=false\n".toByteArray()
        Files.write(file, malformed)
        val expected = DesktopUserPreferences(autoConnect = true, ipv6Enabled = true)
        val data = DesktopBackupData(expected, emptyList())
        val archiveFile = home.resolve("recovery.ozbk")
        val password = "fixture-recovery-password".toCharArray()
        DesktopBackupArchive.write(archiveFile, data, password)
        val validated = DesktopBackupArchive.read(archiveFile, "fixture-recovery-password".toCharArray())
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            assertEquals(DesktopUserPreferences(), state.preferencesStore.loadForStartup())
            assertTrue(state.preferencesStore.initialReadFailed)
            assertThrows(IOException::class.java) { state.preferencesStore.save(expected) }
            assertArrayEquals(malformed, Files.readAllBytes(file))

            assertThrows(DesktopBackupStoreWriteException::class.java) {
                state.restoreDesktopBackup(validated, core, false, login)
            }
            assertEquals(2, registry.changes, "The later registration failure must be reached and rolled back")
            assertFalse(registry.enabled)
            assertArrayEquals(malformed, Files.readAllBytes(file))
            assertTrue(state.preferencesStore.initialReadFailed)
            assertThrows(IOException::class.java) { state.preferencesStore.save(expected) }
            assertFalse(Files.exists(DesktopPaths.current.backupRollbackJournal()))

            state.applyDesktopRestore(state.restoreDesktopBackup(validated, core, false, login))
            assertTrue(registry.enabled)
            assertEquals(expected, state.preferencesStore.loadForBackup())
            assertFalse(state.preferencesStore.initialReadFailed)
            state.preferencesStore.save(expected.copy(ipv6Enabled = false))
            assertFalse(state.preferencesStore.loadForBackup().ipv6Enabled)
            assertFalse(Files.exists(DesktopPaths.current.backupRollbackJournal()))
        }
    }

    @Test
    fun `core restore cannot replace a nonregular preferences destination`() {
        val registry = Registry(false)
        val login = manager(registry)
        val file = DesktopPaths.current.preferences()
        Files.createDirectories(file)
        val marker = file.resolve("local-data")
        Files.writeString(marker, "preserve")
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            assertThrows(IOException::class.java) { state.preferencesStore.loadForStartup() }
            assertTrue(state.preferencesStore.initialReadFailed)
            assertThrows(DesktopBackupStoreWriteException::class.java) {
                state.restoreDesktopBackup(archive(true), core, false, login)
            }
            assertTrue(Files.isDirectory(file))
            assertEquals("preserve", Files.readString(marker))
            assertTrue(state.preferencesStore.initialReadFailed)
            assertEquals(0, registry.changes)
            assertFalse(Files.exists(DesktopPaths.current.backupRollbackJournal()))
        }
    }

    @Test
    fun `partial registry write rolls back the command and imported preferences`() {
        val old = "\"C:\\fixture\\old\\Ozero.exe\""
        val registry = Registry(true).apply { failAfterWrite = true }
        val login = manager(registry)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val previous = DesktopUserPreferences(manualEngineId = "FPTN")
            state.preferencesStore.save(previous)
            assertThrows(DesktopBackupStoreWriteException::class.java) {
                state.restoreDesktopBackup(archive(true), core, false, login)
            }
            assertEquals(old, registry.command)
            assertEquals(previous, state.preferencesStore.load())
            assertEquals(2, registry.changes)
        }
    }

    @Test
    fun `interrupted restore recovers registry and preferences on startup`() {
        val registry = Registry(false).apply { crashAfterWrite = true }
        val login = manager(registry)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val previous = DesktopUserPreferences(manualEngineId = "FPTN")
            state.preferencesStore.save(previous)
            assertThrows(AssertionError::class.java) {
                state.restoreDesktopBackup(archive(true), core, false, login)
            }
            assertTrue(registry.enabled)
            assertTrue(state.preferencesStore.load().autoConnect)
            val path = DesktopPaths.current.backupRollbackJournal()
            assertTrue(Files.exists(path))
            registry.crashAfterWrite = false
            DesktopBackupRecoveryJournal(path) { key, bytes ->
                if (key == DesktopBackupStoreKey.LOGIN_WINDOWS) {
                    login.restoreWindowsBackupRegistration(bytes)
                } else {
                    key.restore(bytes)
                }
            }.recoverIfPresent()
            assertFalse(registry.enabled)
            assertEquals(previous, state.preferencesStore.load())
            assertFalse(Files.exists(path))
        }
    }

    @Test
    fun `partial and onboarding imports never register a login process`() {
        val registry = Registry(false).apply { fail = true }
        val login = manager(registry)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val filters = setOf(BackupCategory.BYEDPI)
            state.applyDesktopRestore(state.restoreDesktopBackup(archive(true), filters, false, login))
            state.applyDesktopRestore(state.restoreDesktopBackup(archive(true), core, true, login))
            assertFalse(state.userPreferences.autoConnect)
            assertFalse(registry.enabled)
            assertEquals(0, registry.changes)
        }
    }

    @Test
    fun `restoring autostart off removes an old registration even when the launcher is gone`() {
        val registry = Registry(true).apply { fail = true }
        val login = DesktopAutoStartManager("Windows", { null }, windowsRunRegistry = registry)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val previous = DesktopUserPreferences(autoConnect = true, manualEngineId = "FPTN")
            state.preferencesStore.save(previous)
            assertThrows(DesktopBackupStoreWriteException::class.java) {
                state.restoreDesktopBackup(archive(false), core, false, login)
            }
            assertEquals(previous, state.preferencesStore.load())
            assertTrue(registry.enabled)

            registry.fail = false
            repeat(2) { state.applyDesktopRestore(state.restoreDesktopBackup(archive(false), core, false, login)) }
            assertFalse(registry.enabled)
            assertFalse(state.preferencesStore.load().autoConnect)
            assertEquals(1, registry.changes)
            assertNull(state.autoStartError)
        }
    }

    @Test
    fun `restoring disabled autostart preserves a foreign command and the previous preferences`() {
        val foreign = "old launcher"
        val registry = Registry(true).apply { command = foreign }
        val login = manager(registry)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val previous = DesktopUserPreferences(autoConnect = true, manualEngineId = "FPTN")
            state.preferencesStore.save(previous)
            val bytes = state.preferencesStore.snapshot()
            val failure = assertThrows(DesktopBackupStoreWriteException::class.java) {
                state.restoreDesktopBackup(archive(false), core, false, login)
            }
            assertEquals("The Windows Run entry for Ozero is not managed by this application.", failure.cause?.message)
            assertArrayEquals(bytes, state.preferencesStore.snapshot())
            assertEquals(previous, state.preferencesStore.load())
            assertEquals(foreign, registry.command)
            assertEquals(0, registry.changes)
        }
    }

    @Test
    fun `unpackaged restore distinguishes saved intent from an installed login process`() {
        val registry = Registry(false)
        val login = DesktopAutoStartManager("Windows", { null }, windowsRunRegistry = registry)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.applyDesktopRestore(state.restoreDesktopBackup(archive(true), core, false, login))
            assertTrue(state.userPreferences.autoConnect)
            assertEquals(DesktopAutoStartManager.PACKAGED_APP_REQUIRED, state.autoStartError)
            state.applyDesktopRestore(state.restoreDesktopBackup(archive(false), core, false, login))
            assertNull(state.autoStartError)
            assertFalse(registry.enabled)
            assertEquals(0, registry.changes)
        }
    }
}
