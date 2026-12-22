package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.CommandResult
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class InstalledLinuxIpv6BlockSmokeTest {
    @Test
    fun `both cycles prove blocking and restore the physical path`() {
        val ports = Exercise()
        InstalledLinuxIpv6BlockSmoke.exercise(ports)
        assertEquals(2, ports.connects)
        assertEquals(2, ports.disconnects)
        assertEquals(8, ports.witness)
        assertEquals(4, ports.physicalPaths)
    }

    @Test
    fun `failed observations stop the scenario and clean up only after a successful start`() {
        val faults = mapOf(
            "initial witness" to 0,
            "baseline tcp" to 0,
            "baseline udp" to 0,
            "baseline witness" to 0,
            "start" to 0,
            "active state" to 1,
            "ipv4" to 1,
            "ipv6 route" to 1,
            "blocked tcp" to 1,
            "blocked udp" to 1,
            "active witness" to 1,
            "cleanup" to 1,
            "stopped state" to 1,
            "restored tcp" to 1,
            "restored udp" to 1,
            "restored witness" to 1,
        )
        for ((fault, expectedDisconnects) in faults) {
            val ports = Exercise(fault)
            assertThrows(IllegalStateException::class.java) { InstalledLinuxIpv6BlockSmoke.exercise(ports) }
            assertEquals(expectedDisconnects, ports.disconnects, fault)
        }
    }

    private class Exercise(private val fault: String = "") : InstalledLinuxIpv6BlockSmoke.ExercisePorts {
        var witness = 0
        var connects = 0
        var disconnects = 0
        var physicalPaths = 0
        private var active = false
        private var witnessReads = 0
        private var tcpReads = 0
        private var udpReads = 0

        override fun witnessCount(): Int {
            val phase = listOf("initial witness", "baseline witness", "active witness", "restored witness")
                .getOrElse(witnessReads++) { "later" }
            return witness + if (fault == phase) 1 else 0
        }

        override fun physicalPath() {
            physicalPaths++
        }

        override fun request(address: String, port: Int): String {
            if (address == "203.0.113.7") return if (fault == "ipv4") "wrong" else "policy-ipv4"
            val phase = if (tcpReads++ == 0) "baseline tcp" else "restored tcp"
            if (fault == phase) return "wrong"
            witness++
            return "physical-ipv6"
        }

        override fun udpRequest(): Boolean {
            val phase = when (udpReads++ % 3) {
                0 -> "baseline udp"
                1 -> "blocked udp"
                else -> "restored udp"
            }
            if (active) return fault == phase
            if (fault == phase) return false
            witness++
            return true
        }

        override fun connect(): StartOutcome {
            connects++
            if (fault == "start") return StartOutcome.Rejected
            active = true
            return StartOutcome.Started
        }

        override fun state(): State = when {
            active && fault != "active state" -> State.ACTIVE_UNVERIFIED
            !active && fault != "stopped state" -> State.STOPPED
            else -> State.FAILED
        }

        override fun ipv4Route() = Unit
        override fun ipv6RouteBlocked() = fault != "ipv6 route"
        override fun requireBlocked() {
            check(fault != "blocked tcp")
        }
        override fun disconnect(): Boolean {
            disconnects++
            active = false
            return fault != "cleanup"
        }
    }

    @Test
    fun `private lab requires trusted marker namespace and resolver before network inspection`() {
        val resolver = listOf(
            "nameserver 127.0.0.53",
            "# nameserver 192.0.2.1",
            "options timeout:4 attempts:1",
            "",
        )
        val lab = Lab(Metadata(resolverLines = resolver))
        InstalledLinuxIpv6BlockSmoke.requirePrivateLab(lab)
        assertEquals(
            listOf(
                listOf("-o", "link", "show"),
                listOf("-4", "route", "get", "192.0.2.2"),
                listOf("-6", "route", "get", "2001:db8::7"),
            ),
            lab.commands,
        )

        val badFiles = listOf(
            Metadata(markerOwner = "user"),
            Metadata(markerWritable = true),
            Metadata(markedNamespace = "net:[43]"),
            Metadata(markedNamespace = ""),
            Metadata(resolverLines = emptyList()),
            Metadata(resolverLines = listOf("nameserver 192.0.2.1", "nameserver 127.0.0.53")),
            Metadata(resolverLines = listOf("nameserver 127.0.0.53", "  nameserver\t192.0.2.1")),
            Metadata(resolverLines = listOf("nameserver 127.0.0.53", "\tnameserver 2001:db8::1")),
        )
        for (files in badFiles) {
            val invalid = Lab(files)
            assertThrows(IllegalStateException::class.java) { InstalledLinuxIpv6BlockSmoke.requirePrivateLab(invalid) }
            assertTrue(invalid.commands.isEmpty())
        }
        for ((os, helper) in listOf("Windows" to true, "Linux" to false)) {
            val invalid = Lab().apply {
                osName = os
                helperAvailable = helper
            }
            assertThrows(IllegalStateException::class.java) { InstalledLinuxIpv6BlockSmoke.requirePrivateLab(invalid) }
            assertTrue(invalid.commands.isEmpty())
        }
        val missing = Lab().apply {
            labFiles = object : InstalledLinuxPolicyTunSmoke.LabFiles by Metadata() {
                override val markerOwner: String get() = throw IOException("marker missing")
            }
        }
        assertThrows(IOException::class.java) { InstalledLinuxIpv6BlockSmoke.requirePrivateLab(missing) }
        assertTrue(missing.commands.isEmpty())
    }

    @Test
    fun `private lab rejects unexpected interfaces and wrong or unavailable routes`() {
        for (links in listOf("", "1: lo: UP", "1: lo: UP\n2: lab0: UP\n3: eth0: UP", "invalid")) {
            val lab = Lab().apply { linkOutput = links }
            assertThrows(IllegalStateException::class.java) { InstalledLinuxIpv6BlockSmoke.requirePrivateLab(lab) }
            assertEquals(1, lab.commands.size)
        }
        val linkFailure = Lab().apply { linkExit = 1 }
        assertThrows(IllegalStateException::class.java) { InstalledLinuxIpv6BlockSmoke.requirePrivateLab(linkFailure) }
        assertEquals(1, linkFailure.commands.size)
        for (destination in listOf("192.0.2.2", "2001:db8::7")) {
            for ((code, output) in listOf(1 to "", 0 to "$destination dev eth0", 0 to "$destination dev lab01")) {
                val lab = Lab().apply { routes[destination] = CommandResult(code, output) }
                assertThrows(IllegalStateException::class.java) { InstalledLinuxIpv6BlockSmoke.requirePrivateLab(lab) }
                assertEquals(destination, lab.commands.last().last())
            }
        }
    }

    private data class Metadata(
        override val markerOwner: String = "root",
        override val markerWritable: Boolean = false,
        override val markedNamespace: String = "net:[42]\n",
        override val currentNamespace: String = "net:[42]",
        override val resolverLines: List<String> = listOf("nameserver 127.0.0.53"),
    ) : InstalledLinuxPolicyTunSmoke.LabFiles

    private class Lab(override var labFiles: InstalledLinuxPolicyTunSmoke.LabFiles = Metadata()) : RunDependencies {
        override var osName = "Linux"
        override var helperAvailable = true
        var linkOutput = "1: lo: UP\n2: lab0@if5: UP"
        var linkExit = 0
        val commands = mutableListOf<List<String>>()
        val routes = mutableMapOf(
            "192.0.2.2" to CommandResult(0, "192.0.2.2 dev lab0"),
            "2001:db8::7" to CommandResult(0, "2001:db8::7 via 2001:db8::2 dev lab0"),
        )

        override fun ip(vararg arguments: String): CommandResult {
            val args = arguments.toList()
            commands += args
            if (args == listOf("-o", "link", "show")) return CommandResult(linkExit, linkOutput)
            check(args.size == 4 && args[1] == "route" && args[2] == "get")
            check(args[0] == if (':' in args[3]) "-6" else "-4")
            return checkNotNull(routes[args[3]])
        }

        override fun pkexecAuthorizationAvailable(): Boolean = error("Unexpected authorization")

        override fun openSession(
            initialNetwork: List<String>,
            pkexecAuthorized: Boolean,
        ): InstalledLinuxVpnLifecycleSmoke.LifecycleSession = error("Unexpected session")
    }
}
