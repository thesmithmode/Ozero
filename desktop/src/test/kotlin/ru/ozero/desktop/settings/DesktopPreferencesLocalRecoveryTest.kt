package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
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

    private fun edit(path: Path, update: Properties.() -> Unit) {
        val properties = Properties().also { saved -> Files.newInputStream(path).use(saved::load) }
        properties.update()
        Files.newOutputStream(path).use { properties.store(it, null) }
    }
}
