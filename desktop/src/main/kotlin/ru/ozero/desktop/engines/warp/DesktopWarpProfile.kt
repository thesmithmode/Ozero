package ru.ozero.desktop.engines.warp

import ru.ozero.enginewarp.WarpConfParser
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpIniBuilder
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import ru.ozero.desktop.DesktopUiText
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

sealed interface DesktopWarpProfileResult {
    data class Parsed(val profile: DesktopWarpProfile) : DesktopWarpProfileResult
    data object InvalidProfile : DesktopWarpProfileResult
    data object UnsupportedPeerConfiguration : DesktopWarpProfileResult
    data object TooLarge : DesktopWarpProfileResult
}

internal class UnsupportedDesktopWarpPeerException : IOException("Unsupported WARP peer configuration")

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
            if (hasUnsupportedPeerConfiguration(text)) return DesktopWarpProfileResult.UnsupportedPeerConfiguration
            val parsed = WarpConfParser.parse(text).getOrNull()
                ?: return DesktopWarpProfileResult.InvalidProfile
            if (!validInterfaceAddresses(parsed) || !validPeerEndpoint(parsed.peerEndpoint)) {
                return DesktopWarpProfileResult.InvalidProfile
            }
            return DesktopWarpProfileResult.Parsed(DesktopWarpProfile(parsed, text))
        }

        private fun hasUnsupportedPeerConfiguration(text: String): Boolean {
            var peerSections = 0
            var inPeer = false
            for (raw in text.lineSequence()) {
                val line = raw.substringBefore('#').trim()
                if (line.startsWith(';') || line.isEmpty()) continue
                if (line.startsWith('[') && line.endsWith(']')) {
                    inPeer = line.equals("[Peer]", ignoreCase = true)
                    if (inPeer && ++peerSections > 1) return true
                } else if (
                    inPeer && '=' in line && line.substringBefore('=').trim().equals("PresharedKey", ignoreCase = true)
                ) {
                    return true
                }
            }
            return false
        }

        private fun validInterfaceAddresses(config: WarpConfig): Boolean {
            val addresses = listOf(config.interfaceAddressV4, config.interfaceAddressV6).filter(String::isNotBlank)
            return addresses.isNotEmpty() &&
                addresses.all { address ->
                    try {
                        RouteInputs.addressPrefix(address)
                        true
                    } catch (_: IllegalArgumentException) {
                        false
                    }
                }
        }

        private fun validPeerEndpoint(value: String): Boolean = try {
            require(
                value.isNotBlank() &&
                    value == value.trim() &&
                    value.none { it.isISOControl() || it.isWhitespace() },
            )
            val host: String
            val portText: String
            if (value.startsWith('[')) {
                val closingBracket = value.indexOf(']')
                require(closingBracket > 1 && value.getOrNull(closingBracket + 1) == ':')
                host = value.substring(1, closingBracket)
                portText = value.substring(closingBracket + 2)
                require(RouteInputs.ip(host).family == 6)
            } else {
                require(value.count { it == ':' } == 1)
                host = value.substringBeforeLast(':')
                portText = value.substringAfterLast(':')
                require(host.isNotBlank())
                if (host.all { it.isDigit() || it == '.' }) {
                    RouteInputs.ip(host)
                } else {
                    require(isValidHostname(host))
                }
            }
            require(portText.toIntOrNull()?.let { it in 1..65_535 } == true)
            true
        } catch (_: IllegalArgumentException) {
            false
        }

        private fun isValidHostname(value: String): Boolean {
            val hostname = value.removeSuffix(".")
            return hostname.length in 1..253 && hostname.split('.').all { HOST_LABEL.matches(it) }
        }

        private val HOST_LABEL = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
    }
}

enum class DesktopWarpRuntimeState {
    CONNECT_READY,
    PROFILE_IMPORT_ONLY,
    CHECKING,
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
        get() = state != DesktopWarpRuntimeState.CHECKING && missingRequirements.isEmpty()

    val canConnect: Boolean
        get() = state == DesktopWarpRuntimeState.CONNECT_READY && runtimeAvailable

    override fun toString(): String =
        "DesktopWarpRuntimeSupport(state=$state, platform=$platform, " +
            "canImportProfiles=true, runtimeAvailable=$runtimeAvailable, canConnect=$canConnect)"
}

object DesktopWarpSupport {
    internal const val WINDOWS_SERVICE_UNAVAILABLE =
        "The privileged Windows VPN service is not installed or unavailable"
    internal const val WINDOWS_SERVICE_CHECK_TIMEOUT = "The Windows service check did not finish in time"
    internal const val WINDOWS_SERVICE_CHECK_BUSY = "A previous Windows service check is still running"
    internal const val WINDOWS_SERVICE_CHECK_FAILED = "The Windows service check failed"

