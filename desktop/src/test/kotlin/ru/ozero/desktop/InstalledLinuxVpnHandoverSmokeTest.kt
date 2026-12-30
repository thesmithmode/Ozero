package ru.ozero.desktop

import java.io.IOException
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.routing.RoutePlan

class InstalledLinuxVpnHandoverSmokeTest {
    internal class Ports : InstalledLinuxHandoverPorts {
        private val foreign = DesktopVpnRouteOwner("foreign0", "Fixture", 7)

        @Volatile
        var owner: DesktopVpnRouteOwner? = foreign

        @Volatile
        var active = false

        @Volatile
        var current = true

        var failDns = false
        var failConnectCommand = 0
        var replacePreflight = false
        var cancelConfirmation = false
        var policyChanged = false
        var policyFailureAt = 0
        var foreignTrafficFailureAt = 0
        var replaceSessionOnDnsFailure = false
        var rejectDisconnectCommand = false
        var retainForeignOnDisconnect = false
        var failStopAt = 0
        var unconfirmedStopAt = 0
        var unknownAfterStop = false
        var unknownOnceAfterStop = false
        var badUplink = false
        var failedStart = false
        var throwingStart = false
        var removeForeignOnStopFailure = false
        var dropConnectCommand = 0
        var replaceDuringTakeover = false
        var badTunnelTraffic = false
        var badSplitTraffic = false
        var badIpv6Blocked = false
        var badRouteFor: String? = null
        var replaceAfterStop = false
        var replaceBeforeStart = false
        var unknownBeforeStart = false
        var postStartInspection: String? = null
        var rejectDisconnectAfterYield = false
        var retainForeignAfterYield = false
        var badUplinkAfterYield = false
        var badIpv6AfterYield = false
        var failStage: String? = null
        var cancelStage = false
        private var preflights = 0
        private var connects = 0
        private var stops = 0
        private var emptyBeforeStart = 0
        private var policyChecks = 0
        private var foreignRequests = 0
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override val handover = KaringHandover(
            linuxPreflight = {
                preflights++
                if (replacePreflight && preflights == 2) null else owner?.copy(displayName = "karing")
            },
            snapshot = ::snapshot,
            send = ::send,
            windows = { false },
            pause = {},
        )

        override suspend fun connect(): DesktopEngineStartOutcome {
            check(owner == null)
            events += "start"
            if (throwingStart) error("Startup failed before cleanup was confirmed")
            if (failedStart) return DesktopEngineStartOutcome.Failed(true, "Startup failed")
            active = true
            if (postStartInspection == "replaced") owner = DesktopVpnRouteOwner("other0", "Other")
            if (postStartInspection == "lost") current = false
            return DesktopEngineStartOutcome.Started
        }

        override fun disconnect(): Boolean {
            events += "stop"
            check(current && active)
            stops++
            if (stops == failStopAt) {
                if (removeForeignOnStopFailure) owner = null
                return false
            }
            active = false
            if (replaceAfterStop) owner = DesktopVpnRouteOwner("other0", "Other")
            return true
        }

        override fun stopped() = !active && stops != unconfirmedStopAt
        override fun currentOwner() = active && current
        override fun snapshot(): Set<DesktopVpnRouteOwner>? {
            if (active && postStartInspection in listOf("unknown", "lost")) {
                postStartInspection = null
                return null
            }
            if (active && postStartInspection == "throws") {
                postStartInspection = null
                error("Route inspection failed")
            }
            val stoppedWithoutOwner = stops > 0 && !active && owner == null
            if (unknownOnceAfterStop && stoppedWithoutOwner) {
                unknownOnceAfterStop = false
                return null
            }
            if (!inspectBeforeStart()) return null
            return if (unknownAfterStop && stops > 0) null else owner?.let { setOf(it) } ?: emptySet()
        }

        private fun inspectBeforeStart(): Boolean {
            val awaitingStart = preflights >= 2 && !events.contains("start")
            if (owner == null && !active && awaitingStart) {
                emptyBeforeStart++
                if (emptyBeforeStart == 3 && unknownBeforeStart) return false
                if (emptyBeforeStart == 3 && replaceBeforeStart) owner = DesktopVpnRouteOwner("other0", "Other")
            }
            return true
        }

