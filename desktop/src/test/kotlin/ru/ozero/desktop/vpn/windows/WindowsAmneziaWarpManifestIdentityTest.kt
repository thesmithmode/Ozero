package ru.ozero.desktop.vpn.windows

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsAmneziaWarpManifestIdentityTest {
    private val manifest: JSONObject by lazy {
        val bytes = javaClass.getResourceAsStream("/warp/windows-source-manifest.json")!!.use { it.readBytes() }
        JSONObject(bytes.toString(Charsets.UTF_8))
    }

    @Test
    fun `source manifest rejects every alternate build identity and runtime target`() {
        val substitutions = listOf(
            "source_repository" to "https://example.invalid/amneziawg",
            "patched_build_script_sha256" to "not-a-sha256",
            "runtime" to "OtherTunnel",
            "target" to "windows-arm64",
            "source_commit" to "0000000000000000000000000000000000000000",
            "go_version" to "go1.25.13",
            "wintun_version" to "0.14.0",
            "wintun_archive_sha256" to "0".repeat(64),
            "amneziawg_exe_sha256" to "invalid-digest",
            "wintun_dll_sha256" to "invalid-digest",
        )

        substitutions.forEach { (field, replacement) ->
            val mutated = JSONObject(manifest.toString()).put(field, replacement).toString()
            val failure = assertThrows(IllegalArgumentException::class.java, "$field must remain pinned") {
                WindowsAmneziaWarpManifest.parse(mutated.toByteArray(Charsets.UTF_8))
            }
            assertTrue(failure.message.orEmpty().isNotBlank())
        }
    }
}
