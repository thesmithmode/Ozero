package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction

@EnabledOnOs(OS.LINUX)
class DesktopLinuxStorePermissionsTest {
    @TempDir
    lateinit var root: Path

    private val privateFile = PosixFilePermissions.fromString("rw-------")
    private val privateDirectory = PosixFilePermissions.fromString("rwx------")

    @Test
    fun `rotation repairs permissive legacy logs before keeping them as backups`() {
        val log = legacyFile("log")
        val backup = log.resolveSibling("log.1")
        Files.writeString(backup, "expired")
        Files.write(log, ByteArray(DesktopLogStore.MAX_FILE_SIZE_BYTES.toInt()))
        DesktopLogStore(log).append(DesktopLogStore.Level.INFO, "Test", "new record")
        assertEquals(DesktopLogStore.MAX_FILE_SIZE_BYTES, Files.size(backup))
        assertEquals(privateFile, Files.getPosixFilePermissions(backup))
        assertEquals(privateFile, Files.getPosixFilePermissions(log))
        assertEquals(privateDirectory, Files.getPosixFilePermissions(log.parent))
        assertTrue(Files.readString(log).endsWith("new record\n"))
    }

    @Test
    fun `replacing legacy preferences hardens the settings folder but leaves export directories alone`() {
        val live = legacyFile("preferences")
        val settings = DesktopPreferencesStore(live)
        val data = DesktopUserPreferences(lastTabId = "settings")
        settings.save(data)
        assertEquals(privateDirectory, Files.getPosixFilePermissions(live.parent))
        assertEquals(privateFile, Files.getPosixFilePermissions(live))
        assertEquals(data, settings.load())
        val exported = legacyFile("export")
        val archive = exported.resolveSibling("backup")
        val shared = Files.getPosixFilePermissions(exported.parent)
        settings.exportBackup(exported)
        assertEquals(privateFile, Files.getPosixFilePermissions(exported))
        val password = "local test password".toCharArray()
        val contents = DesktopBackupData(data, emptyList())
        DesktopBackupArchive.write(archive, contents, password)
        assertEquals(privateFile, Files.getPosixFilePermissions(archive))
        assertEquals(shared, Files.getPosixFilePermissions(exported.parent))
        assertEquals(contents, DesktopBackupArchive.read(archive, password))
    }

    @Test
    fun `history checkpoint repairs permissions and preserves counters across finish and reload`() {
        val history = legacyFile("traffic")
        Files.writeString(history, """{"version":1,"sessions":[]}""")
        val store = DesktopTrafficStatsStore(history) { 200 }
        val id = store.startSession("warp", 100)
        store.updateTraffic(id, 12, 34)
        Files.setPosixFilePermissions(history, PosixFilePermissions.fromString("rw-r--r--"))
        store.checkpoint()
        assertEquals(privateFile, Files.getPosixFilePermissions(history))
        assertEquals(privateDirectory, Files.getPosixFilePermissions(history.parent))
        store.finishSession(id)
        val finished = DesktopTrafficStatsStore(history).load().single()
        assertEquals(id, finished.id)
        assertEquals(12L, finished.rxBytes)
        assertEquals(34L, finished.txBytes)
        assertEquals(100L, finished.durationMs)
        assertEquals(DesktopSessionStatus.DISCONNECTED, finished.status)
    }

    @Test
    fun `routing import reports denied reads without replacing the live policy`() {
        val file = root.resolve("config/routing.json")
        val store = DesktopRoutingPolicyStore(file)
        val original = DesktopRoutingPolicyStore.defaultPolicy()
        store.save(original)
        val source = root.resolve("import")
        val replacement = original.copy(defaultAction = DesktopRoutingAction.BLOCK)
        store.exportPolicy(source, replacement)
        Files.setPosixFilePermissions(source, emptySet())
        if (!Files.isReadable(source)) {
            val denied = assertThrows(IOException::class.java) { store.importPolicy(source) }
            assertEquals("Routing policy import could not be read", denied.message)
            assertTrue(denied.cause is AccessDeniedException)
            assertEquals(original, store.load())
        }
        Files.setPosixFilePermissions(source, privateFile)
        assertEquals(replacement, store.importPolicy(source))
        assertEquals(replacement, store.load())
        assertFalse(Files.isSameFile(file, source))
    }

    private fun legacyFile(name: String): Path {
        val directory = Files.createDirectory(root.resolve(name))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        return Files.setPosixFilePermissions(
            Files.writeString(directory.resolve(name), "previous"),
            PosixFilePermissions.fromString("rw-r--r--"),
        )
    }
}
