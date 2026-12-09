package ru.ozero.desktop.vpn.windows

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.StandardCharsets

/** Parses the pinned, flat source manifest emitted by the Windows WARP runtime stager. */
internal object WindowsAmneziaWarpManifest {
    private const val WINDOWS_SOURCE_REPOSITORY = "https://github.com/amnezia-vpn/amneziawg-windows-client"
    private const val WINDOWS_SOURCE_COMMIT = "800416d673d83ed90ede02ca2ccd3683fe107d12"
    private const val WINDOWS_GO_VERSION = "go1.25.14"
    private const val WINTUN_VERSION = "0.14.1"
    private const val WINTUN_ARCHIVE_SHA256 = "07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51"

    private val manifestFields = setOf(
        "runtime",
        "target",
        "source_repository",
        "source_commit",
        "patched_build_script_sha256",
        "go_version",
        "amneziawg_exe_sha256",
        "wintun_dll_sha256",
        "wintun_version",
        "wintun_archive_sha256",
    )

    internal data class RuntimeIdentity(val exeSha256: String, val wintunSha256: String)

    fun parse(source: ByteArray): RuntimeIdentity {
        val text = String(source, StandardCharsets.UTF_8).removePrefix("\uFEFF")
        val manifest = try {
            JSONObject(text)
        } catch (failure: JSONException) {
            invalidManifest("The packaged AmneziaWG Windows manifest is invalid.", failure)
        }
        val fields = manifest.keys().asSequence().toSet()
        if (manifest.length() != manifestFields.size || fields != manifestFields) {
            invalidManifest("The packaged AmneziaWG Windows manifest has duplicate, unknown, or missing fields.")
        }
        val values = manifestFields.associateWith { field ->
            try {
                manifest.getString(field)
            } catch (failure: JSONException) {
                invalidManifest("The packaged AmneziaWG Windows manifest has a non-string field.", failure)
            }
        }
        require(values["source_repository"] == WINDOWS_SOURCE_REPOSITORY) {
            "The packaged AmneziaWG Windows source repository is not pinned."
        }
        require(values["patched_build_script_sha256"]?.matches(Regex("[0-9a-f]{64}")) == true) {
            "The packaged AmneziaWG Windows build script hash is invalid."
        }
        require(values["runtime"] == "AmneziaWG" && values["target"] == "windows-x86_64") {
            "The packaged AmneziaWG Windows runtime target is invalid."
        }
        require(values["source_commit"] == WINDOWS_SOURCE_COMMIT) {
            "The packaged AmneziaWG Windows source revision is not pinned."
        }
        require(values["go_version"] == WINDOWS_GO_VERSION) {
            "The packaged AmneziaWG Windows Go toolchain is not pinned."
        }
        require(
            values["wintun_version"] == WINTUN_VERSION &&
                values["wintun_archive_sha256"] == WINTUN_ARCHIVE_SHA256
        ) {
            "The packaged Wintun source identity is not pinned."
        }
        val exe = values.getValue("amneziawg_exe_sha256")
        val wintun = values.getValue("wintun_dll_sha256")
        require(exe.matches(Regex("[0-9a-f]{64}")) && wintun.matches(Regex("[0-9a-f]{64}"))) {
            "The packaged AmneziaWG Windows runtime manifest is invalid."
        }
        return RuntimeIdentity(exe, wintun)
    }

    private fun invalidManifest(message: String, cause: Throwable? = null): Nothing =
        throw IOException(message, cause)
}
