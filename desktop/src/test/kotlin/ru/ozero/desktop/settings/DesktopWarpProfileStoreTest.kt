package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class DesktopWarpProfileStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a newly saved profile is selected even without a persisted selection`() {
        val store = DesktopWarpProfileStore(directory.resolve("warp-profiles.json"))
        val generated = slot()

        assertEquals(null, resolveDesktopWarpProfile(store.load(), null))
        store.save(listOf(generated))

        val profiles = store.load()
        assertEquals(generated.id, resolveDesktopWarpProfile(profiles, null)?.id)
        assertEquals(generated.id, resolveDesktopWarpProfile(profiles, "missing-id")?.id)
        val newer = slot()
        assertEquals(newer.id, resolveDesktopWarpProfile(profiles + newer, newer.id)?.id)
    }

    @Test
    fun `profiles persist in normalized format and reload without source comments`() {
        val file = directory.resolve("warp-profiles.json")
        val store = DesktopWarpProfileStore(file)
        val slot = DesktopWarpProfileSlot(
            id = UUID.randomUUID().toString(),
            name = "Primary",
            profile = parseProfile(),
        )

        store.save(listOf(slot))
        val loaded = store.load()

        assertEquals(1, loaded.size)
        assertEquals(slot.id, loaded.single().id)
        assertEquals(slot.name, loaded.single().name)
        assertEquals(slot.profile.config.privateKey, loaded.single().profile.config.privateKey)
        assertFalse(Files.readString(file).contains("local-only comment"))
    }

    @Test
    fun `profile files are private on POSIX systems`() {
        val file = directory.resolve("warp-profiles.json")
        DesktopWarpProfileStore(file).save(listOf(slot()))

        val permissions = try {
            Files.getPosixFilePermissions(file)
        } catch (_: UnsupportedOperationException) {
            assumeTrue(false, "POSIX permissions are unavailable on this runner")
            return
        }

        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), permissions)
    }

    @Test
    fun `profile store rejects symlinked data path`() {
        val target = directory.resolve("outside.json")
        Files.writeString(target, "keep")
        val file = directory.resolve("warp-profiles.json")
        try {
            Files.createSymbolicLink(file, target.fileName)
        } catch (_: Exception) {
            assumeTrue(false, "Symbolic links are unavailable on this runner")
        }

        val failure = assertThrows(IOException::class.java) {
            DesktopWarpProfileStore(file).load()
        }

        assertEquals("Desktop WARP profile path is not a regular file", failure.message)
        assertEquals("keep", Files.readString(target))
    }

    @Test
    fun `profile count is bounded before saving`() {
        val profiles = List(51) { slot() }

        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpProfileStore(directory.resolve("warp-profiles.json")).save(profiles)
        }
        assertTrue(Files.notExists(directory.resolve("warp-profiles.json")))
    }

    @Test
    fun `profile store rejects path traversal names on load and save`() {
        val file = directory.resolve("warp-profiles.json")
        val store = DesktopWarpProfileStore(file)
        val original = byteArrayOf(0, 1, 2, 0xff.toByte())
        Files.write(file, original)

        listOf("../outside", "..\\outside").forEach { name ->
            Files.write(file, original)
            assertThrows(IllegalArgumentException::class.java) {
                store.save(listOf(slot().copy(name = name)))
            }
            assertEquals(original.toList(), Files.readAllBytes(file).toList())

            Files.writeString(
                file,
                JSONObject()
                    .put("version", 1)
                    .put(
                        "profiles",
                        JSONArray().put(
                            JSONObject()
                                .put("id", UUID.randomUUID().toString())
                                .put("name", name)
                                .put("config", slot().profile.runtimeConfig()),
                        ),
                    )
                    .toString(),
            )
            assertThrows(IOException::class.java) { store.load() }
        }
    }

    private fun slot(): DesktopWarpProfileSlot = DesktopWarpProfileSlot(
        id = UUID.randomUUID().toString(),
        name = "Profile",
        profile = parseProfile(),
    )

    private fun parseProfile(): DesktopWarpProfile = when (
        val result = DesktopWarpProfile.parse(
            """
            # local-only comment
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            PersistentKeepalive = 25
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> result.profile
        else -> error("Test profile must parse")
    }
}
