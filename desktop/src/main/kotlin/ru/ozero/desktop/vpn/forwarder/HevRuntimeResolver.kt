package ru.ozero.desktop.vpn.forwarder

import java.util.Locale

enum class HevRuntimePlatform {
    LINUX_X86_64,
    WINDOWS_X86_64,
}

@ConsistentCopyVisibility
data class HevRuntimeIdentity internal constructor(
    val version: String,
    val platform: HevRuntimePlatform,
    val executableSha256: String,
    val wintunDllSha256: String?,
)

internal object HevRuntimeResolver {
    private const val WINDOWS_VERSION = "2.20.0"
    private const val LINUX_VERSION = "2.20.0-ozero.1"
    private const val WINDOWS_EXE_SHA256 = "b7baaaa87de590ec169808e5aba1fc40ebbd47baaaa870b5e8dbac52cf71edfc"
    private const val WINDOWS_DLL_SHA256 = "e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce"

    fun current(): HevRuntimeIdentity {
        val architecture = System.getProperty("os.arch").lowercase(Locale.ROOT)
        require(architecture in setOf("amd64", "x86_64")) {
            "HEV runtime is packaged only for x86_64"
        }
        return when {
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
                HevRuntimeIdentity(
                    resourceText("/native/linux-x86_64/hev-runtime-version.txt").also {
                        require(it == LINUX_VERSION) { "Packaged Linux HEV version is unsupported" }
                    },
                    HevRuntimePlatform.LINUX_X86_64,
                    resourceText("/native/linux-x86_64/hev-runtime.sha256").also {
                        require(it.matches(Regex("[a-f0-9]{64}"))) { "Packaged Linux HEV checksum is invalid" }
                    },
                    null,
                )
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
                HevRuntimeIdentity(
                    WINDOWS_VERSION,
                    HevRuntimePlatform.WINDOWS_X86_64,
                    WINDOWS_EXE_SHA256,
                    WINDOWS_DLL_SHA256,
                )
            else -> throw UnsupportedOperationException("HEV runtime is packaged only for Linux x86_64 and Windows x64")
        }
    }

    private fun resourceText(path: String): String =
        requireNotNull(HevRuntimeResolver::class.java.getResourceAsStream(path)) {
            "Required packaged HEV metadata is unavailable"
        }.bufferedReader(Charsets.US_ASCII).use { it.readText().trim() }
}
