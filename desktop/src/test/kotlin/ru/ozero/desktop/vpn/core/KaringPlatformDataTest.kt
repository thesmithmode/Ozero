package ru.ozero.desktop.vpn.core

import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringPlatformDataTest {
    @TempDir
    lateinit var directory: Path

    private fun desktop(root: Path, content: String): Path {
        val applications = Files.createDirectories(root.resolve("applications"))
        return Files.writeString(applications.resolve("karing.desktop"), content)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `desktop content is bounded and malformed entries are rejected`() {
        val home = directory.resolve("home")
        val entry = desktop(home, "a".repeat(65_536))
        fun lookup(handler: String = "karing.desktop") =
            KaringScheme.readDesktop(handler, home.toString(), "relative", directory.toString())
        assertEquals(65_536, lookup()?.content?.length)
        Files.writeString(entry, "a".repeat(65_537))
        assertThrows(IllegalArgumentException::class.java) { lookup() }
        Files.write(entry, byteArrayOf(0xc3.toByte(), 0x28))
        assertThrows(CharacterCodingException::class.java) { lookup() }
        Files.writeString(entry, "invalid\u0000entry")
        assertThrows(IllegalArgumentException::class.java) { lookup() }
        assertNull(lookup("../karing.desktop"))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `desktop lookup follows XDG home then directory order`() {
        val home = directory.resolve("home-data")
        val first = directory.resolve("first")
        val second = directory.resolve("second")
        val homeEntry = desktop(home, "home")
        val firstEntry = desktop(first, "first")
        val secondEntry = desktop(second, "second")
        val dirs = "$first:$second"
        fun lookup() = KaringScheme.readDesktop("karing.desktop", home.toString(), dirs, directory.toString())

        assertEquals(KaringScheme.DesktopEntry(homeEntry.toString(), "home"), lookup())
        Files.delete(homeEntry)
        assertEquals(KaringScheme.DesktopEntry(firstEntry.toString(), "first"), lookup())
        Files.delete(firstEntry)
        assertEquals(KaringScheme.DesktopEntry(secondEntry.toString(), "second"), lookup())
        Files.delete(secondEntry)
        assertNull(lookup())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `blank home uses user local share and relative roots are ignored`() {
        val user = directory.resolve("user")
        val local = desktop(user.resolve(".local/share"), "")
        val fallback = directory.resolve("fallback")
        desktop(fallback, "fallback")
        for (home in listOf(null, "", "  ")) {
            val entry = KaringScheme.readDesktop(
                "karing.desktop",
                home,
                "relative::$fallback",
                user.toString(),
            )
            assertEquals(KaringScheme.DesktopEntry(local.toString(), ""), entry)
        }
        Files.delete(local)
        val entry = KaringScheme.readDesktop(
            "karing.desktop",
            "relative-home",
            "relative::$fallback",
            user.toString(),
        )
        assertEquals("fallback", entry?.content)
        assertNull(KaringScheme.readDesktop("karing.desktop", "relative-home", "relative:", user.toString()))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `blank directory list uses defaults after the home lookup`() {
        val home = directory.resolve("home")
        val entry = desktop(home, "home")
        for (dirs in listOf(null, "", "  ")) {
            assertEquals(
                KaringScheme.DesktopEntry(entry.toString(), "home"),
                KaringScheme.readDesktop("karing.desktop", home.toString(), dirs, directory.toString()),
            )
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `invalid paths fail closed through the Linux handler`() {
        val invalid = "\u0000"
        assertThrows(InvalidPathException::class.java) {
            KaringScheme.readDesktop("karing.desktop", invalid, "relative", directory.toString())
        }
        assertFalse(
            KaringScheme.linux(
                true,
                { "karing.desktop" },
                { KaringScheme.readDesktop(it, invalid, "relative", directory.toString()) },
            ) { _, _ -> error("Unexpected launch") },
        )
    }

    @Test
    fun `Windows process matching requires a local exact normalized executable`() {
        val expected = Path.of("C:/Karing/karing.exe").toAbsolutePath().normalize()
        assertTrue(KaringScheme.matchesWindowsProcess(expected) { "C:/Karing/../Karing/karing.exe" })
        assertFalse(KaringScheme.matchesWindowsProcess(expected) { null })
        assertFalse(KaringScheme.matchesWindowsProcess(expected) { "C:/Other/karing.exe" })
        assertFalse(KaringScheme.matchesWindowsProcess(expected) { "karing.exe" })
        assertFalse(KaringScheme.matchesWindowsProcess(expected) { "//server/share/karing.exe" })
        assertFalse(KaringScheme.matchesWindowsProcess(expected) { "C:/bad\u0000path" })
        assertFalse(KaringScheme.matchesWindowsProcess(expected) { error("Process information unavailable") })
    }

    @Test
    fun `preflight accepts only exact Karing metadata and valid interface names`() {
        assertNull(parseKaringPreflight(JSONObject()))
        for (name in listOf("a", "tun0", "a".repeat(15), "tun-0._")) {
            assertEquals(
                DesktopVpnRouteOwner(name, "karing", 7),
                parseKaringPreflight(
                    JSONObject().put("owner", "karing").put("interface", name).put("interfaceIndex", 7),
                ),
            )
        }
        val invalid = listOf(
            JSONObject().put("owner", "karing"),
            JSONObject().put("owner", "karing").put("interface", "tun0"),
            JSONObject().put("owner", "karing").put("interface", "tun0").put("interfaceIndex", 0),
            JSONObject().put("owner", "karing").put("interface", "tun0").put("interfaceIndex", "7"),
            JSONObject().put("owner", "other").put("interface", "tun0").put("interfaceIndex", 7),
            JSONObject().put("owner", "karing").put("interface", "tun0").put("interfaceIndex", 7).put("extra", true),
            JSONObject().put("owner", "karing").put("interface", "").put("interfaceIndex", 7),
            JSONObject().put("owner", "karing").put("interface", "a".repeat(16)).put("interfaceIndex", 7),
            JSONObject().put("owner", "karing").put("interface", "tun 0").put("interfaceIndex", 7),
            JSONObject().put("owner", "karing").put("interface", 42).put("interfaceIndex", 7),
        )
        for (metadata in invalid) {
            assertThrows(RuntimeException::class.java) { parseKaringPreflight(metadata) }
        }
    }
}
