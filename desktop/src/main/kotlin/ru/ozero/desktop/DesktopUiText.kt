package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopStrings

/** Stable reason codes travel through runtime state; messages are resolved at presentation time. */
internal object DesktopUiText {
    const val byeDpiLinuxPrerequisite = "[desktop:byedpi.linux.prerequisite]"
    const val warpLinuxPackagePrerequisite = "[desktop:warp.linux.package.prerequisite]"
    const val warpLinuxDnsPrerequisite = "[desktop:warp.linux.dns.prerequisite]"
    const val warpLinuxRuntimePrerequisite = "[desktop:warp.linux.runtime.prerequisite]"
    const val warpLinuxTunPrerequisite = "[desktop:warp.linux.tun.prerequisite]"

    private val keys = mapOf(
        byeDpiLinuxPrerequisite to "desktop_byedpi_linux_prerequisite",
        warpLinuxPackagePrerequisite to "desktop_warp_linux_package_prerequisite",
        warpLinuxDnsPrerequisite to "desktop_warp_linux_dns_prerequisite",
        warpLinuxRuntimePrerequisite to "desktop_warp_linux_runtime_prerequisite",
        warpLinuxTunPrerequisite to "desktop_warp_linux_tun_prerequisite",
    )

    fun isReasonMessage(message: String): Boolean = message.split("; ").all { it in keys }

    fun render(message: String, languageTag: String): String {
        val language = DesktopStrings.resolveTag(languageTag).takeIf { it in DesktopStrings.SUPPORTED_TAGS } ?: "en"
        val diagnostic = DesktopDiagnosticText.render(message, language)
        return keys.entries.fold(diagnostic) { text, (code, key) ->
            if (code in text) text.replace(code, DesktopStrings.getExact(key, language)) else text
        }
    }
}