    internal fun currentPlatform(): DesktopWarpPlatform {
        val osName = System.getProperty("os.name").orEmpty()
        val architecture = System.getProperty("os.arch").lowercase()
        val isX64 = architecture in setOf("amd64", "x86_64", "x64")
        return when {
            !isX64 -> DesktopWarpPlatform.UNSUPPORTED
            osName.startsWith("Linux", ignoreCase = true) -> DesktopWarpPlatform.LINUX_X64
            osName.startsWith("Windows", ignoreCase = true) -> DesktopWarpPlatform.WINDOWS_X64
            else -> DesktopWarpPlatform.UNSUPPORTED
        }
    }

    fun current(): DesktopWarpRuntimeSupport = evaluate(
        platform = currentPlatform(),
        hasResource = ::hasResource,
        isExecutable = Files::isExecutable,
        exists = { Files.exists(it) },
        checkWindowsService = { WindowsNetworkBrokerClient.shared.healthCheck() },
    )

    internal fun evaluate(
        platform: DesktopWarpPlatform,
        hasResource: (String) -> Boolean,
        isExecutable: (Path) -> Boolean,
        exists: (Path) -> Boolean,
        checkWindowsService: () -> Unit,
    ): DesktopWarpRuntimeSupport {
        val missing = when (platform) {
            DesktopWarpPlatform.LINUX_X64 -> linuxRequirements(hasResource, isExecutable, exists)
            DesktopWarpPlatform.WINDOWS_X64 -> windowsRequirements(hasResource, checkWindowsService)
            DesktopWarpPlatform.UNSUPPORTED -> listOf(
                "WARP desktop runtime is not packaged for this operating system/architecture",
            )
        }
        val state = if (missing.isEmpty()) {
            DesktopWarpRuntimeState.CONNECT_READY
        } else {
            DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY
        }
        return DesktopWarpRuntimeSupport(
            state = state,
            platform = platform,
            missingRequirements = missing,
            connectionUnavailableReason = missing.joinToString(separator = "; "),
        )
    }

    private fun linuxRequirements(
        hasResource: (String) -> Boolean,
        isExecutable: (Path) -> Boolean,
        exists: (Path) -> Boolean,
    ): List<String> = buildList {
        if (!hasResource("/native/warp/linux-x86_64/amneziawg-go") ||
            !hasResource("/native/warp/linux-x86_64/awg") ||
            !hasResource("/native/warp/linux-x86_64/source-manifest.json")
        ) {
            add(DesktopUiText.warpLinuxRuntimePrerequisite)
        }
        if (!isExecutable(Path.of("/usr/libexec/ozero/ozero-net-helper")) ||
            !isExecutable(Path.of("/usr/libexec/ozero/ozero-auth-agent")) ||
            !isExecutable(Path.of("/usr/bin/pkexec"))
        ) {
            add(DesktopUiText.warpLinuxPackagePrerequisite)
        }
        if (!hasDnsBackend(
                resolvedExecutable = isExecutable(Path.of("/usr/bin/resolvectl")),
                nftablesExecutable = listOf("/usr/sbin/nft", "/sbin/nft", "/bin/nft", "/usr/bin/nft")
                    .any { isExecutable(Path.of(it)) },
            )
        ) {
            add(DesktopUiText.warpLinuxDnsPrerequisite)
        }
        if (!exists(Path.of("/dev/net/tun"))) add(DesktopUiText.warpLinuxTunPrerequisite)
    }

    internal fun hasDnsBackend(resolvedExecutable: Boolean, nftablesExecutable: Boolean): Boolean =
        resolvedExecutable || nftablesExecutable

    private fun windowsRequirements(
        hasResource: (String) -> Boolean,
        checkWindowsService: () -> Unit,
    ): List<String> = buildList {
        if (!hasResource("/native/warp/windows-x86_64/amneziawg.exe") ||
            !hasResource("/native/warp/windows-x86_64/wintun.dll") ||
            !hasResource("/native/warp/windows-x86_64/source-manifest.json")
        ) {
            add("Pinned official AmneziaWG Windows x64 runtime resources are missing")
        }
        if (!runCatching(checkWindowsService).isSuccess) {
            add(WINDOWS_SERVICE_UNAVAILABLE)
        }
    }

    private fun hasResource(path: String): Boolean =
        DesktopWarpProfile::class.java.getResourceAsStream(path)?.use { it.read() >= 0 } == true
}
