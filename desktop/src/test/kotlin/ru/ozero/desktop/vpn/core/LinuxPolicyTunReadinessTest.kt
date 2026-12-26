package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.engines.singbox.PROBE_HOSTS
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LinuxPolicyTunReadinessTest {
    private val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())

    @Test
    fun `missing and unreadable probe resources never reach the launcher`() = runBlocking {
        for (resource in listOf<() -> java.io.InputStream?>({ null }, { throw IOException("unreadable") })) {
            val probe = LinuxPolicyTunReadiness(
                launch = { error("Missing program must not launch") },
                probeProgram = { loadLinuxPolicyProbe(resource) },
            )
            assertTrue(probe.verify(policy, "warp") is LinuxPolicyProbeResult.Unavailable)
        }
    }

    @Test
    fun `child wait timeout discards even valid output and kills the outstanding process`() = runBlocking {
        val process = ProbeProcess("""{"status":"ok","ip":"1.1.1.1"}""", blocked = true, timedOut = true)
        val probe = LinuxPolicyTunReadiness(launch = { process })
        val result = probe.verify(policy, "warp") as LinuxPolicyProbeResult.Unavailable
        assertEquals(LinuxPolicyProbeResult.Reason.PROCESS_TIMEOUT, result.reason)
        assertTrue(process.destroyed)
    }

    @Test
    fun `probe reason is restricted to known diagnostic categories`() = runBlocking {
        val expected = mapOf(
            "dns" to LinuxPolicyProbeResult.Reason.DNS,
            "tls" to LinuxPolicyProbeResult.Reason.TLS,
            "http" to LinuxPolicyProbeResult.Reason.HTTP,
            "network" to LinuxPolicyProbeResult.Reason.NETWORK,
            "timeout" to LinuxPolicyProbeResult.Reason.TIMEOUT,
            "checker_ca" to LinuxPolicyProbeResult.Reason.CHECKER_CA,
            "mixed" to LinuxPolicyProbeResult.Reason.MIXED,
            "https://private.example/key" to LinuxPolicyProbeResult.Reason.CHECKER,
            "process_timeout" to LinuxPolicyProbeResult.Reason.CHECKER,
        )
        for ((wire, reason) in expected) {
            val output = JSONObject().put("status", "unavailable").put("reason", wire).toString()
            val probe = LinuxPolicyTunReadiness(launch = { ProbeProcess(output) })
            val result = probe.verify(policy, "warp") as LinuxPolicyProbeResult.Unavailable
            assertEquals(reason, result.reason)
            assertFalse(result.toString().contains("private.example"))
        }
    }

    @Test
    fun `policy hosts and independent Python paths match the pinned HTTPS endpoints`() {
        val program = requireNotNull(javaClass.getResourceAsStream("/linux_policy_probe.py"))
            .bufferedReader().use { it.readText() }
        val body = program.substringAfter("paths = {", missingDelimiterValue = "")
            .substringBefore("\n}", missingDelimiterValue = "")
        val entry = Regex("""\s*"([^"]+)":\s*"([^"]+)",\s*""")
        val rows = body.lineSequence().filter { it.isNotBlank() }.map { line ->
            val match = requireNotNull(entry.matchEntire(line))
            match.groupValues[1] to match.groupValues[2]
        }.toList()
        assertTrue(rows.isNotEmpty())
        assertEquals(rows.size, rows.toMap().size)
        val endpoints = DesktopInternetVerifier.DEFAULT_ENDPOINTS.map { value ->
            val url = URI(value)
            assertEquals("https", url.scheme)
            assertEquals(-1, url.port)
            assertNull(url.userInfo)
            assertNull(url.fragment)
            val path = url.rawPath + (url.rawQuery?.let { "?$it" } ?: "")
            requireNotNull(url.host) to path
        }
        assertEquals(endpoints.size, endpoints.toMap().size)
        assertEquals(endpoints, rows)
        assertEquals(endpoints.map { it.first }, PROBE_HOSTS)
    }

    @Test
    fun `probe uses the packaged program pinned tunnel resolver and existing metadata services`() = runBlocking {
        val probe = LinuxPolicyTunReadiness(launch = { command ->
            assertEquals(listOf("/usr/bin/python3", "-I", "-S", "-B", "-c"), command.take(5))
            val program = requireNotNull(javaClass.getResourceAsStream("/linux_policy_probe.py"))
            assertEquals(program.bufferedReader().use { it.readText() }, command[5])
            assertEquals(
                listOf(
                    "ozero-sbox",
                    "10.89.0.1",
                    "198.18.0.0/15",
                    "9.9.9.9",
                    "ipapi.co",
                    "ifconfig.co",
                    "www.cloudflare.com",
                    "api.ipify.org",
                ),
                command.drop(6),
            )
            ProbeProcess("""{"status":"ok","ip":"8.8.8.8","country":"US","countryCode":"US","city":"New York"}""")
        })
        val result = probe.verify(policy, "warp", "9.9.9.9")
        assertFalse(result.toString().contains("8.8.8.8"))
        assertFalse(result.toString().contains("New York"))
        assertEquals(
            LinuxPolicyProbeResult.Verified(DesktopIpInfo("8.8.8.8", "US", "US", "New York")),
            result,
        )
    }

    @Test
    fun `direct block different engine or ambiguous IP routing never launches a probe`() = runBlocking {
        val probe = LinuxPolicyTunReadiness(launch = { error("must not resolve or connect") })
        val excluded = listOf(
            policy.copy(defaultAction = DesktopRoutingAction.DIRECT),
            policy.copy(defaultAction = DesktopRoutingAction.BLOCK),
            policy.copy(defaultEngineId = "fptn"),
            policy.copy(rules = listOf(rule().copy(domainSuffixes = listOf("co", "com", "org")))),
            policy.copy(rules = listOf(rule().copy(ipCidrs = listOf("0.0.0.0/0")))),
            policy.copy(rules = listOf(rule().copy(processNames = listOf("python3")))),
            policy.copy(
                rules = listOf(
                    rule().copy(
                        matchMode = DesktopRoutingMatchMode.ALL,
                        domainSuffixes = listOf("co", "com", "org"),
                    ),
                ),
            ),
            policy.copy(
                rules = listOf(
                    rule().copy(matchMode = DesktopRoutingMatchMode.ALL, ipCidrs = listOf("0.0.0.0/0")),
                ),
            ),
            policy.copy(
                rules = listOf(
                    rule().copy(
                        matchMode = DesktopRoutingMatchMode.ANY,
                        domains = listOf("other.example"),
                        processPaths = listOf("/usr/bin/python3"),
                    ),
                ),
            ),
        )
        for (excludedPolicy in excluded) {
            assertTrue(probe.verify(excludedPolicy, "warp") is LinuxPolicyProbeResult.Unavailable)
        }
    }

    @Test
    fun `policy engine identifiers retain the same case sensitivity as the outbound map`() = runBlocking {
        val pinned = policy.copy(defaultEngineId = "Warp")
        val probe = LinuxPolicyTunReadiness(launch = { ProbeProcess("""{"status":"ok","ip":"8.8.8.8"}""") })
        assertTrue(probe.verify(pinned, "warp") is LinuxPolicyProbeResult.Unavailable)
        assertTrue(probe.verify(pinned, "Warp") is LinuxPolicyProbeResult.Verified)
    }

    @Test
    fun `only endpoints routed to the active engine may be contacted`() = runBlocking {
        val probe = LinuxPolicyTunReadiness(launch = { command ->
            assertEquals(listOf("ifconfig.co", "www.cloudflare.com", "api.ipify.org"), command.drop(10))
            ProbeProcess("""{"status":"ok","ip":"8.8.8.8"}""")
        })
        for (action in DesktopRoutingAction.entries) {
            val excluded = rule().copy(
                action = action,
                engineId = if (action == DesktopRoutingAction.ENGINE) "fptn" else null,
                domains = listOf("ipapi.co"),
            )
            val disabled = rule().copy(id = "disabled", enabled = false, domains = listOf("ifconfig.co"))
            val active = rule().copy(id = "active", action = DesktopRoutingAction.ENGINE, engineId = "warp")
            val split = policy.copy(rules = listOf(excluded, disabled, active))
            assertEquals(
                LinuxPolicyProbeResult.Verified(DesktopIpInfo("8.8.8.8", null, null, null)),
                probe.verify(split, "warp"),
            )
        }
    }

    @Test
    fun `missing program permissions malformed results and service errors never confirm a session`() = runBlocking {
        val launches = listOf<() -> Process>(
            { throw IOException("private config") },
            { throw SecurityException("private config") },
            { ProbeProcess("private config") },
            { ProbeProcess("x".repeat(4097)) },
            { ProbeProcess("""{"status":"ok"}""") },
            { ProbeProcess("""{"status":"unavailable"}""") },
            { ProbeProcess("""{"status":"ok","ip":"8.8.8.8"}""", exit = 1) },
        )
        launches.forEach { launch ->
            val probe = LinuxPolicyTunReadiness(launch = { launch() })
            val result = probe.verify(policy, "warp")
            assertTrue(result is LinuxPolicyProbeResult.Unavailable)
            assertFalse(result.toString().contains("private config"))
        }
    }

    @Test
    fun `static bound egress and repeated endpoint failure are distinct unverified results`() = runBlocking {
        val kinds = mapOf(
            "egress" to LinuxPolicyProbeResult.UnavailableKind.TUNNEL_TRAFFIC_CONFIRMED,
            "endpoints" to LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE,
            "unavailable" to LinuxPolicyProbeResult.UnavailableKind.CHECKER_UNAVAILABLE,
        )
        for ((status, kind) in kinds) {
            val probe = LinuxPolicyTunReadiness(launch = { ProbeProcess("""{"status":"$status"}""") })
            val result = probe.verify(policy, "warp")
            assertTrue(result is LinuxPolicyProbeResult.Unavailable && result.kind == kind)
        }
    }

    @Test
    fun `static DNS requires the same owned broker receipt before and after the probe`() = runBlocking {
        val id = "76f8388f-317b-447c-9a9c-145e14858478"
        fun receipt() = JSONObject()
            .put("leaseId", id)
            .put("routeId", "65f8388f-317b-447c-9a9c-145e14858478")
            .put("classifierId", "54f8388f-317b-447c-9a9c-145e14858478")
            .put("ifIndex", 15).put("pid", 123).put("startTicks", 42).put("guardHandle", 7)
            .put("resolver", "1.1.1.1").put("guardFingerprint", "a".repeat(64))
            .put("configFingerprint", "b".repeat(64)).put("nssFingerprint", "none")
            .put("parentFingerprint", "d".repeat(64))
        val response = """{"status":"nft-ok","ip":"8.8.8.8"}"""
        var calls = 0
        val matching = LinuxPolicyTunReadiness(
            launch = { command ->
                assertTrue(command.any { it == "--static-proof=$id:15:${"b".repeat(64)}" })
                ProbeProcess(response)
            },
            deviceIdentity = { id to 15 },
            inspectDns = {
                calls++
                receipt()
            },
        )
        assertTrue(matching.verify(policy, "warp", "1.1.1.1") is LinuxPolicyProbeResult.Verified)
        assertEquals(2, calls)

        calls = 0
        val replaced = LinuxPolicyTunReadiness(
            launch = { ProbeProcess(response) },
            deviceIdentity = { id to 15 },
            inspectDns = { if (calls++ == 0) receipt() else receipt().put("guardHandle", 8) },
        )
        val result = replaced.verify(policy, "warp", "1.1.1.1")
        assertTrue(
            result is LinuxPolicyProbeResult.Unavailable &&
                result.kind == LinuxPolicyProbeResult.UnavailableKind.TUNNEL_TRAFFIC_CONFIRMED,
        )
        for ((key, changed) in mapOf(
            "ifIndex" to 16,
            "pid" to 124,
            "startTicks" to 43,
            "guardFingerprint" to "c".repeat(64),
            "configFingerprint" to "c".repeat(64),
            "nssFingerprint" to "c".repeat(64),
            "parentFingerprint" to "c".repeat(64),
            "routeId" to "43f8388f-317b-447c-9a9c-145e14858478",
        )) {
            var current = 0
            val changedOwner = LinuxPolicyTunReadiness(
                launch = { ProbeProcess(response) },
                deviceIdentity = { id to 15 },
                inspectDns = { if (current++ == 0) receipt() else receipt().put(key, changed) },
            )
            val stale = changedOwner.verify(policy, "warp", "1.1.1.1")
            assertTrue(
                stale is LinuxPolicyProbeResult.Unavailable &&
                    stale.kind == LinuxPolicyProbeResult.UnavailableKind.TUNNEL_TRAFFIC_CONFIRMED,
            )
        }
        val unowned = LinuxPolicyTunReadiness(
            launch = { ProbeProcess(response) },
            deviceIdentity = { id to 15 },
            inspectDns = { throw IOException("broker unavailable") },
        )
        assertTrue(unowned.verify(policy, "warp", "1.1.1.1") is LinuxPolicyProbeResult.Unavailable)
    }

    @Test
    fun `explicit system DNS and route failures stay distinct from service outages`() = runBlocking {
        for ((status, message) in mapOf("dns" to "DNS", "route" to "маршрут")) {
            val probe = LinuxPolicyTunReadiness(launch = { ProbeProcess("""{"status":"$status"}""") })
            val result = probe.verify(policy, "warp")
            assertTrue(result is LinuxPolicyProbeResult.Failed)
            assertTrue(result.toString().contains(message))
        }
    }

    @Test
    fun `cancellation terminates the in-flight child without publishing an outcome`() = runBlocking {
        val child = ProbeProcess("", blocked = true)
        val probe = LinuxPolicyTunReadiness(launch = { child })
        val attempt = async { probe.verify(policy, "warp") }
        withTimeout(3_000) {
            child.waiting.await()
            attempt.cancelAndJoin()
        }
        assertTrue(attempt.isCancelled)
        assertFalse(child.isAlive)
        assertTrue(child.destroyed)
    }

    @Test
    fun `deadline stops a blocked child and leaves the next attempt usable`() = runBlocking {
        val child = ProbeProcess("", blocked = true)
        val probe = LinuxPolicyTunReadiness(launch = { child }, timeoutMillis = 500)
        val result = withTimeout(3_000) { probe.verify(policy, "warp") }
        assertTrue(result is LinuxPolicyProbeResult.Unavailable)
        assertTrue(child.destroyed)
        val retry = LinuxPolicyTunReadiness(launch = { ProbeProcess("""{"status":"ok","ip":"8.8.8.8"}""") })
        assertTrue(retry.verify(policy, "warp") is LinuxPolicyProbeResult.Verified)
    }

    private fun rule() = DesktopRoutingRule(
        id = "rule",
        priority = 1,
        enabled = true,
        action = DesktopRoutingAction.DIRECT,
        domains = listOf("other.example"),
        matchMode = DesktopRoutingMatchMode.ANY,
    )

    private class ProbeProcess(
        response: String,
        private val exit: Int = 0,
        blocked: Boolean = false,
        private val timedOut: Boolean = false,
    ) : Process() {
        private val output = response.byteInputStream()
        private val release = CountDownLatch(if (blocked) 1 else 0)
        val waiting = CompletableDeferred<Unit>()
        var destroyed = false
            private set

        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = output
        override fun getErrorStream() = "".byteInputStream()
        override fun exitValue() = exit
        override fun waitFor() = exit
        override fun isAlive() = release.count > 0

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waiting.complete(Unit)
            return !timedOut && release.await(timeout, unit)
        }

        override fun destroy() {
            destroyed = true
            release.countDown()
        }
    }

    @Test
    fun `geo services routed outside the engine still leave neutral services for verification`() = runBlocking {
        val probe = LinuxPolicyTunReadiness(launch = { command ->
            assertEquals(listOf("www.cloudflare.com", "api.ipify.org"), command.drop(10))
            ProbeProcess("""{"status":"ok","ip":"8.8.8.8","countryCode":"NL"}""")
        })
        val geoDirect = rule().copy(domains = listOf("ipapi.co", "ifconfig.co"))
        val result = probe.verify(policy.copy(rules = listOf(geoDirect)), "warp")
        assertEquals(LinuxPolicyProbeResult.Verified(DesktopIpInfo("8.8.8.8", null, "NL", null)), result)
    }
}
