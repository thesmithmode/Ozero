package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class DesktopSettingsMigrationRecoveryTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `invalid environment paths fall back to per-user directories`() {
        val invalid = "invalid\u0000directory"
        val linux = DesktopPaths("Linux", home, mapOf("XDG_CONFIG_HOME" to invalid, "XDG_STATE_HOME" to invalid))
        val windows = DesktopPaths("Windows", home, mapOf("APPDATA" to invalid, "LOCALAPPDATA" to invalid))
        assertEquals(home.resolve(".config/ozero/desktop/preferences.properties"), linux.preferences())
        assertEquals(home.resolve(".local/state/ozero/logs/desktop.log"), linux.log())
        assertEquals(home.resolve("AppData/Roaming/Ozero/desktop/preferences.properties"), windows.preferences())
        assertEquals(home.resolve("AppData/Local/Ozero/logs/desktop.log"), windows.log())
    }

    @Test
    fun `migration defers invalid documents until repaired and never republishes a removed target`() {
        val legacy = write(".config/ozero/desktop/masterdns-config.json", "[]")
        val paths = relocatedPaths()
        for (invalid in listOf("[]".toByteArray(), "{} trailing".toByteArray(), byteArrayOf(0xc3.toByte()))) {
            Files.write(legacy, invalid)
            assertFalse(Files.exists(paths.masterDns()))
            assertArrayEquals(invalid, Files.readAllBytes(legacy))
        }
        Files.writeString(legacy, """{"version":1,"configToml":"","resolvers":[]}""")
        val target = paths.masterDns()
        assertEquals(Files.readString(legacy), Files.readString(target))
        Files.delete(target)
        assertFalse(Files.exists(paths.masterDns()))
    }

    @Test
    fun `malformed property escapes can be repaired while logs migrate as opaque files`() {
        val legacy = write(".config/ozero/desktop/preferences.properties", "languageTag=\\uXYZ0")
        val paths = relocatedPaths()
        assertFalse(Files.exists(paths.preferences()))
        Files.writeString(legacy, "languageTag=fr\nautoConnect=true")
        assertEquals("fr", DesktopPreferencesStore(paths.preferences()).load().languageTag)
        val current = write(".local/state/ozero/logs/desktop.log", "current")
        val rotated = write(".local/state/ozero/logs/desktop.log.1", "rotated")
        assertEquals(listOf("rotated", "current"), DesktopLogStore(paths.log()).readRecent())
        assertEquals("current", Files.readString(current))
        assertEquals("rotated", Files.readString(rotated))
    }

    @Test
    fun `a preexisting target wins even if later removed`() {
        write(".config/ozero/desktop/routing-policy.json", "{}")
        val target = write("new-config/ozero/desktop/routing-policy.json", """{"version":3}""")
        assertEquals("""{"version":3}""", Files.readString(relocatedPaths().routingPolicy()))
        Files.delete(target)
        assertFalse(Files.exists(relocatedPaths().routingPolicy()))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `URnetwork migration rejects nested links and removes partial staging before a retry`() {
        val legacy = home.resolve("roaming/Ozero/urnetwork")
        val paths = DesktopPaths(
            "Linux",
            home,
            mapOf("APPDATA" to home.resolve("roaming").toString()),
        )
        write("roaming/Ozero/urnetwork", "not a directory")
        val target = paths.urNetwork()
        assertFalse(Files.exists(target))
        Files.delete(legacy)
        write("roaming/Ozero/urnetwork/nested/state", "state")
        val victim = write("outside", "untouched")
        val link = Files.createSymbolicLink(legacy.resolve("nested/link"), victim)
        val failure = assertThrows(IOException::class.java) { paths.urNetwork() }
        assertTrue(failure.message.orEmpty().contains("unsupported entry"))
        assertFalse(Files.exists(target))
        Files.list(target.parent).use { entries ->
            assertFalse(entries.anyMatch { it.fileName.toString().startsWith(".ozero-migration-") })
        }
        assertEquals("untouched", Files.readString(victim))
        Files.delete(link)
        assertEquals("state", Files.readString(paths.urNetwork().resolve("nested/state")))
    }

    private fun relocatedPaths() = DesktopPaths(
        "Linux",
        home,
        mapOf(
            "XDG_CONFIG_HOME" to home.resolve("new-config").toString(),
            "XDG_STATE_HOME" to home.resolve("new-state").toString(),
        ),
    )

    private fun write(relative: String, contents: String): Path {
        val target = home.resolve(relative)
        Files.createDirectories(target.parent)
        return Files.writeString(target, contents)
    }
}
