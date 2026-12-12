package ru.ozero.desktop.vpn.core

import java.io.IOException

internal val LINUX_POLICY_PROBE: String? by lazy {
    try {
        LinuxPolicyTunReadiness::class.java.getResourceAsStream("/linux_policy_probe.py")
            ?.bufferedReader()?.use { it.readText() }
    } catch (_: IOException) {
        null
    }
}
