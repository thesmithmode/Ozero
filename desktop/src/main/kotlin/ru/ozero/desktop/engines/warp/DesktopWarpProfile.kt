package ru.ozero.desktop.engines.warp

import ru.ozero.enginewarp.WarpConfParser
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpIniBuilder
import java.nio.charset.StandardCharsets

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
) {
    val canConnect: Boolean
        get() = false

    override fun toString(): String =
        "DesktopWarpRuntimeSupport(state=$state, platform=$platform, canConnect=false)"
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
        return DesktopWarpRuntimeSupport(
            state = DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY,
            platform = platform,
            missingRequirements = when (platform) {
                DesktopWarpPlatform.LINUX_X64 -> LINUX_REQUIREMENTS
                DesktopWarpPlatform.WINDOWS_X64 -> WINDOWS_REQUIREMENTS
                DesktopWarpPlatform.UNSUPPORTED -> listOf(
                    "WARP desktop runtime is not packaged for this operating system/architecture",
                )
            },
        )
    }

    private val LINUX_REQUIREMENTS = listOf(
        "Pinned amneziawg-go userspace runtime for Linux x86_64",
        "Matching awg/awg-quick tools and license notices",
        "Privileged TUN, routes, DNS, firewall cleanup and socket protection",
        "Desktop credential-store integration for WARP private keys and account secrets",
    )

    private val WINDOWS_REQUIREMENTS = listOf(
        "Official AmneziaWG Windows tunnel service/runtime and x64 driver artifacts",
        "Matching Windows AWG configuration tooling and license notices",
        "Elevated install/start/stop, route/DNS cleanup and socket protection",
        "Windows credential-store integration for WARP private keys and account secrets",
    )
}
