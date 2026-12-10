package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class DesktopWarpProfilePersistenceTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `successful profile save commits state before selecting the new profile`() {
        val original = profileSlot("Home WARP", "198.51.100.11:2408")
        val added = profileSlot("Travel WARP", "198.51.100.12:2408")
        val store = DesktopWarpProfileStore(directory.resolve("warp-profiles.json"))
        val savedProfiles = listOf(original)
        store.save(savedProfiles)
        var currentProfiles = savedProfiles
        var selectedProfileId = original.id
        val events = mutableListOf<String>()

        val saved = persistDesktopWarpProfiles(
            profiles = listOf(original, added),
            persist = store::save,
            commit = {
                currentProfiles = it
                events += "commit"
            },
            afterPersist = {
                selectedProfileId = added.id
                events += "select"
            },
            onFailure = { error("Saving should succeed: ${it.message}") },
        )

        assertTrue(saved)
        assertEquals(listOf("commit", "select"), events)
        assertEquals(listOf(original.id, added.id), currentProfiles.map(DesktopWarpProfileSlot::id))
        assertEquals(listOf(original.id, added.id), store.load().map(DesktopWarpProfileSlot::id))
        assertEquals(added.id, selectedProfileId)
    }

    @Test
    fun `failed profile saves preserve in-memory profiles selection and error`() {
        val original = profileSlot("Home WARP", "198.51.100.11:2408")
        val added = profileSlot("Travel WARP", "198.51.100.12:2408")
        val selected = profileSlot("Backup WARP", "198.51.100.13:2408")
        val profileFile = directory.resolve("warp-profiles.json")
        val store = DesktopWarpProfileStore(profileFile)
        val savedProfiles = listOf(original, selected)
        store.save(savedProfiles)
        Files.delete(profileFile)
        Files.createDirectory(profileFile)
        var currentProfiles = savedProfiles
        var selectedProfileId = original.id
        var errorMessage: String? = null
        var selectionWrites = 0

        listOf(listOf(original, selected, added), listOf(selected)).forEach { changedProfiles ->
            val saved = persistDesktopWarpProfiles(
                profiles = changedProfiles,
                persist = store::save,
                commit = { currentProfiles = it },
                afterPersist = {
                    selectionWrites++
                    selectedProfileId = changedProfiles.firstOrNull()?.id.orEmpty()
                },
                onFailure = { errorMessage = "Could not save WARP profile: ${it.message}" },
            )

            assertFalse(saved)
            assertEquals(savedProfiles.map(DesktopWarpProfileSlot::id), currentProfiles.map(DesktopWarpProfileSlot::id))
            assertEquals(original.id, selectedProfileId)
            assertEquals(0, selectionWrites)
            assertTrue(errorMessage.orEmpty().contains("Could not save WARP profile"))
        }
    }

    @Test
    fun `selected profile deletion remains resolvable when preference persistence fails`() {
        val selected = profileSlot("Home WARP", "198.51.100.11:2408")
        val remaining = profileSlot("Travel WARP", "198.51.100.12:2408")
        val profileStore = DesktopWarpProfileStore(directory.resolve("warp-profiles.json"))
        profileStore.save(listOf(selected, remaining))
        val preferencesFile = directory.resolve("preferences.properties")
        val preferencesStore = DesktopPreferencesStore(preferencesFile)
        val initialPreferences = DesktopUserPreferences(
            lastEngineId = "warp",
            selectedServerId = "warp-profile-${selected.id}",
        )
        preferencesStore.save(initialPreferences)
        val persistedPreferences = Files.readAllBytes(preferencesFile)
        val preferencesSentinel = preferencesFile.resolve("protected")
        val updatedProfiles = listOf(remaining)
        Files.delete(preferencesFile)
        Files.createDirectory(preferencesFile)
        Files.writeString(preferencesSentinel, "keep")
        var currentProfiles = listOf(selected, remaining)
        var preferencesError: String? = null

        val saved = persistDesktopWarpProfiles(
            profiles = updatedProfiles,
            persist = profileStore::save,
            commit = { currentProfiles = it },
            afterPersist = {
                runCatching {
                    preferencesStore.save(initialPreferences.copy(selectedServerId = "warp-profile-${remaining.id}"))
                }.onFailure { preferencesError = it.message }
            },
            onFailure = { error("Profile save should succeed: ${it.message}") },
        )

        assertTrue(saved)
        assertEquals(listOf(remaining.id), currentProfiles.map(DesktopWarpProfileSlot::id))
        assertEquals(listOf(remaining.id), profileStore.load().map(DesktopWarpProfileSlot::id))
        assertTrue(preferencesError != null)

        Files.delete(preferencesSentinel)
        Files.delete(preferencesFile)
        Files.write(preferencesFile, persistedPreferences)
        val reloadedPreferences = preferencesStore.load()
        assertEquals("warp-profile-${selected.id}", reloadedPreferences.selectedServerId)
        assertEquals(
            remaining.id,
            resolveDesktopWarpProfile(
                profileStore.load(),
                reloadedPreferences.selectedServerId?.removePrefix("warp-profile-"),
            )?.id,
        )
    }

    private fun profileSlot(name: String, endpoint: String): DesktopWarpProfileSlot {
        val profile = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32
                DNS = 1.1.1.1

                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = $endpoint
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        }
        return DesktopWarpProfileSlot(UUID.randomUUID().toString(), name, profile)
    }
}
