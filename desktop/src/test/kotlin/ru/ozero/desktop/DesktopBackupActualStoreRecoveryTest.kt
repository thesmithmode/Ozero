package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopPaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DesktopBackupActualStoreRecoveryTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `startup rollback restores exact persisted bytes for four independent desktop configuration stores`() {
        isolatedHome {
            val gfVpn = DesktopGfVpnSettingsStore()
            val masque = DesktopMasqueProfileStore()
            val fptn = DesktopFptnTokenStore()
            val byeDpi = DesktopByeDpiSettingsStore()
            val gfVpnBefore = GfVpnV2Settings(lastRefreshMs = 17, lastRefreshIncomplete = true)
            val masqueBefore = DesktopMasqueSettings(transport = MasqueTransport.H2)
            val fptnBefore = fixtureToken("old.example")
            val byeDpiBefore = DesktopByeDpiSettings(
                hostsMode = DesktopByeDpiHostsMode.BLACKLIST,
                hosts = listOf("old.example"),
            )
            gfVpn.save(gfVpnBefore)
            masque.save(masqueBefore)
            fptn.save(fptnBefore)
            byeDpi.save(byeDpiBefore)

            val paths = DesktopPaths.current
            val files = linkedMapOf(
                DesktopBackupStoreKey.GFVPN to paths.gfVpn(),
                DesktopBackupStoreKey.MASQUE to paths.masqueProfile(),
                DesktopBackupStoreKey.FPTN to paths.fptnToken(),
                DesktopBackupStoreKey.BYEDPI to paths.byeDpi(),
            )
            assertTrue(files.values.all { it.startsWith(home) })
            val originals = files.mapValues { (_, path) -> Files.readAllBytes(path) }
            val journal = DesktopBackupRecoveryJournal()
            journal.record(originals.map { (key, bytes) -> DesktopBackupRecoveryJournal.Snapshot(key, bytes) })
            gfVpn.save(gfVpnBefore.copy(lastRefreshMs = 33, lastRefreshIncomplete = false))
            masque.save(masqueBefore.copy(transport = MasqueTransport.H3))
            fptn.save(fixtureToken("replacement.example"))
            byeDpi.save(byeDpiBefore.copy(hosts = listOf("replacement.example")))
            files.forEach { (key, path) ->
                assertFalse(originals.getValue(key).contentEquals(Files.readAllBytes(path)))
            }

            // A new journal instance uses the real key-to-store dispatch, not an injected restore callback.
            DesktopBackupRecoveryJournal().recoverIfPresent()
            files.forEach { (key, path) -> assertArrayEquals(originals.getValue(key), Files.readAllBytes(path)) }
            assertEquals(gfVpnBefore, DesktopGfVpnSettingsStore().load())
            assertEquals(masqueBefore, DesktopMasqueProfileStore().load())
            assertEquals(fptnBefore, DesktopFptnTokenStore().load()?.rawToken)
            assertEquals(byeDpiBefore, DesktopByeDpiSettingsStore().load())
            assertTrue(Files.notExists(paths.backupRollbackJournal()))
        }
    }

    @Test
    fun `startup rollback removes a newly created optional profile without clearing previously saved preferences`() {
        isolatedHome {
            val fptn = DesktopFptnTokenStore()
            val masque = DesktopMasqueProfileStore()
            val original = DesktopMasqueSettings(transport = MasqueTransport.H2)
            masque.save(original)
            val oldMasque = checkNotNull(masque.snapshot())
            assertNull(fptn.snapshot())
            DesktopBackupRecoveryJournal().record(
                listOf(
                    DesktopBackupRecoveryJournal.Snapshot(DesktopBackupStoreKey.MASQUE, oldMasque),
                    DesktopBackupRecoveryJournal.Snapshot(DesktopBackupStoreKey.FPTN, null),
                ),
            )
            masque.save(original.copy(transport = MasqueTransport.AUTO))
            fptn.save(fixtureToken("new.example"))
            assertTrue(Files.exists(DesktopPaths.current.fptnToken()))
            DesktopBackupRecoveryJournal().recoverIfPresent()
            assertNull(DesktopFptnTokenStore().load())
            assertTrue(Files.notExists(DesktopPaths.current.fptnToken()))
            assertEquals(original, DesktopMasqueProfileStore().load())
            assertArrayEquals(oldMasque, DesktopMasqueProfileStore().snapshot())
            assertTrue(Files.notExists(DesktopPaths.current.backupRollbackJournal()))
            DesktopBackupRecoveryJournal().recoverIfPresent()
            assertEquals(original, DesktopMasqueProfileStore().load())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `startup rollback retains an unmanaged autostart entry and retries only after its removal`() {
        isolatedHome {
            val target = DesktopPaths.current.configHome.resolve("autostart")
                .resolve(DesktopAutoStartManager.DESKTOP_FILE_NAME)
            assertTrue(target.startsWith(home))
            Files.createDirectories(target.parent)
            val original = "[Desktop Entry]\nExec=/example/Ozero\nX-Ozero-Managed=true\n"
            val foreign = "[Desktop Entry]\nExec=/example/OtherApplication\n"
            Files.writeString(target, original)
            val journal = DesktopBackupRecoveryJournal()
            journal.record(
                listOf(DesktopBackupRecoveryJournal.Snapshot(DesktopBackupStoreKey.LOGIN_XDG, original.toByteArray())),
            )
            val durable = Files.readAllBytes(DesktopPaths.current.backupRollbackJournal())
            Files.writeString(target, foreign)
            assertThrows(DesktopBackupRollbackException::class.java) {
                DesktopBackupRecoveryJournal().recoverIfPresent()
            }
            assertEquals(foreign, Files.readString(target))
            assertArrayEquals(durable, Files.readAllBytes(DesktopPaths.current.backupRollbackJournal()))
            // The isolated fixture simulates an explicit removal of the conflicting entry.
            Files.delete(target)
            DesktopBackupRecoveryJournal().recoverIfPresent()
            assertEquals(original, Files.readString(target))
            assertTrue(Files.notExists(DesktopPaths.current.backupRollbackJournal()))
        }
    }

    private fun fixtureToken(host: String): String {
        val json = """
            {"version":1,"username":"fixture","password":"synthetic-password","servers":[
              {"name":"Fixture","host":"$host","port":443}
            ]}
        """.trimIndent()
        return "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray())
    }

    private fun isolatedHome(block: () -> Unit) {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it redirects desktop stores")
        }
        val previous = System.setProperty("user.home", home.toString())
        try {
            check(DesktopPaths.current.backupRollbackJournal().startsWith(home))
            block()
        } finally {
            if (previous == null) System.clearProperty("user.home") else System.setProperty("user.home", previous)
        }
    }
}
