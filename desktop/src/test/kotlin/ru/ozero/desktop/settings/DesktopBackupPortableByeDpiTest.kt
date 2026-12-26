package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginescore.settings.ByeDpiUiSettings

internal class DesktopBackupPortableByeDpiTest {
    @TempDir
    lateinit var directory: Path

    private val password = "portable backup password".toCharArray()
    private val core = setOf(BackupCategory.CORE)
    private val coreAndByeDpi = setOf(BackupCategory.CORE, BackupCategory.BYEDPI)

    private fun document(): JSONObject = versionSixDocument().apply {
        remove("appMode")
        put("version", 17)
        put("categories", JSONArray().put("CORE").put("MASQUE").put("BYEDPI"))
        put("localSingboxProfile", JSONObject.NULL)
        put("masqueTransport", "H2")
        put("routingPolicy", JSONObject.NULL)
        put("gfVpn", JSONObject.NULL)
        getJSONObject("byeDpiSettings")
            .put("savedStrategies", JSONArray())
            .put("useUiMode", true)
            .put("uiSettings", JSONObject(ByeDpiUiSettings.DEFAULT.toJson()))
    }

    private fun archive(document: JSONObject): ByteArray = legacyArchive(document.toString(), 17, password)

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `core selection accepts Linux settings while selected or default import rejects them`() {
        val uiTfo = ByeDpiUiSettings.DEFAULT.copy(tcpFastOpen = true)
        val uiDropSack = ByeDpiUiSettings.DEFAULT.copy(dropSack = true)
        val uiDocuments = listOf(uiTfo, uiDropSack).map { settings ->
            document().apply { getJSONObject("byeDpiSettings").put("uiSettings", JSONObject(settings.toJson())) }
        }
        val command = document().apply {
            getJSONObject("byeDpiSettings").put("useUiMode", false).put("args", "-F -An")
        }
        for (source in uiDocuments + command) {
            val bytes = archive(source)
            val restored = DesktopBackupArchive.decrypt(bytes, password, core)
            assertEquals(
                setOf(BackupCategory.CORE, BackupCategory.MASQUE, BackupCategory.BYEDPI),
                restored.categories,
            )
            assertEquals(source.getJSONObject("byeDpiSettings").getString("args"), restored.byeDpiSettings.args)
            assertEquals(
                source.getJSONObject("byeDpiSettings").getBoolean("useUiMode"),
                restored.byeDpiSettings.useUiMode,
            )
            if (restored.byeDpiSettings.useUiMode) {
                assertTrue(restored.byeDpiSettings.uiSettings in listOf(uiTfo, uiDropSack))
            }
            assertThrows(IOException::class.java) { DesktopBackupArchive.decrypt(bytes, password, coreAndByeDpi) }
            assertThrows(IOException::class.java) { DesktopBackupArchive.decrypt(bytes, password) }
            val file = directory.resolve("linux.ozbk")
            Files.write(file, bytes)
            assertEquals(restored, DesktopBackupArchive.read(file, password, core))
            assertThrows(IOException::class.java) { DesktopBackupArchive.read(file, password) }
        }
    }

    @Test
    fun `unselected ByeDPI still requires valid archive data`() {
        val malformed = listOf(
            document().apply { getJSONObject("byeDpiSettings").put("args", "--ip 0.0.0.0") },
            document().apply { getJSONObject("byeDpiSettings").put("hosts", JSONArray().put("bad host")) },
            document().apply { getJSONObject("byeDpiSettings").put("hostsMode", "WHITELIST") },
            document().apply { getJSONObject("byeDpiSettings").put("savedStrategies", JSONArray().put("bad")) },
            document().apply { getJSONObject("byeDpiSettings").getJSONObject("uiSettings").put("future", true) },
            document().apply { getJSONObject("byeDpiSettings").put("useUiMode", "true") },
        )
        for (source in malformed) {
            assertThrows(IOException::class.java) { DesktopBackupArchive.decrypt(archive(source), password, core) }
        }
    }
}
