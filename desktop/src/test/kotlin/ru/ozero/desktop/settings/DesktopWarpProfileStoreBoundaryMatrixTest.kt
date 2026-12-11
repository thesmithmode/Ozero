package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class DesktopWarpProfileStoreBoundaryMatrixTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `store accepts the exact profile count and serialized file size limits`() {
        val store = DesktopWarpProfileStore(directory.resolve("warp-profiles.json"))
        val profiles = List(50) { index -> slot("Profile $index") }

        store.save(profiles)

        assertEquals(profiles.map(DesktopWarpProfileSlot::id), store.load().map(DesktopWarpProfileSlot::id))

        val boundaryFile = directory.resolve("exact-size.json")
        val validEmptyRoot = "{\"version\":1,\"profiles\":[]}"
        val padded = validEmptyRoot + " ".repeat(4_194_304 - validEmptyRoot.toByteArray(Charsets.UTF_8).size)
        Files.writeString(boundaryFile, padded)

        assertEquals(4_194_304L, Files.size(boundaryFile))
        assertEquals(emptyList<DesktopWarpProfileSlot>(), DesktopWarpProfileStore(boundaryFile).load())
    }

    @Test
    fun `missing profiles load empty while corrupt json and directory paths fail clearly`() {
        val missing = directory.resolve("missing.json")
        assertEquals(emptyList<DesktopWarpProfileSlot>(), DesktopWarpProfileStore(missing).load())

        val corrupt = directory.resolve("corrupt.json")
        Files.writeString(corrupt, "{ this is not json }")
        val parseFailure = assertThrows(IOException::class.java) { DesktopWarpProfileStore(corrupt).load() }
        assertEquals("Desktop WARP profile file is invalid", parseFailure.message)

        val directoryPath = directory.resolve("profiles-directory")
        Files.createDirectory(directoryPath)
        val pathFailure = assertThrows(IOException::class.java) {
            DesktopWarpProfileStore(directoryPath).load()
        }
        assertEquals("Desktop WARP profile path is not a regular file", pathFailure.message)
    }

    @Test
    fun `selected profile resolution covers requested and missing identifiers`() {
        val first = slot("First")
        val second = slot("Second")
        val profiles = listOf(first, second)
        val cases = listOf(
            null to first,
            first.id to first,
            second.id to second,
            "missing" to first,
        )

        cases.forEach { (preferred, expected) ->
            assertEquals(expected.id, resolveDesktopWarpProfile(profiles, preferred)?.id, preferred)
        }
        assertEquals(null, resolveDesktopWarpProfile(emptyList(), null))
        assertEquals(null, resolveDesktopWarpProfile(emptyList(), "missing"))
    }

    private fun slot(name: String) = DesktopWarpProfileSlot(
        id = UUID.randomUUID().toString(),
        name = name,
        profile = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32
                DNS = 1.1.1.1
                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = 198.51.100.1:2408
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test profile must parse")
        },
    )
}
