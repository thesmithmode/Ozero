package ru.ozero.desktop.engines.singbox

import java.net.InetAddress
import java.net.ServerSocket
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

internal fun requireBundledRuntime() {
    val missing = listOf("sing-box", "libcronet.so").filter {
        BundledSingboxLinuxLifecycleTest::class.java.getResource("/native/singbox/linux-x86_64/$it") == null
    }
    val message = "Missing $missing. Run python desktop/scripts/native/singbox/stage.py --target linux-x86_64"
    if (System.getenv("CI").equals("true", ignoreCase = true)) assertTrue(missing.isEmpty(), message)
    assumeTrue(missing.isEmpty(), message)
}

internal fun availableSingboxTestPort(vararg excluded: Int): Int {
    val loopback = InetAddress.getByName("127.0.0.1")
    return generateSequence { ServerSocket(0, 1, loopback).use { it.localPort } }
        .first { it !in excluded }
}
