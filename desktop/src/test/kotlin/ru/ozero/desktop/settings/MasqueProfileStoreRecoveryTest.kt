package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport

class MasqueProfileStoreRecoveryTest {
    @TempDir
    lateinit var directory: Path
    private val file get() = directory.resolve("profile.json")
    private val store by lazy { DesktopMasqueProfileStore(file) }

    @Test
    fun `transport preference survives absent credentials but cannot produce a runtime configuration`() {
        assertEquals(DesktopMasqueSettings(), store.load())
        store.save(DesktopMasqueSettings(transport = MasqueTransport.H3))
        val saved = store.load()
        assertNull(saved.profile)
        assertEquals(MasqueTransport.H3, saved.transport)
        assertThrows(IllegalStateException::class.java) { saved.engineConfigJson() }
        store.clear()
        store.clear()
        assertEquals(DesktopMasqueSettings(), store.load())
    }

    @Test
    fun `invalid storage fields cannot silently downgrade the profile or leak credentials`() {
        val unsupported = "MASQUE profile file has an unsupported format"
        val cases = listOf(
            envelope().put("version", 2) to unsupported,
            envelope().put("extra", "secret") to unsupported,
            envelope().apply { remove("profile") } to unsupported,
            envelope().put("transport", "secret") to "MASQUE transport setting is invalid",
            envelope().put("profile", "secret") to "MASQUE profile data is invalid",
        )
        for ((json, message) in cases) {
            Files.writeString(file, json.toString())
            assertEquals(message, assertThrows(IOException::class.java) { store.load() }.message)
            assertEquals(json.toString(), Files.readString(file))
        }
        store.save(DesktopMasqueSettings(transport = MasqueTransport.H2))
        assertEquals(MasqueTransport.H2, store.load().transport)
    }

    @Test
    fun `byte limit applies to the complete file including whitespace`() {
        val content = envelope().toString().padEnd(70_000)
        Files.writeString(file, content)
        assertEquals(DesktopMasqueSettings(), store.load())
        Files.writeString(file, "$content ")
        val error = assertThrows(IOException::class.java) { store.load() }
        assertEquals("MASQUE profile file exceeds the size limit", error.message)
    }

    @Test
    fun `escaping an otherwise valid profile cannot overwrite a smaller stored configuration`() {
        val previous = DesktopMasqueSettings(transport = MasqueTransport.H2)
        store.save(previous)
        val large = JSONObject()
            .put("private_key", "key")
            .put("endpoint_pub_key", "public")
            .put("endpoint_v4", "192.0.2.1")
            .put("ipv4", "172.16.0.2")
            .put("ipv6", "2001:db8::2")
            .put("id", "account")
            .put("access_token", "\\".repeat(20_000))
        val profile = MasqueProfile.parse(large.toString())
        val failure = assertThrows(IOException::class.java) { store.save(DesktopMasqueSettings(profile)) }
        assertEquals("MASQUE profile file exceeds the size limit", failure.message)
        assertEquals(previous, store.load())
        assertEquals(1L, Files.list(directory).use { it.count() })
    }

    @Test
    fun `nonregular profile path is preserved on both load and save`() {
        Files.createDirectory(file)
        assertThrows(IOException::class.java) { store.load() }
        assertThrows(IOException::class.java) { store.save(DesktopMasqueSettings()) }
        assertTrue(Files.isDirectory(file))
        assertEquals(1L, Files.list(directory).use { it.count() })
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `a linked target remains untouched across rejected reads writes and clear`() {
        val target = Files.writeString(directory.resolve("other"), envelope().toString())
        Files.createSymbolicLink(file, target)
        assertThrows(IOException::class.java) { store.load() }
        assertThrows(IOException::class.java) { store.save(DesktopMasqueSettings(transport = MasqueTransport.H2)) }
        store.clear()
        assertFalse(Files.exists(file))
        assertEquals(envelope().toString(), Files.readString(target))
    }

    private fun envelope() = JSONObject().put("version", 1).put("profile", JSONObject.NULL).put("transport", "AUTO")
}
