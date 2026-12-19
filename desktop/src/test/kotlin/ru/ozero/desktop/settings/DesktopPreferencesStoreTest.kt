package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.opera.OperaServerAddress
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Properties
import java.util.prefs.Preferences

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
    fun `new preferences use Android desktop priority without accepting URnetwork terms`() {
        val settingsFile = temporaryDirectory.resolve("new-preferences.properties")

        val loaded = DesktopPreferencesStore(settingsFile).load()

        assertEquals(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, loaded.engineAutoPriority)
        assertFalse(loaded.urNetworkTermsAccepted)
    }

    @Test
    fun `color mode defaults to dark like Android and preserves explicit choice`() {
        val settingsFile = temporaryDirectory.resolve("color-mode.properties")
        val store = DesktopPreferencesStore(settingsFile)

        assertEquals(DesktopColorMode.DARK, store.load().colorMode)
        store.save(DesktopUserPreferences(colorMode = DesktopColorMode.SYSTEM))
        assertEquals(DesktopColorMode.SYSTEM, store.load().colorMode)
        store.save(DesktopUserPreferences(colorMode = DesktopColorMode.LIGHT))
        assertEquals(DesktopColorMode.LIGHT, store.load().colorMode)

        Files.writeString(settingsFile, "colorMode=UNKNOWN\n")
        assertEquals(DesktopColorMode.DARK, store.load().colorMode)
    }

    @Test
    fun legacyFileModesAreIgnoredWithoutLosingPreferencesOrPendingOnboarding() {
        for (mode in listOf("SIMPLE", "EXPERT", "UNKNOWN")) {
            val file = temporaryDirectory.resolve("mode-$mode.properties")
            Files.writeString(
                file,
                "appMode=$mode\nlanguageTag=en\nautoConnect=true\n" +
                    "urNetworkTermsAccepted=true\nonboardingPending=true\n",
            )
            val store = DesktopPreferencesStore(file)
            val loaded = store.loadMigratingLegacySetup()
            assertEquals(
                DesktopUserPreferences(languageTag = "en", autoConnect = true, urNetworkTermsAccepted = true),
                loaded,
            )
            assertEquals(mode, readProperties(file).getProperty("appMode"))
            store.save(loaded, onboardingPending = true)
            assertFalse(readProperties(file).containsKey("appMode"))
            assertTrue(store.onboardingPending())
            assertEquals(loaded, store.load())
        }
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
            ipv6Enabled = true,
            dnsPresetId = "yandex",
            singboxChainProfileIds = listOf("profile-wrapper-1", "profile-wrapper-2"),
            manualEngineId = DesktopEngineOption.BYEDPI.name,
            engineAutoPriority = listOf(DesktopEngineOption.SINGBOX.name, DesktopEngineOption.WARP.name),
            desktopProxyChainEnabled = true,
            operaRegion = "AS",
            operaSelection = "RANDOM",
            operaServerAddress = "vpn.example,198.51.100.8:443",
            fptnServerId = FPTN_SERVER_ID,
            singboxSortByName = true,
            urNetworkTermsAccepted = true,
        )

        store.save(preferences)

        val properties = readProperties(settingsFile)
        assertEquals(
            setOf(
                "languageTag", "lastTabId", "lastEngineId", "selectedServerId", "autoConnect",
                "splitTunnelMode", "ipv6Enabled", "dnsPresetId", "manualEngineId", "engineAutoPriority",
                "desktopProxyChainEnabled",
                "singboxChainProfileIds", "operaRegion", "operaSelection", "operaServerAddress",
                "fptnSniDomain", "fptnServerId",
                "singboxSortByName", "urNetworkTermsAccepted", "colorMode",
            ),
            properties.stringPropertyNames(),
        )
        assertEquals(FPTN_SERVER_ID, properties.getProperty("fptnServerId"))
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
            fptnServerId = FPTN_SERVER_ID,
        )

        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(lastTabId = maxIdentifier + "b")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(fptnServerId = "private.example")
        }

        val settings = temporaryDirectory.resolve("stale-fptn-selection.properties")
        Files.writeString(settings, "fptnServerId=private.example\n")
        assertEquals(null, DesktopPreferencesStore(settings).load().fptnServerId)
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
    fun singboxChainProfileIdsMustBeBoundedUniqueIdentifiers() {
        val maximumList = List(8) { "profile-$it" }
        DesktopUserPreferences(singboxChainProfileIds = maximumList)

        listOf(
            List(9) { "profile-$it" },
            listOf("valid-profile", "invalid profile"),
            listOf("same-profile", "same-profile"),
        ).forEach { ids ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopUserPreferences(singboxChainProfileIds = ids)
            }
        }
    }

    @Test
    fun engineAutoPriorityMustBeNonEmptyAndFitDesktopEngineChoices() {
        val allDesktopEngines = DESKTOP_SELECTABLE_ENGINE_IDS.toList()
        DesktopUserPreferences(engineAutoPriority = allDesktopEngines)

        listOf(
            emptyList(),
            allDesktopEngines + allDesktopEngines.first(),
            listOf("UNKNOWN"),
            listOf(allDesktopEngines.first(), allDesktopEngines.first()),
        ).forEach { priority ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopUserPreferences(engineAutoPriority = priority)
            }
        }
    }

    @Test
    fun operaPreferencesAcceptOnlySupportedSelectionsAndPinnedServerEntries() {
        listOf("EU", "AS", "AM").forEach { region ->
            listOf("FIRST", "RANDOM", "FASTEST").forEach { selection ->
                DesktopUserPreferences(operaRegion = region, operaSelection = selection)
            }
        }

        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(operaRegion = "AF")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(operaSelection = "UNKNOWN")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(operaServerAddress = "not-an-address")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(operaServerAddress = "a".repeat(OperaServerAddress.MAX_STORED_LENGTH + 1))
        }
    }

    @Test
    fun fptnSniAndServerIdentityRequireBoundedDesktopValues() {
        DesktopUserPreferences(fptnSniDomain = "a", fptnServerId = FPTN_SERVER_ID)
        DesktopUserPreferences(fptnSniDomain = "a".repeat(253))

        listOf("", ".example.com", "example.com.", "host name", "a".repeat(254)).forEach { host ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopUserPreferences(fptnSniDomain = host)
            }
        }
        listOf("fptn-${"a".repeat(63)}", "fptn-${"g".repeat(64)}").forEach { serverId ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopUserPreferences(fptnServerId = serverId)
            }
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
    fun unsupportedStoredValuesFallBackWithoutDiscardingKnownPreferences() {
        val settingsFile = temporaryDirectory.resolve("unsupported-preferences.properties")
        Files.writeString(
            settingsFile,
            """languageTag=not_a_tag
                lastTabId=not a tab
                lastEngineId=unknown engine
                selectedServerId=not a server
                autoConnect=true
                splitTunnelMode=UNKNOWN
                ipv6Enabled=true
                dnsPresetId=unknown
                manualEngineId=UNKNOWN
                singboxChainProfileIds=profile-one,profile-one
                engineAutoPriority=WARP,WARP
                desktopProxyChainEnabled=yes
                operaRegion=AF
                operaSelection=UNKNOWN
                operaServerAddress=not-an-address
                fptnSniDomain=not a host
                fptnServerId=not-an-id
                singboxSortByName=true
                urNetworkTermsAccepted=true
                colorMode=UNKNOWN
                appMode=UNKNOWN
            """.trimIndent(),
        )

        val loaded = DesktopPreferencesStore(settingsFile).load()

        assertEquals(
            DesktopUserPreferences(
                autoConnect = true,
                ipv6Enabled = true,
                singboxSortByName = true,
                urNetworkTermsAccepted = true,
            ),
            loaded,
        )
    }

    @Test
    fun malformedExistingPreferencesDoNotStartLegacyMigration() {
        val settingsFile = temporaryDirectory.resolve("malformed-preferences.properties")
        val malformedContents = "languageTag=\\uZZZZ\n"
        Files.writeString(settingsFile, malformedContents)
        assertEquals(DesktopUserPreferences(), DesktopPreferencesStore(settingsFile).loadMigratingLegacySetup())
        assertEquals(malformedContents, Files.readString(settingsFile))
    }

    @Test
    fun legacyMarkerReadFailurePreservesLoadedPreferences() {
        val file = temporaryDirectory.resolve("unavailable-marker.properties")
        Files.writeString(file, "appMode=EXPERT\nlanguageTag=en\nautoConnect=true\nonboardingPending=true\n")
        val store = DesktopPreferencesStore(file)
        val expected = DesktopUserPreferences(languageTag = "en", autoConnect = true)
        val legacy = Preferences.userRoot().node("ru/ozero/desktop")
        val previous = legacy.get("app_mode", null)
        try {
            legacy.put("app_mode", "EXPERT")
            val loaded = store.loadMigratingLegacySetup { throw SecurityException("Unavailable") }
            assertEquals(expected, loaded)
            assertEquals("EXPERT", legacy.get("app_mode", null))
            assertTrue(store.onboardingPending())
            assertEquals("EXPERT", readProperties(file).getProperty("appMode"))
            store.save(loaded, onboardingPending = true)
            assertEquals(expected, store.load())
            assertTrue(store.onboardingPending())
            assertFalse(readProperties(file).containsKey("appMode"))
        } finally {
            if (previous == null) legacy.remove("app_mode") else legacy.put("app_mode", previous)
            runCatching { legacy.flush() }
        }
    }

    @Test
    fun legacyMarkerSurvivesFailedReplacement() {
        val legacy = Preferences.userRoot().node("ru/ozero/desktop")
        val previous = legacy.get("app_mode", null)
        val blockedParent = temporaryDirectory.resolve("not-a-directory")
        Files.writeString(blockedParent, "blocked")
        try {
            legacy.put("app_mode", "EXPERT")
            val store = DesktopPreferencesStore(blockedParent.resolve("settings.properties"))
            assertEquals(DesktopUserPreferences(), store.loadMigratingLegacySetup())
            assertTrue(DesktopPreferencesStore.hasLegacySetupMarker())
            assertEquals("EXPERT", legacy.get("app_mode", null))
        } finally {
            if (previous == null) legacy.remove("app_mode") else legacy.put("app_mode", previous)
            runCatching { legacy.flush() }
        }
    }

    @Test
    fun legacyBackupVersionsRequireTheirOriginalFields() {
        val backup = temporaryDirectory.resolve("legacy-backup.properties")
        val store = DesktopPreferencesStore(temporaryDirectory.resolve("settings.properties"))
        for (mode in listOf("SIMPLE", "EXPERT")) {
            Files.writeString(backup, "schemaVersion=2\nautoConnect=true\nappMode=$mode\nlanguageTag=en\n")
            assertEquals(DesktopUserPreferences(autoConnect = true, languageTag = "en"), store.importBackup(backup))
        }
        Files.writeString(backup, "schemaVersion=1\nautoConnect=true\n")
        assertTrue(store.importBackup(backup).autoConnect)
    }

    @Test
    fun legacyJavaMarkersCompleteSetupAndAreCleared() {
        val legacy = Preferences.userRoot().node("ru/ozero/desktop")
        val previous = legacy.get("app_mode", null)
        try {
            for (mode in listOf("SIMPLE", "EXPERT", "UNKNOWN")) {
                val file = temporaryDirectory.resolve("legacy-$mode.properties")
                legacy.put("app_mode", mode)
                assertTrue(DesktopPreferencesStore.hasLegacySetupMarker())
                val store = DesktopPreferencesStore(file)
                assertEquals(DesktopUserPreferences(), store.loadMigratingLegacySetup())
                assertTrue(Files.exists(file))
                assertFalse(store.onboardingPending())
                assertFalse(readProperties(file).containsKey("appMode"))
                assertFalse(DesktopPreferencesStore.hasLegacySetupMarker())
            }
            val file = temporaryDirectory.resolve("existing-mode.properties")
            val store = DesktopPreferencesStore(file)
            val expected = DesktopUserPreferences(languageTag = "en", ipv6Enabled = true)
            store.save(expected, onboardingPending = true)
            legacy.put("app_mode", "EXPERT")
            assertEquals(expected, store.loadMigratingLegacySetup())
            assertTrue(store.onboardingPending())
            assertFalse(DesktopPreferencesStore.hasLegacySetupMarker())
        } finally {
            if (previous == null) legacy.remove("app_mode") else legacy.put("app_mode", previous)
            runCatching { legacy.flush() }
        }
    }

    @Test
    fun preferencesLoadRejectsDirectoryWithoutChangingItsContents() {
        val settingsDirectory = temporaryDirectory.resolve("settings.properties")
        Files.createDirectory(settingsDirectory)
        val sentinel = settingsDirectory.resolve("preserve-me")
        Files.writeString(sentinel, "existing-data")

        val failure = assertThrows(IOException::class.java) {
            DesktopPreferencesStore(settingsDirectory).load()
        }

        assertEquals("Desktop preferences path is not a regular file", failure.message)
        assertEquals("existing-data", Files.readString(sentinel))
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
                "splitTunnelMode", "ipv6Enabled", "dnsPresetId", "manualEngineId", "engineAutoPriority",
                "desktopProxyChainEnabled",
                "singboxChainProfileIds", "operaRegion", "operaSelection", "operaServerAddress",
                "fptnSniDomain",
                "singboxSortByName", "urNetworkTermsAccepted", "colorMode",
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

    @Test
    fun exportBackupWritesVersionedNonSecretAllowlistAndImportRestoresIt() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        val backupFile = temporaryDirectory.resolve("backup.properties")
        val store = DesktopPreferencesStore(settingsFile)
        store.save(DesktopUserPreferences(fptnServerId = FPTN_SERVER_ID))
        val preferences = DesktopUserPreferences(
            languageTag = "en-GB",
            lastTabId = "home.main",
            lastEngineId = "engine_warp",
            selectedServerId = "server-7",
            fptnServerId = BACKUP_FPTN_SERVER_ID,
            autoConnect = true,
            ipv6Enabled = true,
            dnsPresetId = "adguard",
            singboxChainProfileIds = listOf("profile-one", "profile-two"),
            manualEngineId = DesktopEngineOption.BYEDPI.name,
            urNetworkTermsAccepted = true,
            colorMode = DesktopColorMode.DARK,
        )

        store.exportBackup(backupFile, preferences)

        assertEquals(
            setOf(
                "schemaVersion", "languageTag", "lastTabId", "lastEngineId", "selectedServerId",
                "autoConnect", "ipv6Enabled", "dnsPresetId", "singboxChainProfileIds", "urNetworkTermsAccepted",
                "colorMode",
            ),
            readProperties(backupFile).stringPropertyNames(),
        )
        assertEquals("3", readProperties(backupFile).getProperty("schemaVersion"))
        assertFalse(readProperties(backupFile).containsKey("fptnServerId"))

        val imported = store.importBackup(backupFile)

        assertEquals(
            DesktopUserPreferences(
                languageTag = "en-GB",
                lastTabId = "home.main",
                lastEngineId = "engine_warp",
                selectedServerId = "server-7",
                fptnServerId = FPTN_SERVER_ID,
                autoConnect = true,
                ipv6Enabled = true,
                dnsPresetId = "adguard",
                singboxChainProfileIds = listOf("profile-one", "profile-two"),
                urNetworkTermsAccepted = true,
                colorMode = DesktopColorMode.DARK,
            ),
            imported,
        )
        assertEquals(imported, store.load())
    }

    @Test
    fun exportBackupCannotReplaceLivePreferencesFile() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(settingsFile)
        store.save(DesktopUserPreferences(languageTag = "fr-FR"))
        val before = Files.readString(settingsFile)

        val failure = assertThrows(IOException::class.java) {
            store.exportBackup(settingsFile, DesktopUserPreferences(languageTag = "en-US"))
        }

        assertEquals("A backup cannot overwrite the live preferences file", failure.message)
        assertEquals(before, Files.readString(settingsFile))
    }

    @Test
    fun importBackupRejectsMissingFilesUnsupportedFieldsAndInvalidVersion() {
        val store = DesktopPreferencesStore(temporaryDirectory.resolve("preferences.properties"))
        val missing = temporaryDirectory.resolve("missing.properties")
        assertThrows(IOException::class.java) { store.importBackup(missing) }

        val unsupported = temporaryDirectory.resolve("unsupported.properties")
        Files.writeString(unsupported, "schemaVersion=1\nautoConnect=false\nunsupportedField=value\n")
        assertThrows(IOException::class.java) { store.importBackup(unsupported) }

        val version = temporaryDirectory.resolve("version.properties")
        Files.writeString(version, "schemaVersion=99\nautoConnect=false\n")
        assertThrows(IOException::class.java) { store.importBackup(version) }
    }

    @Test
    fun importBackupRejectsDirectoriesAndOversizedFiles() {
        val store = DesktopPreferencesStore(temporaryDirectory.resolve("preferences.properties"))
        val directory = temporaryDirectory.resolve("backup-directory")
        Files.createDirectory(directory)
        assertThrows(IOException::class.java) { store.importBackup(directory) }

        val oversized = temporaryDirectory.resolve("oversized.properties")
        Files.write(oversized, ByteArray(MAX_FILE_SIZE_BYTES + 1) { 'x'.code.toByte() })
        val failure = assertThrows(IOException::class.java) { store.importBackup(oversized) }
        assertEquals("Desktop preferences backup exceeds the size limit", failure.message)
    }

    @Test
    fun importBackupRejectsMalformedValuesAndPreservesCurrentPreferences() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(settingsFile)
        val existing = DesktopUserPreferences(languageTag = "de-DE", autoConnect = true)
        store.save(existing)
        val invalidBackups = listOf(
            """schemaVersion=1
                autoConnect=yes
            """.trimIndent(),
            """schemaVersion=1
                autoConnect=false
                singboxChainProfileIds=bad id
            """.trimIndent(),
            """schemaVersion=1
                autoConnect=false
                languageTag=not_a_tag
            """.trimIndent(),
            """schemaVersion=1
                autoConnect=false
                singboxChainProfileIds=one,one
            """.trimIndent(),
        )

        invalidBackups.forEachIndexed { index, contents ->
            val backup = temporaryDirectory.resolve("invalid-$index.properties")
            Files.writeString(backup, contents)
            assertThrows(IOException::class.java) { store.importBackup(backup) }
            assertEquals(existing, store.load())
        }
    }

    @Test
    fun importBackupRejectsMalformedPropertiesEscapes() {
        val backup = temporaryDirectory.resolve("malformed.properties")
        Files.writeString(backup, "schemaVersion=\\uZZZZ\nautoConnect=false\n")

        val failure = assertThrows(IOException::class.java) {
            DesktopPreferencesStore(temporaryDirectory.resolve("preferences.properties")).importBackup(backup)
        }

        assertEquals("Desktop preferences backup is malformed", failure.message)
    }

    private fun readProperties(path: Path): Properties = Properties().also { properties ->
        Files.newInputStream(path).use { input -> properties.load(input) }
    }

    private companion object {
        const val MAX_FILE_SIZE_BYTES = 16 * 1024
        const val FPTN_SERVER_ID = "fptn-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val BACKUP_FPTN_SERVER_ID = "fptn-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    }

    @Test
    fun `versioned import rejects malformed choices without completing pending onboarding`() {
        val path = temporaryDirectory.resolve("settings.properties")
        val backup = temporaryDirectory.resolve("backup.properties")
        val store = DesktopPreferencesStore(path)
        store.save(DesktopUserPreferences(autoConnect = true), onboardingPending = true)
        val before = Files.readString(path)
        val cases = listOf(
            "schemaVersion=2" to "version is unsupported",
            "schemaVersion=1\nipv6Enabled=yes" to "invalid IPv6 value",
            "schemaVersion=1\nurNetworkTermsAccepted=1" to "invalid urNetwork terms value",
            "schemaVersion=1\ncolorMode=AUTO_INVALID" to "invalid color mode",
            "schemaVersion=2\nappMode=UNKNOWN" to "invalid app mode",
            "schemaVersion=3\nappMode=EXPERT" to "unsupported fields",
            "schemaVersion=1\nsingboxChainProfileIds=a,b,c,d,e,f,g,h,i" to "invalid sing-box chain",
        )
        cases.forEach { (properties, reason) ->
            Files.writeString(backup, "autoConnect=false\n$properties\n")
            val failure = assertThrows(IOException::class.java) { store.importBackup(backup) }
            assertTrue(failure.message.orEmpty().endsWith(reason), properties)
            assertEquals(before, Files.readString(path))
            assertTrue(store.onboardingPending())
        }
    }

    @Test
    fun `legacy backup defaults missing choices and preserves maximum chain order`() {
        val path = temporaryDirectory.resolve("settings.properties")
        val backup = temporaryDirectory.resolve("backup.properties")
        val store = DesktopPreferencesStore(path)
        store.save(DesktopUserPreferences(autoConnect = true), onboardingPending = true)
        Files.writeString(
            backup,
            "schemaVersion=1\nautoConnect=false\ndnsPresetId=obsolete\nsingboxChainProfileIds=h,g,f,e,d,c,b,a\n",
        )
        val restored = store.importBackup(backup)
        assertEquals(DesktopUserPreferences(singboxChainProfileIds = "h,g,f,e,d,c,b,a".split(',')), restored)
        assertEquals(restored, DesktopPreferencesStore(path).load())
        assertFalse(store.onboardingPending())
    }

    @Test
    fun `stored list failures fall back independently while retaining valid flags`() {
        val path = temporaryDirectory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        val cases = listOf(
            "singboxChainProfileIds=a,b,c,d,e,f,g,h,i",
            "singboxChainProfileIds=a,bad id",
            "engineAutoPriority=" + List(DESKTOP_SELECTABLE_ENGINE_IDS.size + 1) { "WARP" }.joinToString(","),
            "engineAutoPriority=WARP,UNKNOWN",
            "operaServerAddress=" + "a".repeat(OperaServerAddress.MAX_STORED_LENGTH + 1),
            "fptnSniDomain=" + "a".repeat(254),
        )
        cases.forEach { field ->
            Files.writeString(path, "autoConnect=true\n$field\n")
            assertEquals(DesktopUserPreferences(autoConnect = true), store.load(), field.substringBefore('='))
        }
        assertThrows(IllegalArgumentException::class.java) { DesktopUserPreferences(lastEngineId = "bad id") }
    }

    @Test
    fun `minimal backup omits absent optional fields and restores explicit flags after replacement`() {
        val path = temporaryDirectory.resolve("preferences.properties")
        val backup = temporaryDirectory.resolve("backup.properties")
        val store = DesktopPreferencesStore(path)
        val preferences = DesktopUserPreferences(ipv6Enabled = true, urNetworkTermsAccepted = true)
        store.save(preferences)
        store.exportBackup(backup)
        val keys = readProperties(backup).stringPropertyNames()
        val optional = setOf("languageTag", "lastTabId", "lastEngineId", "selectedServerId", "singboxChainProfileIds")
        assertTrue(keys.intersect(optional).isEmpty())
        store.save(DesktopUserPreferences())
        assertEquals(preferences, store.importBackup(backup))
        assertEquals(preferences, store.load())
    }
}