        override fun send(connect: Boolean): Boolean {
            check(!connect) { "Unexpected Karing start command" }
            events += "foreign-stop"
            val afterYield = events.contains("yield")
            if (rejectDisconnectCommand || (afterYield && rejectDisconnectAfterYield)) return false
            if (!retainForeignOnDisconnect && !(afterYield && retainForeignAfterYield)) owner = null
            return true
        }

        override fun simulateTakeover(): Boolean {
            events += "foreign-start"
            connects++
            if (connects == failConnectCommand) return false
            if (connects == dropConnectCommand) return true
            owner = foreign
            return true
        }

        override fun markYield() {
            events += "yield"
        }
        override fun route(address: String, device: String) {
            check(address != badRouteFor) { "Route inspection failed" }
            val actual = when {
                address == "192.0.2.2" -> "lab0"
                owner != null -> "foreign0"
                active -> RoutePlan.SINGBOX_LINUX_INTERFACE
                else -> "lab0"
            }
            check(device == actual) { "Unexpected route for $address" }
        }

        override fun request(address: String): String = when {
            owner != null -> {
                foreignRequests++
                if (foreignRequests == foreignTrafficFailureAt) "wrong" else "foreign"
            }
            active && address == InstalledLinuxVpnHandoverSmoke.SPLIT -> if (badSplitTraffic) "wrong" else "split"
            active -> if (badTunnelTraffic) "unexpected" else "ozero"
            else -> if (badUplink || (badUplinkAfterYield && events.contains("takeover"))) {
                "unexpected"
            } else {
                "uplink"
            }
        }

        override fun policyUnchanged(): Boolean {
            policyChecks++
            return !policyChanged && policyChecks != policyFailureAt
        }
        override fun verifyDns() {
            if (failDns && replaceSessionOnDnsFailure) current = false
            check(!failDns) { "DNS failed" }
        }
        override fun verifyIpv6Uplink() {
            check(!active)
            check(!badIpv6AfterYield || !events.contains("takeover"))
        }
        override fun verifyIpv6Blocked() {
            check(active)
            check(!badIpv6Blocked)
        }
        override fun stage(name: String) {
            events += name
            if (name == failStage) {
                if (cancelStage) throw CancellationException("Stage cancelled")
                error("Stage failed: $name")
            }
        }
        override suspend fun pause(millis: Long) {
            if (cancelConfirmation && active && owner != null) throw CancellationException("Cancelled")
            if (replaceDuringTakeover && active && owner != null) current = false
        }
    }

    @Test
    fun `handover uses production switching and confirms both directions`() = runBlocking {
        val ports = Ports()
        InstalledLinuxHandoverScenario(ports).runScenarios()
        assertEquals(
            listOf(
                "competitor-active", "foreign-stop", "start", "handover", "traffic-dns-split",
                "stop", "foreign-start", "stop-restore", "foreign-stop", "foreign-start", "rollback",
                "foreign-stop", "start", "foreign-start", "yield", "stop", "takeover", "foreign-stop",
            ),
            ports.events,
        )
        assertFalse(ports.active)
        assertEquals(null, ports.owner)
    }

