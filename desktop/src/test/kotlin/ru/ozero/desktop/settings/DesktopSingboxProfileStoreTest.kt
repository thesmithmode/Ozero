package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

class DesktopSingboxProfileStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `saved profile survives a new store and can be removed`() {
        val path = directory.resolve("profile.json")
        val store = DesktopSingboxProfileStore(path)
        val profile = SingboxDesktopProfile.parse(PROFILE)
        assertNull(store.load())
        store.save(profile)
        val reopened = DesktopSingboxProfileStore(path)
        assertEquals(PROFILE, reopened.load()?.sourceJson)
        reopened.save(null)
        assertNull(store.load())
    }

    @Test
    fun `invalid data and nonregular paths are rejected without replacement`() {
        val path = directory.resolve("profile.json")
        Files.write(path, byteArrayOf(0xc3.toByte(), 0x28))
        val store = DesktopSingboxProfileStore(path)
        assertThrows(IOException::class.java) { store.load() }
        Files.delete(path)
        Files.createDirectory(path)
        assertThrows(IOException::class.java) { store.save(SingboxDesktopProfile.parse(PROFILE)) }
        assertThrows(IOException::class.java) { store.save(null) }
    }

    @Test
    fun `damaged private bytes can be replaced and restored exactly`() {
        val path = directory.resolve("profile.json")
        val store = DesktopSingboxProfileStore(path)
        store.save(SingboxDesktopProfile.parse(PROFILE))
        val damaged = byteArrayOf(0xc3.toByte(), 0x28, 0x00)
        Files.write(path, damaged)
        assertThrows(IOException::class.java) { store.load() }
        val snapshot = checkNotNull(store.snapshot())
        try {
            assertArrayEquals(damaged, DesktopProtectedStoreCodec.current().decode(snapshot))
            store.save(SingboxDesktopProfile.parse(PROFILE))
            assertEquals(PROFILE, store.load()?.sourceJson)
            store.restore(snapshot)
            assertArrayEquals(snapshot, Files.readAllBytes(path))
            assertThrows(IOException::class.java) { store.load() }
        } finally {
            snapshot.fill(0)
        }
    }

    @Test
    fun `missing profile snapshot restores absence`() {
        val store = DesktopSingboxProfileStore(directory.resolve("profile.json"))
        val snapshot = store.snapshot()
        store.save(SingboxDesktopProfile.parse(PROFILE))
        store.restore(snapshot)
        assertNull(store.load())
    }

    @Test
    fun `oversized private profile cannot be loaded or snapshotted`() {
        val path = directory.resolve("profile.json")
        val store = DesktopSingboxProfileStore(path)
        store.save(SingboxDesktopProfile.parse(PROFILE))
        Files.write(path, ByteArray(2 * 1024 * 1024 + 1))
        assertThrows(IOException::class.java) { store.load() }
        assertThrows(IOException::class.java) { store.snapshot() }
        assertThrows(IOException::class.java) { store.restore(ByteArray(2 * 1024 * 1024 + 1)) }
    }

    @Test
    fun `invalid json does not prevent an explicit replacement`() {
        val path = directory.resolve("profile.json")
        val store = DesktopSingboxProfileStore(path)
        store.save(SingboxDesktopProfile.parse(PROFILE))
        Files.writeString(path, "{}")
        assertThrows(IOException::class.java) { store.load() }
        store.save(SingboxDesktopProfile.parse(PROFILE))
        assertEquals(PROFILE, store.load()?.sourceJson)
    }

    private companion object {
        val PROFILE = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
             "outbounds":[{"type":"shadowsocks","server":"proxy.example","server_port":443}]}
        """.trimIndent()
    }
}
