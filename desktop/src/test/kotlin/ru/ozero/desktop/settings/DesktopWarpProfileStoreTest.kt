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
    fun `profile store rejects malformed roots entries identifiers and configs`() {
        val file = directory.resolve("warp-profiles.json")
        val store = DesktopWarpProfileStore(file)
        val valid = slot()
        fun item(id: Any = valid.id, name: Any = valid.name, config: Any = valid.profile.runtimeConfig()) =
            JSONObject().put("id", id).put("name", name).put("config", config)
        fun root(profiles: Any, version: Any = 1) = JSONObject().put("version", version).put("profiles", profiles)
        val malformedRoots = listOf(
            JSONObject().put("version", 1).put("profiles", JSONArray()).put("unexpected", true),
            root(JSONArray(), version = 3),
            root(JSONObject()),
        )
        val malformedLists = listOf(
            root(JSONArray().put("not-an-object")),
            root(JSONArray().put(item().put("unexpected", true))),
            root(JSONArray().put(JSONObject().put("id", valid.id))),
            root(JSONArray().put(item(id = "not-a-uuid"))),
            root(JSONArray().put(item(name = "\n"))),
            root(JSONArray().put(item(config = " "))),
            root(JSONArray().put(item(config = "x".repeat(65_537)))),
            root(JSONArray().put(item(config = "not a WARP profile"))),
            root(JSONArray().put(item(id = 7))),
            root(JSONArray().put(item(name = 7))),
            root(JSONArray().put(item(config = 7))),
            root(JSONArray().put(item()).put(item())),
        )

        (malformedRoots + malformedLists).forEach { malformed ->
            Files.writeString(file, malformed.toString())
            assertThrows(IOException::class.java) { store.load() }
        }

        val tooManyProfiles = JSONArray()
        repeat(51) { tooManyProfiles.put(item(id = UUID.randomUUID().toString())) }
        Files.writeString(file, root(tooManyProfiles).toString())
        assertThrows(IOException::class.java) { store.load() }
    }

    @Test
    fun `unsupported peer configuration in the catalog is rejected without modifying it`() {
        val file = directory.resolve("warp-profiles.json")
        val store = DesktopWarpProfileStore(file)
        val valid = slot()
        val item = JSONObject()
            .put("id", valid.id)
            .put("name", valid.name)
            .put("config", valid.profile.runtimeConfig() + "\nPresharedKey = secret-value")
        val unsupported = JSONObject().put("version", 1).put("profiles", JSONArray().put(item))
        val bytes = unsupported.toString().toByteArray()
        Files.write(file, bytes)
        assertThrows(IOException::class.java) { store.load() }
        assertTrue(bytes.contentEquals(Files.readAllBytes(file)))
    }

    @Test
    fun `profile store rejects file larger than the maximum before parsing`() {
        val file = directory.resolve("warp-profiles.json")
        Files.writeString(file, " ".repeat(4_194_305))

        val failure = assertThrows(IOException::class.java) {
            DesktopWarpProfileStore(file).load()
        }

        assertEquals("Desktop WARP profile file exceeds the size limit", failure.message)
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
    fun `profile store rejects malformed and duplicate ids and unsafe names before writing`() {
        val file = directory.resolve("warp-profiles.json")
        val store = DesktopWarpProfileStore(file)
        val valid = slot()
        val invalidProfiles = listOf(
            listOf(valid.copy(id = "not-a-uuid")),
            listOf(valid, valid),
            listOf(valid.copy(name = "\t")),
            listOf(valid.copy(name = "bad\u0000name")),
            listOf(valid.copy(name = "x".repeat(65))),
        )

        invalidProfiles.forEach { profiles ->
            assertThrows(IllegalArgumentException::class.java) { store.save(profiles) }
            assertTrue(Files.notExists(file))
        }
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
