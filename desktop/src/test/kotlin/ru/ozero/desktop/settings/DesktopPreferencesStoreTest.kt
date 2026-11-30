package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Properties

class DesktopPreferencesStoreTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `persists desktop split tunnel mode`() {
        val settingsFile = temporaryDirectory.resolve("settings.properties")
        val store = DesktopPreferencesStore(settingsFile)

        store.save(DesktopUserPreferences(splitTunnelMode = DesktopSplitTunnelMode.BYPASS_LAN))

        assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, DesktopPreferencesStore(settingsFile).load().splitTunnelMode)
    }

    @Test
    fun savePersistsOnlyAllowlistedKeysAndLoadIgnoresUnknownKeys() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(settingsFile)
        val preferences = DesktopUserPreferences(
            languageTag = "en-US",
            lastTabId = "settings.home",
            lastEngineId = "engine_singbox",
            selectedServerId = "server-42",
            autoConnect = true,
            singboxChainProfileIds = listOf("profile-wrapper-1", "profile-wrapper-2"),
            manualEngineId = DesktopEngineOption.BYEDPI.name,
            engineAutoPriority = listOf(DesktopEngineOption.SINGBOX.name, DesktopEngineOption.WARP.name),
            desktopProxyChainEnabled = true,
            operaRegion = "AS",
            operaSelection = "RANDOM",
            operaServerAddress = "vpn.example,198.51.100.8:443",
            singboxSortByName = true,
            urNetworkTermsAccepted = true,
        )

        store.save(preferences)

        val properties = readProperties(settingsFile)
        assertEquals(
            setOf(
                "languageTag", "lastTabId", "lastEngineId", "selectedServerId", "autoConnect",
                "splitTunnelMode", "manualEngineId", "engineAutoPriority", "desktopProxyChainEnabled",
                "singboxChainProfileIds", "operaRegion", "operaSelection", "operaServerAddress",
                "singboxSortByName", "urNetworkTermsAccepted",
            ),
            properties.stringPropertyNames(),
        )
        assertEquals(preferences, store.load())

        Files.writeString(
            settingsFile,
            "token=TOKEN_TEST_SENTINEL\nprofileJson=PROFILE_TEST_SENTINEL\npassword=PASSWORD_TEST_SENTINEL\n",
            StandardOpenOption.APPEND,
        )

        assertEquals(preferences, store.load())
    }

    @Test
    fun preferenceIdentifiersAndLanguageTagsEnforceLengthLimits() {
        val maxIdentifier = "a" + "b".repeat(127)
        val maxLanguageTag = (listOf("en") + List(6) { "abcdefgh" } + "abcdef").joinToString("-")
        assertEquals(128, maxIdentifier.length)
        assertEquals(63, maxLanguageTag.length)
        DesktopUserPreferences(
            languageTag = maxLanguageTag,
            lastTabId = maxIdentifier,
            lastEngineId = maxIdentifier,
            selectedServerId = maxIdentifier,
        )

        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(lastTabId = maxIdentifier + "b")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(languageTag = maxLanguageTag + "-a")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(selectedServerId = "server with whitespace")
        }
    }

    @Test
    fun enginePreferencesRequireKnownUniqueDesktopEngineIds() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(manualEngineId = "not-an-engine")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(engineAutoPriority = listOf("WARP", "WARP"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(engineAutoPriority = listOf("UNKNOWN"))
        }
    }

    @Test
    fun malformedEngineOrderFallsBackToAndroidDefaultPriority() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        Files.writeString(settingsFile, "manualEngineId=UNKNOWN\nengineAutoPriority=WARP,WARP\n")

        val loaded = DesktopPreferencesStore(settingsFile).load()

        assertEquals(null, loaded.manualEngineId)
        assertEquals(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, loaded.engineAutoPriority)
    }

    @Test
    fun oversizedPreferencesFileIsRejected() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        Files.write(settingsFile, ByteArray(MAX_FILE_SIZE_BYTES + 1) { 'x'.code.toByte() })

        val failure = assertThrows(IOException::class.java) {
            DesktopPreferencesStore(settingsFile).load()
        }

        assertEquals("Desktop preferences file exceeds the size limit", failure.message)
    }

    @Test
    fun malformedPropertiesEscapeFallsBackToDefaults() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        Files.writeString(settingsFile, "languageTag=\\uZZZZ\nlastEngineId=engine-1\n")

        assertEquals(DesktopUserPreferences(), DesktopPreferencesStore(settingsFile).load())
    }

    @Test
    fun saveReplacesPreferencesWithACompleteAllowlistedFileAndRemovesTemporaryFile() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(settingsFile)
        val previous = DesktopUserPreferences(
            languageTag = "de-DE",
            lastTabId = "old.tab",
            lastEngineId = "old-engine",
            selectedServerId = "old-server",
            autoConnect = false,
        )
        val replacement = DesktopUserPreferences(
            languageTag = "fr-CA",
            lastTabId = "new.tab",
            lastEngineId = "new-engine",
            selectedServerId = "new-server",
            autoConnect = true,
            singboxChainProfileIds = listOf("wrapper-profile"),
            manualEngineId = DesktopEngineOption.WARP.name,
            engineAutoPriority = listOf(DesktopEngineOption.BYEDPI.name, DesktopEngineOption.SINGBOX.name),
            operaServerAddress = "vpn.example,198.51.100.9:8443",
            urNetworkTermsAccepted = true,
        )
        store.save(previous)

        store.save(replacement)

        assertEquals(replacement, store.load())
        val persistedText = Files.readString(settingsFile)
        assertFalse(persistedText.contains("old.tab"))
        assertEquals(
            setOf(
                "languageTag", "lastTabId", "lastEngineId", "selectedServerId", "autoConnect",
                "splitTunnelMode", "manualEngineId", "engineAutoPriority", "desktopProxyChainEnabled",
                "singboxChainProfileIds", "operaRegion", "operaSelection", "operaServerAddress",
                "singboxSortByName", "urNetworkTermsAccepted",
            ),
            readProperties(settingsFile).stringPropertyNames(),
        )
        val hasTemporaryFile = Files.list(temporaryDirectory).use { paths ->
            paths.anyMatch { it.fileName.toString().startsWith(".ozero-preferences-") }
        }
        assertFalse(hasTemporaryFile)
        assertTrue(Files.isRegularFile(settingsFile))
    }

    @Test
    fun failedAtomicReplacementLeavesExistingTargetUntouchedAndCleansTemporaryFile() {
        val settingsPath = temporaryDirectory.resolve("preferences.properties")
        Files.createDirectory(settingsPath)
        val sentinelFile = settingsPath.resolve("preserve-me")
        Files.writeString(sentinelFile, "EXISTING_TARGET_SENTINEL")

        assertThrows(IOException::class.java) {
            DesktopPreferencesStore(settingsPath).save(DesktopUserPreferences(languageTag = "en-US"))
        }

        assertEquals("EXISTING_TARGET_SENTINEL", Files.readString(sentinelFile))
        val hasTemporaryFile = Files.list(temporaryDirectory).use { paths ->
            paths.anyMatch { it.fileName.toString().startsWith(".ozero-preferences-") }
        }
        assertFalse(hasTemporaryFile)
    }

    private fun readProperties(path: Path): Properties = Properties().also { properties ->
        Files.newInputStream(path).use { input -> properties.load(input) }
    }

    private companion object {
        const val MAX_FILE_SIZE_BYTES = 16 * 1024
    }
}
