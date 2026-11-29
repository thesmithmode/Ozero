package ru.ozero.desktop.engines.warp

import ru.ozero.enginewarp.WarpConfParser
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpIniBuilder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import com.sun.jna.Function
import com.sun.jna.NativeLibrary

sealed interface DesktopWarpProfileResult {
    data class Parsed(val profile: DesktopWarpProfile) : DesktopWarpProfileResult
    data object InvalidProfile : DesktopWarpProfileResult
    data object TooLarge : DesktopWarpProfileResult
}

/** Parsed profile retains unknown INI settings for round-trip editing. */
class DesktopWarpProfile private constructor(
    val config: WarpConfig,
    private val originalIni: String,
) {
    fun render(): String = WarpIniBuilder.build(config, originalIni)

    /** Runtime input is reconstructed from recognized fields; imported extension text is never executed. */
    fun runtimeConfig(): String = WarpIniBuilder.build(config)

    fun withConfig(updated: WarpConfig): DesktopWarpProfile =
        DesktopWarpProfile(updated, originalIni)

    override fun toString(): String = "DesktopWarpProfile(redacted)"

    companion object {
        private const val MAX_PROFILE_BYTES = 65_536

        fun parse(text: String): DesktopWarpProfileResult {
            if (text.length > MAX_PROFILE_BYTES) return DesktopWarpProfileResult.TooLarge
            if (text.toByteArray(StandardCharsets.UTF_8).size > MAX_PROFILE_BYTES) {
                return DesktopWarpProfileResult.TooLarge
            }
            val parsed = WarpConfParser.parse(text).getOrNull()
                ?: return DesktopWarpProfileResult.InvalidProfile
            return DesktopWarpProfileResult.Parsed(DesktopWarpProfile(parsed, text))
        }
    }
}

enum class DesktopWarpRuntimeState {
    CONNECT_READY,
    PROFILE_IMPORT_ONLY,
}

enum class DesktopWarpPlatform {
    LINUX_X64,
    WINDOWS_X64,
    UNSUPPORTED,
}

data class DesktopWarpRuntimeSupport(
    val state: DesktopWarpRuntimeState,
    val platform: DesktopWarpPlatform,
    val missingRequirements: List<String>,
    val connectionUnavailableReason: String,
) {
    val canImportProfiles: Boolean
        get() = true

    val runtimeAvailable: Boolean
        get() = missingRequirements.isEmpty()

    val canConnect: Boolean
        get() = state == DesktopWarpRuntimeState.CONNECT_READY && runtimeAvailable

    override fun toString(): String =
        "DesktopWarpRuntimeSupport(state=$state, platform=$platform, " +
            "canImportProfiles=true, runtimeAvailable=$runtimeAvailable, canConnect=$canConnect)"
}

object DesktopWarpSupport {
    fun current(): DesktopWarpRuntimeSupport {
        val osName = System.getProperty("os.name").orEmpty()
        val architecture = System.getProperty("os.arch").lowercase()
        val isX64 = architecture in setOf("amd64", "x86_64", "x64")
        val platform = when {
            !isX64 -> DesktopWarpPlatform.UNSUPPORTED
            osName.startsWith("Linux", ignoreCase = true) -> DesktopWarpPlatform.LINUX_X64
            osName.startsWith("Windows", ignoreCase = true) -> DesktopWarpPlatform.WINDOWS_X64
            else -> DesktopWarpPlatform.UNSUPPORTED
        }
        val missing = when (platform) {
            DesktopWarpPlatform.LINUX_X64 -> linuxRequirements()
            DesktopWarpPlatform.WINDOWS_X64 -> windowsRequirements()
            DesktopWarpPlatform.UNSUPPORTED -> listOf(
                "WARP desktop runtime is not packaged for this operating system/architecture",
            )
        }
        val state = if (missing.isEmpty()) DesktopWarpRuntimeState.CONNECT_READY
        else DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY
        return DesktopWarpRuntimeSupport(
            state = state,
            platform = platform,
            missingRequirements = missing,
            connectionUnavailableReason = missing.joinToString(separator = "; "),
        )
    }

    private fun linuxRequirements(): List<String> = buildList {
        if (!hasResource("/native/warp/linux-x86_64/amneziawg-go") ||
            !hasResource("/native/warp/linux-x86_64/awg") ||
            !hasResource("/native/warp/linux-x86_64/source-manifest.json")
        ) add("Pinned AmneziaWG Linux x64 runtime resources are missing")
        if (!Files.isExecutable(Path.of("/usr/libexec/ozero/ozero-net-helper")) ||
            !Files.isExecutable(Path.of("/usr/bin/pkexec"))
        ) add("Install the Ozero Debian package with the privileged network helper")
        if (!Files.isExecutable(Path.of("/usr/bin/resolvectl"))) {
            add("systemd-resolved with /usr/bin/resolvectl is required for WARP DNS")
        }
        if (!Files.exists(Path.of("/dev/net/tun"))) add("The Linux TUN device is unavailable")
    }

    private fun windowsRequirements(): List<String> = buildList {
        add("Windows WARP connections are disabled until fail-closed WFP egress protection is integrated")
        if (!hasResource("/native/warp/windows-x86_64/amneziawg.exe") ||
            !hasResource("/native/warp/windows-x86_64/wintun.dll") ||
            !hasResource("/native/warp/windows-x86_64/source-manifest.json")
        ) add("Pinned official AmneziaWG Windows x64 runtime resources are missing")
        if (!isWindowsAdministrator()) add("Run Ozero as Administrator to start the WARP tunnel service")
    }

    private fun hasResource(path: String): Boolean =
        DesktopWarpProfile::class.java.getResourceAsStream(path)?.use { it.read() >= 0 } == true

    private fun isWindowsAdministrator(): Boolean = runCatching {
        val library = NativeLibrary.getInstance("shell32")
        try {
            library.getFunction("IsUserAnAdmin", Function.ALT_CONVENTION).invokeInt(emptyArray()) != 0
        } finally {
            library.dispose()
        }
    }.getOrDefault(false)
}
