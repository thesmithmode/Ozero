package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.CommandResult
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

class InstalledLinuxVpnLifecycleBehaviorTest {
    private class Lab :
        InstalledLinuxVpnLifecycleSmoke.RunDependencies,
        InstalledLinuxVpnLifecycleSmoke.LifecycleSession {
        override var osName = "Linux"
        override var helperAvailable = true
        var fault = ""
        var active = false
        var cycles = 0
        var routeFaultFamily = ""
        var routeFault = CommandResult(0, "")
        val events = mutableListOf<String>()
        val diagnostic = IllegalStateException("diagnostic")
        val stopFailure = IllegalStateException("stop failure")
        val closeFailure = IllegalStateException("close failure")

        override fun ip(vararg arguments: String): CommandResult {
            val command = arguments.joinToString(" ")
            events.add("ip:$command")
            return when {
                command == "-o link show" -> CommandResult(0, if (fault == "external") "1: eth0:" else "1: lo:")
                command.contains("-j") -> CommandResult(
                    if (fault == "snapshot-error") 1 else 0,
                    if (fault == "restore" && cycles > 0) """[{"ifname":"leftover"}]""" else "[]",
                )
                command.contains("route get") -> lookupRoute(command)
                command == "link show dev ozerotun" -> CommandResult(if (fault == "stale-link") 0 else 1, "")
                else -> error("Unexpected command: $command")
            }
        }

        private fun lookupRoute(command: String): CommandResult = when {
            active && command.startsWith(routeFaultFamily) && routeFaultFamily.isNotEmpty() -> routeFault
            active -> CommandResult(0, if (fault == "route") "dev wrong" else "dev ozerotun")
            fault == "preexisting" || (fault == "stale-route" && cycles > 0) -> CommandResult(0, "dev lo")
            else -> CommandResult(2, "")
        }

        override fun pkexecAuthorizationAvailable() = true

        override fun openSession(
            initialNetwork: List<String>,
            pkexecAuthorized: Boolean,
        ): InstalledLinuxVpnLifecycleSmoke.LifecycleSession {
            check(initialNetwork == List(5) { "[]" })
            check(pkexecAuthorized)
            events.add("open")
            return this
        }

        override fun directProbeRequest(): String {
            events.add("direct")
            return if (fault == "direct") "wrong" else "OZERO_INSTALLED_VPN_DIRECT_MARKER"
        }

        override fun connect(): DesktopEngineStartOutcome {
            events.add("connect")
            if (fault == "connect") {
                return DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = "failed")
            }
            active = true
            cycles++
            return DesktopEngineStartOutcome.Started
        }

        override fun snapshot() = SingboxDesktopConnection.Snapshot(
            state = if (fault == "state") {
                DesktopVpnController.State.VERIFIED
            } else {
                DesktopVpnController.State.ACTIVE_UNVERIFIED
            },
            operationPending = false,
            disconnecting = false,
            errorMessage = null,
            diagnosticFailure = diagnostic,
        )

        override fun awaitHelperDiagnostic() = true
        override fun activeTunnelInterface() = "ozerotun"

        override fun requestThroughTunnel(destination: String, addressFamily: String): String {
            events.add("request:$addressFamily")
            check(active)
            return if (fault == addressFamily) "wrong" else "OZERO_INSTALLED_VPN_TUNNEL_MARKER"
        }

        override fun verifyDns(destination: String) {
            events.add("dns")
            check(active && destination == "203.0.113.7")
            check(fault != "dns") { "DNS failed" }
        }

        override fun disconnect() {
            events.add("disconnect")
            active = false
        }

        override fun awaitDisconnected() {
            events.add("disconnected")
        }

        override fun awaitRequests() {
            events.add("requests-finished")
        }

        override fun stopAndClose(): Boolean {
            events.add("stop")
            active = false
            if (fault == "cleanup") throw stopFailure
            return true
        }

        override fun closeResources() {
            events.add("close")
            if (fault == "cleanup") throw closeFailure
        }

        override fun awaitHelperExit(): Boolean {
            events.add("helper-exit")
            return fault != "helper"
        }
    }

    @Test
    fun twoCyclesRestoreNetworkAndCloseResources() {
        val lab = Lab()
        InstalledLinuxVpnLifecycleSmoke.run(lab)
        assertEquals(2, lab.cycles)
        assertEquals(2, lab.events.count { it == "disconnect" })
        assertEquals(2, lab.events.count { it == "request:ipv4" })
        assertEquals(2, lab.events.count { it == "request:ipv6" })
        assertEquals(2, lab.events.count { it == "dns" })
        assertEquals(
            listOf("requests-finished", "stop", "close", "helper-exit"),
            lab.events.filter { it in setOf("requests-finished", "stop", "close", "helper-exit") },
        )
        assertFalse(lab.active)
    }

    @Test
    fun unsafePreflightNeverOpensSession() {
        for (fault in listOf("os", "helper", "external", "preexisting", "snapshot-error")) {
            val lab = Lab().apply {
                this.fault = fault
                if (fault == "os") osName = "Windows"
                if (fault == "helper") helperAvailable = false
            }
            assertThrows(IllegalStateException::class.java) { InstalledLinuxVpnLifecycleSmoke.run(lab) }
            assertFalse("open" in lab.events, fault)
        }
    }

    @Test
    fun failuresStillReleaseSessionAndRejectLeaks() {
        for (fault in listOf(
            "direct", "connect", "state", "route", "ipv4", "ipv6", "dns",
            "restore", "stale-route", "stale-link", "helper",
        )) {
            val lab = Lab().apply { this.fault = fault }
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnLifecycleSmoke.run(lab)
            }
            assertTrue("stop" in lab.events, fault)
            assertTrue("close" in lab.events, fault)
            assertFalse(lab.active, fault)
            if (fault == "connect") {
                assertSame(lab.diagnostic, failure.cause)
            }
            if (fault in listOf("state", "route", "ipv4", "ipv6", "dns")) {
                assertTrue("disconnect" in lab.events, fault)
            }
        }
    }

    @Test
    fun cleanupFailuresPreservePrimaryAndEachOther() {
        val lab = Lab().apply { fault = "cleanup" }
        val failure = assertThrows(IllegalStateException::class.java) { InstalledLinuxVpnLifecycleSmoke.run(lab) }
        assertSame(lab.stopFailure, failure)
        assertEquals(listOf(lab.closeFailure), failure.suppressed.toList())
        assertTrue("close" in lab.events)
    }

    @Test
    fun routeVerificationRequiresTheExactDeviceAndSuccessfulInspectionForBothFamilies() {
        val invalid = listOf(
            CommandResult(1, "dev ozerotun"),
            CommandResult(0, "dev ozerotun1"),
            CommandResult(0, "dev other src ozerotun"),
            CommandResult(0, "dev"),
            CommandResult(0, "dev ozerotun dev other"),
        )
        for (family in listOf("-4", "-6")) {
            for (route in invalid) {
                val lab = Lab().apply {
                    routeFaultFamily = family
                    routeFault = route
                }
                assertThrows(IllegalStateException::class.java) { InstalledLinuxVpnLifecycleSmoke.run(lab) }
                assertEquals(1, lab.events.count { it == "disconnect" })
                assertFalse(lab.active)
                assertFalse("dns" in lab.events)
            }
        }
        val valid = CommandResult(0, "203.0.113.7 dev ozerotun src 10.0.0.1")
        assertTrue(InstalledLinuxVpnLifecycleSmoke.routeUsesInterface(valid, "ozerotun"))
    }
}
