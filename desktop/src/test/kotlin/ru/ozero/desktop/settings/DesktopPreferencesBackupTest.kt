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
import java.util.Properties

class DesktopPreferencesBackupTest {
    @TempDir
    lateinit var temporaryDirectory: Path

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

    private fun readProperties(path: Path): Properties = Properties().also { properties ->
        Files.newInputStream(path).use { input -> properties.load(input) }
    }

    private companion object {
        const val MAX_FILE_SIZE_BYTES = 16 * 1024
        const val FPTN_SERVER_ID = "fptn-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val BACKUP_FPTN_SERVER_ID = "fptn-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    }
}
