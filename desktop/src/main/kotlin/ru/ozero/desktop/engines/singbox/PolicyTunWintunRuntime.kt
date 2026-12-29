package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal object PolicyTunWintunRuntime {
    fun copy(destination: Path, resource: (String) -> InputStream?) {
        val source =
            resource("/native/warp/windows-x86_64/wintun.dll")
                ?: throw IOException("A pinned Wintun runtime is missing from the desktop package.")
        source.use {
            val manifestStream = resource("/native/warp/windows-x86_64/source-manifest.json")
                ?: throw IOException("The pinned Wintun runtime manifest is missing from the desktop package.")
            val manifest = manifestStream.use { it.readNBytes(MAX_MANIFEST_BYTES + 1) }
            require(manifest.isNotEmpty() && manifest.size <= MAX_MANIFEST_BYTES) {
                "The packaged Wintun source manifest has an invalid size."
            }
            val values = org.json.JSONObject(manifest.toString(Charsets.UTF_8))
            require(
                values.optString("runtime") == "AmneziaWG" &&
                    values.optString("target") == "windows-x86_64" &&
                    values.optString("wintun_version") == WINTUN_VERSION &&
                    values.optString("wintun_archive_sha256") == WINTUN_ARCHIVE_SHA256
            ) { "The packaged Wintun runtime is not pinned to the expected source release." }
            val expectedHash = values.optString("wintun_dll_sha256")
            require(expectedHash.matches(Regex("[0-9a-f]{64}"))) {
                "The packaged Wintun runtime hash is missing or invalid."
            }
            val bytes = it.readNBytes(MAX_WINTUN_BYTES + 1)
            require(bytes.isNotEmpty() && bytes.size <= MAX_WINTUN_BYTES) {
                "The packaged Wintun runtime has an invalid size."
            }
            val actualHash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            require(actualHash == expectedHash) { "The packaged Wintun runtime failed its SHA-256 check." }
            Files.write(destination, bytes)
            bytes.fill(0)
        }
    }

    private const val WINTUN_VERSION = "0.14.1"
    private const val WINTUN_ARCHIVE_SHA256 = "07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51"
    private const val MAX_WINTUN_BYTES = 16 * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 32 * 1024
}
