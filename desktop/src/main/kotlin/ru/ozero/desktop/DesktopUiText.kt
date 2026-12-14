package ru.ozero.desktop

import java.util.Locale
import java.util.ResourceBundle

internal object DesktopUiText {
    private val messages = ResourceBundle.getBundle("desktop-ui", Locale.forLanguageTag("ru"))

    val byeDpiLinuxPrerequisite: String
        get() = messages.getString("byedpi.linux.prerequisite")

    val warpLinuxPackagePrerequisite: String
        get() = messages.getString("warp.linux.package.prerequisite")

    val warpLinuxDnsPrerequisite: String
        get() = messages.getString("warp.linux.dns.prerequisite")

    val warpLinuxRuntimePrerequisite: String
        get() = messages.getString("warp.linux.runtime.prerequisite")

    val warpLinuxTunPrerequisite: String
        get() = messages.getString("warp.linux.tun.prerequisite")
}
