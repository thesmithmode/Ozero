package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow

class DesktopPreferencesLocalRecoveryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a server chosen in the fallback Opera region never inherits a different stored region`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        Files.createDirectory(path)
        assertThrows(IOException::class.java) { store.loadForStartup() }
        Files.delete(path)
        val original = DesktopUserPreferences(operaRegion = "AM", operaSelection = "FIRST", ipv6Enabled = true)
        DesktopPreferencesStore(path).save(original)
        val fallback = DesktopUserPreferences()
        val chosen = fallback.copy(operaServerAddress = "vpn.example,198.51.100.8:443")

        val saved = store.saveChange(fallback) {
            it.copy(
                operaRegion = chosen.operaRegion,
                operaSelection = chosen.operaSelection,
                operaServerAddress = chosen.operaServerAddress,
            )
        }

        assertEquals(chosen.copy(ipv6Enabled = true), saved)
        assertEquals(saved, DesktopPreferencesStore(path).load())
    }

    @Test
    fun `changing Opera region after recovery clears the server pinned in the old region`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        Files.createDirectory(path)
        assertThrows(IOException::class.java) { store.loadForStartup() }
        Files.delete(path)
        val pinned = DesktopUserPreferences(
            operaRegion = "AM",
            operaServerAddress = "vpn.example,198.51.100.8:443",
            ipv6Enabled = true,
        )
        DesktopPreferencesStore(path).save(pinned)
        val fallback = DesktopUserPreferences()
        val saved = store.saveChange(fallback) { it.copy(operaRegion = "AS", operaServerAddress = null) }

        assertEquals(pinned.copy(operaRegion = "AS", operaServerAddress = null), saved)
        assertEquals(saved, DesktopPreferencesStore(path).load())
    }

    @Test
    fun `changing the engine after recovery cannot reactivate a retired profile`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        Files.createDirectory(path)
        assertThrows(IOException::class.java) { store.loadForStartup() }
        val fallback = DesktopUserPreferences()
        Files.delete(path)
        Files.writeString(
            path,
            "manualEngineId=MasterDns\nlastEngineId=MasterDns\nselectedServerId=old\nautoConnect=true\n",
        )

        val saved = store.saveChange(fallback) { it.copy(manualEngineId = "WARP", lastEngineId = "WARP") }

        assertEquals("WARP", saved.manualEngineId)
        assertFalse(saved.autoConnect)
        assertNull(saved.selectedServerId)
        assertEquals(saved, DesktopPreferencesStore(path).load())
    }

    @Test
    fun `recovery refuses login registration when the recovered engine disables auto connect`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        Files.createDirectory(path)
        assertThrows(IOException::class.java) { store.loadForStartup() }
        Files.delete(path)
        val original = "manualEngineId=MasterDns\nlastEngineId=MasterDns\nautoConnect=true\n".toByteArray()
        Files.write(path, original)
        val fallback = DesktopUserPreferences()
        var registrations = 0

        assertThrows(IOException::class.java) {
            store.saveChange(fallback, DesktopLoginChange(null) { registrations++ }) {
                it.copy(autoConnect = true)
            }
        }

        assertEquals(0, registrations)
        assertArrayEquals(original, Files.readAllBytes(path))
        assertThrows(IOException::class.java) { store.save(fallback) }
    }

    @Test
    fun `recovery refuses a missing or damaged file and keeps protecting later writes`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        val damaged = "languageTag=\\uZZZZ\n".toByteArray()
        Files.write(path, damaged)
        val fallback = store.loadForStartup()
        val edited = fallback.copy(languageTag = "en")
        assertThrows(IOException::class.java) { store.saveChange(fallback) { it.copy(languageTag = "en") } }
        assertArrayEquals(damaged, Files.readAllBytes(path))
        Files.delete(path)
        assertThrows(IOException::class.java) { store.saveChange(fallback) { it.copy(languageTag = "en") } }
        assertTrue(Files.notExists(path))
        val recovered = "languageTag=fr\nlastTabId=home\nfutureSetting=keep\n".toByteArray()
        Files.write(path, recovered)
        assertThrows(IOException::class.java) { store.save(edited) }
        assertArrayEquals(recovered, Files.readAllBytes(path))
        val saved = store.saveChange(fallback) { it.copy(languageTag = "en") }
        assertEquals("en", saved.languageTag)
        assertEquals("home", saved.lastTabId)
        assertEquals(saved, store.load())
        val fields = Properties().apply { Files.newInputStream(path).use { load(it) } }
        assertEquals("keep", fields.getProperty("futureSetting"))
        store.save(saved.copy(languageTag = "es"))
        assertEquals("es", store.load().languageTag)
    }

    @Test
    fun `blocked parent fallback cannot overwrite a profile that becomes available later`() {
        val parent = directory.resolve("settings")
        Files.writeString(parent, "blocked")
        val path = parent.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        val fallback = store.loadMigratingLegacySetup { true }
        assertEquals(DesktopUserPreferences(), fallback)
        Files.delete(parent)
        Files.createDirectory(parent)
        val original = "languageTag=fr\n".toByteArray()
        Files.write(path, original)
        assertThrows(IOException::class.java) { store.save(fallback.copy(languageTag = "en")) }
        assertArrayEquals(original, Files.readAllBytes(path))
        assertEquals("fr", store.loadForStartup().languageTag)
    }

    @Test
    fun `unreadable startup preferences preserve existing file on save`() {
        val cases = listOf(
            "malformed" to "languageTag=\\uZZZZ\n".toByteArray(),
            "empty" to byteArrayOf(),
            "missing-value" to "languageTag=".toByteArray(),
            "partial-key" to "languageTa".toByteArray(),
        )
        for (migrate in listOf(false, true)) {
            for ((name, contents) in cases) {
                val path = directory.resolve("preferences-$migrate-$name.properties")
                Files.write(path, contents)
                val store = DesktopPreferencesStore(path)
                val loaded = if (migrate) store.loadMigratingLegacySetup { false } else store.loadForStartup()
                assertEquals(DesktopUserPreferences(), loaded, "$migrate $name")
                assertThrows(IOException::class.java) { store.save(loaded.copy(languageTag = "en")) }
                assertArrayEquals(contents, Files.readAllBytes(path), "$migrate $name")
            }
        }
    }

    @Test
    fun `only successful startup loading clears failed startup protection`() {
        for (migrate in listOf(false, true)) {
            val path = directory.resolve("preferences-$migrate.properties")
            val held = directory.resolve("held-$migrate.properties")
            val contents = "languageTag=en\nunknownFutureField=keep\n".toByteArray()
            Files.write(path, contents)
            val store = DesktopPreferencesStore(path)
            fun startup() = if (migrate) store.loadMigratingLegacySetup { false } else store.loadForStartup()
            Files.move(path, held)
            Files.createDirectory(path)
            assertThrows(IOException::class.java) { startup() }
            Files.delete(path)
            Files.move(held, path)
            assertEquals("en", store.load().languageTag)
            assertThrows(IOException::class.java) {
                store.save(DesktopUserPreferences(colorMode = DesktopColorMode.LIGHT))
            }
            assertArrayEquals(contents, Files.readAllBytes(path))
            val loaded = startup()
            Files.move(path, held)
            Files.createDirectory(path)
            assertThrows(IOException::class.java) { store.load() }
            Files.delete(path)
            Files.move(held, path)
            store.save(loaded.copy(colorMode = DesktopColorMode.LIGHT))
            assertEquals("en", store.load().languageTag)
            assertEquals(DesktopColorMode.LIGHT, store.load().colorMode)
        }
    }

    @Test
    fun `damaged individual URnetwork preferences do not discard unaffected choices`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        val original = DesktopUserPreferences(
            languageTag = "en",
            colorMode = DesktopColorMode.LIGHT,
            ipv6Enabled = true,
            urNetworkPerformance = UrnetworkDesktopPerformanceSettings(UrnetworkDesktopWindow.QUALITY, false, false),
            urNetworkLocation = UrnetworkDesktopLocationChoice(
                "11111111-1111-4111-8111-111111111111", "Example", "country", "DE",
            ),
            urNetworkProvideNetwork = UrnetworkDesktopProvideNetwork.ALL,
        )
        val cases = listOf(
            Triple("urNetworkPerformance", "{", original.copy(urNetworkPerformance = null)),
            Triple("urNetworkLocation", "{", original.copy(urNetworkLocation = null)),
            Triple(
                "urNetworkProvideNetwork", "AL",
                original.copy(urNetworkProvideNetwork = UrnetworkDesktopProvideNetwork.WIFI),
            ),
        )
        for ((key, damaged, expected) in cases) {
            store.save(original)
            edit(path) { setProperty(key, damaged) }
            val bytes = Files.readAllBytes(path)
            val recovered = store.load()
            assertEquals(expected, recovered, key)
            assertArrayEquals(bytes, Files.readAllBytes(path), "loading must not overwrite $key")
            store.save(recovered)
            assertEquals(expected, DesktopPreferencesStore(path).load(), "restart after saving $key")
        }
    }

    @Test
    fun `legacy transport preference follows old manual choice until independent explicit change`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        val old =
            DesktopUserPreferences(languageTag = "en", colorMode = DesktopColorMode.LIGHT, manualEngineId = "MASQUE")
        store.save(old)
        edit(path) { remove("warpTransportId") }
        val legacy = Files.readAllBytes(path)
        assertEquals(old, store.load())
        assertArrayEquals(legacy, Files.readAllBytes(path))

        val explicit = old.copy(warpTransportId = "WARP")
        store.save(explicit)
        assertEquals(explicit, DesktopPreferencesStore(path).load())
        edit(path) { setProperty("warpTransportId", "WAR") }
        assertEquals(old, store.load())
        store.save(explicit)
        assertEquals(explicit, DesktopPreferencesStore(path).load())
    }

    @Test
    fun `changing manual engine after recovery retains the independent legacy transport`() {
        val cases = listOf(
            Triple("MASQUE", "SINGBOX", null),
            Triple("MASQUE", "FPTN", "WAR"),
            Triple("SINGBOX", "MASQUE", null),
            Triple("MASQUE", "SINGBOX", "WARP"),
        )
        for ((originalEngine, newEngine, storedTransport) in cases) {
            val path = directory.resolve("preferences-$originalEngine-$newEngine-$storedTransport.properties")
            val store = DesktopPreferencesStore(path)
            Files.createDirectory(path)
            assertThrows(IOException::class.java) { store.loadForStartup() }
            Files.delete(path)
            val original = DesktopUserPreferences(manualEngineId = originalEngine, ipv6Enabled = true)
            DesktopPreferencesStore(path).save(original)
            edit(path) {
                if (storedTransport == null) {
                    remove("warpTransportId")
                } else {
                    setProperty("warpTransportId", storedTransport)
                }
                setProperty("unknownFutureField", "preserve")
            }
            val recovered = DesktopPreferencesStore(path).load()
            val expected = recovered.copy(manualEngineId = newEngine)

            assertEquals(
                expected,
                store.saveChange(DesktopUserPreferences()) { it.copy(manualEngineId = newEngine) },
            )
            assertEquals(expected, DesktopPreferencesStore(path).load())
            val persisted = Properties().also { saved -> Files.newInputStream(path).use(saved::load) }
            assertEquals(expected.warpTransportId, persisted.getProperty("warpTransportId"))
            assertEquals("preserve", persisted.getProperty("unknownFutureField"))
        }
    }

    private fun edit(path: Path, update: Properties.() -> Unit) {
        val properties = Properties().also { saved -> Files.newInputStream(path).use(saved::load) }
        properties.update()
        Files.newOutputStream(path).use { properties.store(it, null) }
    }
}
