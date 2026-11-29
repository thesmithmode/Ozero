package ru.ozero.desktop.vpn.forwarder

import java.util.Locale

enum class HevRuntimePlatform {
    LINUX_X86_64,
    WINDOWS_X86_64,
}

data class HevRuntimeIdentity internal constructor(
    val version: String,
    val platform: HevRuntimePlatform,
    val executableSha256: String,
    val wintunDllSha256: String?,
)

internal object HevRuntimeResolver {
    private const val VERSION = "2.20.0"
    private const val LINUX_SHA256 = "e41895a668b2c1d3f80d3e84ea4f1280cd2c54dd8adfadc59d29351d1a76c528"
    private const val WINDOWS_EXE_SHA256 = "b7baaaa87de590ec169808e5aba1fc40ebbd47baaaa870b5e8dbac52cf71edfc"
    private const val WINDOWS_DLL_SHA256 = "e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce"

    fun current(): HevRuntimeIdentity {
        val architecture = System.getProperty("os.arch").lowercase(Locale.ROOT)
        require(architecture in setOf("amd64", "x86_64")) {
            "HEV runtime is packaged only for x86_64"
        }
        return when {
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
                HevRuntimeIdentity(VERSION, HevRuntimePlatform.LINUX_X86_64, LINUX_SHA256, null)
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
                HevRuntimeIdentity(VERSION, HevRuntimePlatform.WINDOWS_X86_64, WINDOWS_EXE_SHA256, WINDOWS_DLL_SHA256)
            else -> throw UnsupportedOperationException("HEV runtime is packaged only for Linux x86_64 and Windows x64")
        }
    }
}
