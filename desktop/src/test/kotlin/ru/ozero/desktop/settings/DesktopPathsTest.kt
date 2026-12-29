package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore

class DesktopPathsTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `clean start uses absolute XDG paths without creating data files`() {
        val paths = paths(
            "XDG_CONFIG_HOME" to home.resolve("config").toString(),
            "XDG_STATE_HOME" to home.resolve("state").toString(),
        )

        assertEquals(home.resolve("config/ozero/desktop/desktop-subscriptions.json"), paths.subscriptions())
        assertEquals(home.resolve("state/ozero/logs/desktop.log"), paths.log())
        assertFalse(Files.exists(home.resolve("config")))
    }

    @Test
    fun `relative XDG paths are ignored`() {
        val paths = paths("XDG_CONFIG_HOME" to "relative-config", "XDG_STATE_HOME" to "relative-state")

        assertEquals(home.resolve(".config/ozero/desktop/byedpi-settings.json"), paths.byeDpi())
        assertEquals(home.resolve(".local/state/ozero/traffic-history.json"), paths.trafficHistory())
    }

    @Test
    fun `migration retains legacy file and preserves private permissions across repeated launches`() {
        val legacy = write(".config/Ozero/desktop/byedpi-settings.json", "{}")
        val privatePermissions = PosixFilePermissions.fromString("rw-------")
        val posix = legacy.fileSystem.supportedFileAttributeViews().contains("posix")
        if (posix) Files.setPosixFilePermissions(legacy, privatePermissions)
        val config = home.resolve("config").toString()

        val migrated = paths("XDG_CONFIG_HOME" to config).byeDpi()

        assertEquals("{}", Files.readString(migrated))
        assertEquals("{}", Files.readString(legacy))
        if (posix) assertEquals(privatePermissions, Files.getPosixFilePermissions(migrated))

        Files.writeString(migrated, """{"new":true}""")

        assertEquals("""{"new":true}""", Files.readString(paths("XDG_CONFIG_HOME" to config).byeDpi()))
        assertEquals("{}", Files.readString(legacy))
    }

    @Test
    fun `corrupted legacy JSON stays in place and is never published as the current file`() {
        val legacy = write(".config/ozero-vpn/desktop-subscriptions.json", "{")

        val target = paths().subscriptions()

        assertFalse(Files.exists(target))
        assertEquals("{", Files.readString(legacy))
        Files.writeString(legacy, "{}")
        assertEquals("{}", Files.readString(paths().subscriptions()))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `protected legacy subscription catalogue migrates without changing its bytes`() {
        val legacy = home.resolve("roaming/OzeroVPN/desktop-subscriptions.json")
        val group = DesktopSubscriptionGroup(id = "a", name = "Group", url = "https://example.org/sub")
        DesktopSubscriptionStore(legacy).save(listOf(group))
        val original = Files.readAllBytes(legacy)
        val paths = DesktopPaths("Windows", home, mapOf("APPDATA" to home.resolve("roaming").toString()))

        val migrated = paths.subscriptions()

        assertTrue(original.contentEquals(Files.readAllBytes(migrated)))
        assertTrue(original.contentEquals(Files.readAllBytes(legacy)))
        assertEquals(listOf(group), DesktopSubscriptionStore(migrated).load())
    }

    @Test
    fun `URnetwork retains nested state from the former Linux path`() {
        val legacy = write(".config/Ozero/urnetwork/nested/data", "state")

        val target = paths("XDG_CONFIG_HOME" to home.resolve("config").toString()).urNetwork()

        assertEquals("state", Files.readString(target.resolve("nested/data")))
        assertTrue(Files.exists(legacy))
    }

    @Test
    fun `removing a migrated file does not restore stale legacy data`() {
        val legacy = write(".config/ozero-vpn/desktop-subscriptions.json", """{"version":1,"groups":[]}""")
        val migrated = paths().subscriptions()
        assertTrue(Files.exists(migrated))

        Files.delete(migrated)

        assertFalse(Files.exists(paths().subscriptions()))
        assertTrue(Files.exists(legacy))
    }

    @Test
    fun `Windows uses roaming config and local state and migrates OzeroVPN subscriptions`() {
        val legacy = write("roaming/OzeroVPN/desktop-subscriptions.json", """{"version":1,"groups":[]}""")
        val paths = DesktopPaths(
            "Windows",
            home,
            mapOf("APPDATA" to home.resolve("roaming").toString(), "LOCALAPPDATA" to home.resolve("local").toString()),
        )

        assertEquals(home.resolve("roaming/Ozero/desktop/desktop-subscriptions.json"), paths.subscriptions())
        assertEquals(Files.readString(legacy), Files.readString(paths.subscriptions()))
        assertEquals(home.resolve("local/Ozero/traffic-history.json"), paths.trafficHistory())
        assertEquals(home.resolve("local/ozero/rulesets"), paths.ruleSets())
        assertEquals(paths.ruleSets(), DesktopRuleSetStore(paths.ruleSets()).cacheDirectory)
    }

    @Test
    fun `default paths use the home of the current application context`() {
        val xdg = System.getenv("XDG_CONFIG_HOME")?.let(Path::of)?.takeIf(Path::isAbsolute)
        assumeTrue(xdg == null && System.getProperty("os.name").startsWith("Linux"))
        val original = System.getProperty("user.home")
        try {
            val firstHome = home.resolve("first")
            System.setProperty("user.home", firstHome.toString())
            val first = DesktopPaths.current.urNetwork()
            val secondHome = home.resolve("second")
            System.setProperty("user.home", secondHome.toString())
            val second = DesktopPaths.current.urNetwork()

            assertTrue(first.startsWith(firstHome))
            assertTrue(second.startsWith(secondHome))
        } finally {
            System.setProperty("user.home", original)
        }
    }

    private fun paths(vararg environment: Pair<String, String>): DesktopPaths =
        DesktopPaths("Linux", home, mapOf(*environment))

    private fun write(relativePath: String, value: String): Path {
        val path = home.resolve(relativePath)
        Files.createDirectories(path.parent)
        return Files.writeString(path, value)
    }
}