    @Test
    fun `DNS failure stops only the owned session without starting competitor`() {
        val ports = Ports().apply { failDns = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals(
            listOf("competitor-active", "foreign-stop", "start", "handover", "stop"),
            ports.events,
        )
        assertFalse(ports.active)
        assertEquals(null, ports.owner)
    }

    @Test
    fun `failed cleanup after DNS failure keeps the live session and never restores over it`() {
        val ports = Ports().apply {
            failDns = true
            failStopAt = 1
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals("DNS failed", failure.message)
        assertEquals(1, failure.suppressed.size)
        assertTrue(failure.suppressed.single() is IllegalStateException)
        assertEquals(1, ports.events.count { it == "stop" })
        assertFalse(ports.events.contains("foreign-start"))
        assertTrue(ports.active)
        assertEquals(null, ports.owner)
    }

    @Test
    fun `each milestone failure leaves the correct owner and never repeats a switch`() {
        val cases = listOf(
            Triple("competitor-active", 0, 0),
            Triple("handover", 1, 0),
            Triple("traffic-dns-split", 1, 0),
            Triple("stop-restore", 1, 1),
            Triple("rollback", 1, 2),
            Triple("takeover", 2, 3),
        )
        for ((stage, starts, restores) in cases) {
            val ports = Ports().apply { failStage = stage }
            val failure = assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
            }
            assertEquals("Stage failed: $stage", failure.message)
            assertEquals(starts, ports.events.count { it == "start" })
            assertEquals(starts, ports.events.count { it == "stop" })
            assertEquals(restores, ports.events.count { it == "foreign-start" })
            assertFalse(ports.active)
            val expectedOwner = if (stage == "handover" || stage == "traffic-dns-split") null else "foreign0"
            assertEquals(expectedOwner, ports.owner?.interfaceName)
            assertEquals(stage, ports.events.last { it in cases.map { entry -> entry.first } })
        }
    }

    @Test
    fun `cancellation remains primary when stopping the owned tunnel fails`() {
        val ports = Ports().apply {
            failStage = "handover"
            cancelStage = true
            failStopAt = 1
        }
        val failure = assertThrows(CancellationException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals("Stage cancelled", failure.message)
        assertEquals(1, failure.suppressed.size)
        assertTrue(ports.active)
        assertEquals(1, ports.events.count { it == "stop" })
        assertFalse("foreign-start" in ports.events)
    }

    @Test
    fun `post startup inspection failures stop only the owned tunnel`() {
        for (inspection in listOf("unknown", "throws", "replaced")) {
            val ports = Ports().apply { postStartInspection = inspection }
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
            }
            assertEquals(1, ports.events.count { it == "start" })
            assertEquals(1, ports.events.count { it == "stop" })
            assertFalse(ports.active)
            if (inspection == "replaced") {
                assertEquals("other0", ports.owner?.interfaceName)
                assertFalse("foreign-start" in ports.events)
            } else {
                assertEquals(null, ports.owner)
                assertFalse("foreign-start" in ports.events)
            }
            assertFalse("yield" in ports.events)
        }
    }

    @Test
    fun `lost session ownership after startup never stops or restores over the replacement`() {
        val ports = Ports().apply { postStartInspection = "lost" }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertTrue(ports.active)
        assertFalse("stop" in ports.events)
        assertFalse("foreign-start" in ports.events)
        assertFalse("yield" in ports.events)
    }

    @Test
    fun `unconfirmed cleanup after DNS failure never restores over a possibly live session`() {
        val ports = Ports().apply {
            failDns = true
            unconfirmedStopAt = 1
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals(1, ports.events.count { it == "stop" })
        assertFalse(ports.events.contains("foreign-start"))
        assertFalse(ports.active)
    }

    @Test
    fun `changed preflight owner is never disconnected`() {
        val ports = Ports().apply { replacePreflight = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals(listOf("competitor-active"), ports.events)
        assertEquals("foreign0", ports.owner?.interfaceName)
    }

    @Test
    fun `failed or unconfirmed foreign stop never starts Ozero`() {
        for (ports in listOf(
            Ports().apply { rejectDisconnectCommand = true },
            Ports().apply { retainForeignOnDisconnect = true },
        )) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
            }
            assertEquals(1, ports.events.count { it == "foreign-stop" })
            assertFalse(ports.events.contains("start"))
            assertFalse(ports.events.contains("foreign-start"))
            assertEquals("foreign0", ports.owner?.interfaceName)
        }
    }

    @Test
    fun `cleanup cannot disconnect a replacement session or restore over it`() {
        val ports = Ports().apply {
            failDns = true
            replaceSessionOnDnsFailure = true
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertFalse(ports.events.contains("stop"))
        assertFalse(ports.events.contains("foreign-start"))
    }

    @Test
    fun `failed startup leaves the verified competitor stopped`() {
        val ports = Ports().apply { failedStart = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertEquals(0, ports.events.count { it == "foreign-start" })
        assertEquals(null, ports.owner)
        assertFalse(ports.active)
    }

    @Test
    fun `unknown or replaced owner after release never starts over another VPN`() {
        for (ports in listOf(
            Ports().apply { replaceBeforeStart = true },
            Ports().apply { unknownBeforeStart = true },
        )) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
            }
            assertFalse(ports.events.contains("start"))
            assertFalse(ports.events.contains("foreign-start"))
            assertFalse(ports.events.contains("stop"))
        }
    }

    @Test
    fun `IPv6 check requires both missing route and failed actual request`() {
        verifyInstalledHandoverIpv6Blocked(2) { throw IOException("No route") }
        assertThrows(IllegalStateException::class.java) {
            verifyInstalledHandoverIpv6Blocked(0) { error("Request must not run") }
        }
        assertThrows(IllegalStateException::class.java) { verifyInstalledHandoverIpv6Blocked(2) { "escaped" } }
        assertThrows(IllegalArgumentException::class.java) {
            verifyInstalledHandoverIpv6Blocked(2) { throw IllegalArgumentException("Invalid request") }
        }
        assertThrows(IllegalStateException::class.java) {
            verifyInstalledHandoverIpv6Blocked(2) { readInstalledHttpMarker("H".byteInputStream()) }
        }
    }

    @Test
    fun `startup diagnostics distinguish dispatch timeout verification and cleanup failures`() {
        val cases = listOf(
            DesktopEngineStartOutcome.Failed(true, ru.ozero.desktop.vpn.core.KARING_DISPATCH_FAILURE_MESSAGE) to
                "start-dispatch-failed",
            DesktopEngineStartOutcome.Failed(true, ru.ozero.desktop.vpn.core.KARING_DISCONNECT_TIMEOUT_MESSAGE) to
                "start-disconnect-timeout",
            DesktopEngineStartOutcome.Failed(true, "failed", "ROUTING_POLICY_UNVERIFIED") to
                "start-route-unverified",
            DesktopEngineStartOutcome.Failed(false, "failed") to "start-cleanup-unconfirmed",
            DesktopEngineStartOutcome.Failed(true, "failed") to "start-engine-failed",
        )
        for ((outcome, detail) in cases) assertEquals(detail, handoverStartDetail(outcome, true))
        assertEquals("start-before-engine", handoverStartDetail(DesktopEngineStartOutcome.Cancelled, false))
        assertEquals("start-engine-failed", handoverStartDetail(DesktopEngineStartOutcome.Rejected, true))
    }

    @Test
    fun `startup diagnostics expose only known helper codes`() {
        fun failure(code: String?) = DesktopEngineStartOutcome.Failed(
            true, "private diagnostic", errorCode = code,
        )
        assertEquals("DNS_REDIRECT_FAILED", handoverHelperCode(failure("DNS_REDIRECT_FAILED")))
        assertEquals("DNS_REVERSE_MAPPING_INVALID", handoverHelperCode(failure("DNS_REVERSE_MAPPING_INVALID")))
        assertEquals("DNS_SETUP_FAILED", handoverHelperCode(failure("DNS_SETUP_FAILED")))
        assertEquals("ROUTE_CONFLICT", handoverHelperCode(failure("ROUTE_CONFLICT")))
        assertEquals(null, handoverHelperCode(failure("private diagnostic")))
        assertEquals(null, handoverHelperCode(failure(null)))
        assertEquals(null, handoverHelperCode(DesktopEngineStartOutcome.Cancelled))
    }

    @Test
    fun `unconfirmed startup cleanup does not restore over a possible tunnel`() {
        val ports = Ports().apply { throwingStart = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertFalse(ports.events.contains("foreign-start"))
        assertEquals(null, ports.owner)
    }

    @Test
    fun `incorrect tunnel traffic fails even when routes and DNS look valid`() {
        val ports = Ports().apply { badTunnelTraffic = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertFalse(ports.active)
        assertEquals(null, ports.owner)
        assertFalse(ports.events.contains("traffic-dns-split"))
    }

    @Test
    fun `failed traffic prerequisites leave the released competitor stopped`() {
        val cases = listOf(
            Ports().apply { badRouteFor = InstalledLinuxVpnHandoverSmoke.SPLIT },
            Ports().apply { badRouteFor = InstalledLinuxVpnHandoverSmoke.DNS },
            Ports().apply { badIpv6Blocked = true },
            Ports().apply { badSplitTraffic = true },
        )
        for (ports in cases) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
            }
            assertFalse(ports.active)
            assertEquals(null, ports.owner)
            assertEquals(1, ports.events.count { it == "stop" })
            assertFalse(ports.events.contains("traffic-dns-split"))
        }
    }

    @Test
    fun `changed policy fails without modifying policy`() {
        val ports = Ports().apply { policyChanged = true }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { InstalledLinuxHandoverScenario(ports).runScenarios() }
        }
        assertTrue(ports.policyChanged)
        assertFalse(ports.active)
        assertEquals(null, ports.owner)
    }

}
