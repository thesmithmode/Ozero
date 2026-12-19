package ru.ozero.desktop.vpn.core

import java.io.IOException
import java.io.InputStream

internal val LINUX_POLICY_PROBE: String? by lazy {
    loadLinuxPolicyProbe { LinuxPolicyTunReadiness::class.java.getResourceAsStream("/linux_policy_probe.py") }
}

internal fun loadLinuxPolicyProbe(open: () -> InputStream?): String? = try {
    open()?.bufferedReader()?.use { it.readText() }
} catch (_: IOException) {
    null
}
