package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

class DesktopGfVpnSettingsStoreTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun roundTripsPrivatelyAndAtomically() {
        val file = tempDir.resolve("cfg/gfvpn-v2.json")
        val store = DesktopGfVpnSettingsStore(file)
        assertEquals(GfVpnV2Settings(), store.load())
        val settings = GfVpnV2Settings(
            manualLinks = "trojan://pw@h.example:443#A",
            subscriptionUrls = listOf("https://sub.example/x"),
            backendSpec = "https://api.example/cfg;front.example;",
            backendApiKey = "anon-key",
            selection = "country:DE",
            cachedLinks = listOf(
                GfVpnCachedLink("trojan://pw@c.example:443#C", "backend", "DE"),
                GfVpnCachedLink("l", "s"),
            ),
            lastRefreshMs = 99,
        )
        store.save(settings)
        assertEquals(settings, store.load())
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        } else {
            val entry = Files.getFileAttributeView(file, AclFileAttributeView::class.java).acl.single()
            assertEquals(AclEntryType.ALLOW, entry.type())
            assertEquals(Files.getOwner(file), entry.principal())
        }
        Files.list(file.parent).use { assertEquals(1L, it.count()) }
        Files.writeString(file, "{\"version\":1}")
        assertEquals(GfVpnV2Settings(), store.load())
    }

    @Test
    fun rejectsCorruptUnsupportedAndOversizedFiles() {
        val file = tempDir.resolve("gfvpn-v2.json")
        val store = DesktopGfVpnSettingsStore(file)
        listOf("not json", "{\"version\":2}", "{\"version\":1,\"cachedLinks\":[{\"link\":1}]}").forEach { content ->
            Files.writeString(file, content)
            assertThrows(IOException::class.java) { store.load() }
        }
        Files.write(file, ByteArray(4 * 1024 * 1024 + 1))
        assertThrows(IOException::class.java) { store.load() }
        Files.delete(file)
        Files.createDirectory(file)
        assertThrows(IOException::class.java) { store.load() }
        val huge = GfVpnV2Settings(manualLinks = "x".repeat(4 * 1024 * 1024))
        assertThrows(IOException::class.java) { DesktopGfVpnSettingsStore(tempDir.resolve("other.json")).save(huge) }
        assertThrows(IllegalArgumentException::class.java) { DesktopGfVpnSettingsStore(Path.of("/")) }
    }
}
