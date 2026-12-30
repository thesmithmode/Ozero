package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore

class LinuxHelperSessionBrokerTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `DNS inspection uses only the already owned device lease and no payload`() {
        val requests = mutableListOf<JSONObject>()
        val process = FakeBrokerProcess(responseOverride = { request ->
            requests += request
            val result = if (request.getString("operation") == "inspect-policy-dns") {
                JSONObject().put("status", "unavailable")
            } else {
                JSONObject()
            }
            JSONObject().put("requestId", request.getString("requestId")).put("ok", true).put("result", result)
        })
        newClient(process).use { client ->
            val id = uuid()
            assertThrows(IllegalStateException::class.java) { client.inspectPolicyDns(id, 2_000) }
            val lease = client.start(id, JSONObject().put("mode", "singbox-tun"))
            assertEquals("unavailable", client.inspectPolicyDns(id, 2_000).getString("status"))
            val inspection = requests.single { it.getString("operation") == "inspect-policy-dns" }
            assertEquals(id, inspection.getString("leaseId"))
            assertTrue(inspection.isNull("payload"))
            lease.close()
        }
    }

    @Test
    fun `cancelling DNS inspection while its frame is being written preserves the broker`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
            client.use {
                val id = uuid()
                val lease = client.start(id, JSONObject().put("mode", "singbox-tun"))
                process.holdNextWrite()
                val interrupted = AtomicBoolean(false)
                val caller = Thread {
                    try {
                        LinuxHelperSessionBroker.dnsInspection.inspect(id, 2_000)
                    } catch (_: InterruptedException) {
                        interrupted.set(true)
                    }
                }
                try {
                    caller.start()
                    assertTrue(process.heldWriteEntered.await(2, TimeUnit.SECONDS))
                    caller.interrupt()
                    caller.join(2_000)
                    assertFalse(caller.isAlive)
                    assertTrue(interrupted.get())
                    assertEquals(0, process.destroyCalls.get())
                } finally {
                    process.releaseHeldWrite()
                    caller.join(2_000)
                }
                assertTrue(process.awaitRequestCount(2, 2_000))
                lease.close()
                assertEquals(0, process.destroyCalls.get())
            }
        }
    }

    @Test
    fun `Karing preflight uses a read-only request and preserves helper failures`() {
        val requests = mutableListOf<JSONObject>()
        val process = FakeBrokerProcess(responseOverride = { request ->
            requests += request
            if (requests.size == 1) {
                JSONObject()
                    .put("requestId", request.getString("requestId"))
                    .put("ok", true)
                    .put(
                        "result",
                        JSONObject().put("interface", "tun0").put("owner", "karing").put("interfaceIndex", 7),
                    )
            } else {
                JSONObject()
                    .put("requestId", request.getString("requestId"))
                    .put("ok", false)
                    .put("error", "inspection failed")
                    .put("error_code", "HELPER_FAILED")
                    .put("error_params", JSONObject())
            }
        })
        newClient(process).use { client ->
            val owner = ru.ozero.desktop.vpn.core.parseKaringPreflight(client.karingPreflight())
            assertEquals("tun0", owner?.interfaceName)
            assertEquals(7, owner?.interfaceIndex)
            val failure = assertThrows(LinuxHelperBrokerException::class.java) { client.karingPreflight() }
            assertEquals("HELPER_FAILED", failure.errorCode)
            assertEquals(listOf("karing-preflight", "karing-preflight"), requests.map { it.getString("operation") })
            assertTrue(requests.all { it.isNull("payload") })
            assertTrue(requests[0].getString("leaseId") != requests[1].getString("leaseId"))
        }
    }

    @Test
    fun `structured helper errors map to safe Russian advice`() {
        assertEquals(
            "Обнаружен конфликт маршрутизации. Отключите этот VPN в его приложении или NetworkManager " +
                "и повторите подключение. Ozero оставил его маршруты без изменений.",
            linuxHelperFailureText("ROUTE_CONFLICT", JSONObject()),
        )
        val identified = linuxHelperFailureText(
            "ROUTE_CONFLICT",
            JSONObject().put("interface", "tailscale0").put("owner", "tailscaled"),
        )
        assertTrue(identified.contains("tailscale0"))
        assertTrue(identified.contains("tailscaled"))
        assertTrue(identified.contains("Отключите exit node (tailscale set --exit-node=) или выполните tailscale down"))
        val unknownInterface = linuxHelperFailureText(
            "ROUTE_CONFLICT",
            JSONObject().put("interface", "unrecognized0"),
        )
        assertTrue(unknownInterface.contains("ip link show dev unrecognized0"))
        assertTrue(unknownInterface.contains("службе, которая его создала"))
        assertTrue(linuxHelperFailureText("HELPER_FAILED", JSONObject()).startsWith("Сетевой помощник не смог"))
        assertEquals(
            LinuxHelperDependency.NETWORK_MANAGER.installHint,
            linuxHelperFailureText("DEPENDENCY_MISSING", JSONObject().put("dependency", "network-manager")),
        )
        assertTrue(
            linuxHelperFailureText("TUN_UNAVAILABLE", JSONObject()).contains("Устройство Linux TUN недоступно"),
        )
        assertTrue(
            linuxHelperFailureText("TOOL_UNSUPPORTED", JSONObject().put("tool", "iproute2")).contains("iproute2"),
        )
        assertTrue(
            linuxHelperFailureText("WORKER_START_FAILED", JSONObject()).contains("запустить операцию"),
        )
    }

    @Test
    fun `missing Linux dependencies have Russian package installation hints`() {
        val nmcli = requireNotNull(LinuxHelperDependency.fromResponse("nmcli is unavailable"))
        val resolvectl = requireNotNull(LinuxHelperDependency.fromResponse("resolvectl is unavailable"))
        val iproute2 = requireNotNull(
            LinuxHelperDependency.fromCode("DEPENDENCY_MISSING", JSONObject().put("dependency", "iproute2")),
        )
        val cause = LinuxHelperBrokerException(resolvectl.response, missingDependency = resolvectl)
        val wrapped = IllegalStateException("Wrapped helper failure", cause)
        assertTrue(nmcli.installHint.contains("sudo apt install network-manager"))
        assertTrue(iproute2.installHint.contains("sudo apt install iproute2"))
        val dnsHint = requireNotNull(linuxHelperInstallHint(wrapped))
        assertTrue(dnsHint.contains("sudo apt install systemd-resolved"))
        assertTrue(dnsHint.contains("sudo systemctl enable --now systemd-resolved"))
        assertTrue(dnsHint.contains("dnsmasq"))
        assertTrue(dnsHint.contains("Ozero не переключает системный резолвер"))
        assertEquals(dnsHint, LinuxHelperDependency.DNS_RESOLVER.installHint)
        assertTrue(linuxHelperFailureText("RESOLVER_UNAVAILABLE", JSONObject()).contains("systemctl status"))
        assertEquals(null, LinuxHelperDependency.fromResponse("An unrecognized helper error"))
    }

    @Test
    fun `route conflicts name well-known third-party VPNs with a safe manual action`() {
        val tailscale = linuxHelperFailureText(
            "ROUTE_CONFLICT",
            JSONObject().put("interface", "tailscale0").put("owner", "tailscaled"),
        )
        assertTrue(tailscale.contains("с VPN Tailscale"), tailscale)
        assertTrue(tailscale.contains("tailscale down"), tailscale)
        assertTrue(tailscale.contains("без вашего согласия"), tailscale)
        val karing =
            linuxHelperFailureText("ROUTE_CONFLICT", JSONObject().put("interface", "tun0").put("owner", "karing"))
        assertTrue(karing.contains("Karing"), karing)
        val karingService = linuxHelperFailureText(
            "ROUTE_CONFLICT",
            JSONObject().put("interface", "tun0").put("owner", "karingService"),
        )
        assertTrue(karingService.contains("с VPN Karing"), karingService)
        assertTrue(karingService.contains("Отключите VPN в Karing"), karingService)
        assertEquals("WireGuard", linuxConflictingVpnProduct("wg0", null)?.name)
        assertEquals("WireGuard", linuxConflictingVpnProduct("vpn0", "wireguard")?.name)
        assertEquals("Cloudflare WARP", linuxConflictingVpnProduct("CloudflareWARP", null)?.name)
        assertEquals("Mullvad", linuxConflictingVpnProduct("x", "mullvad-daemon")?.name)
        assertEquals("NordVPN", linuxConflictingVpnProduct("nordlynx", null)?.name)
        assertEquals("Clash/Mihomo", linuxConflictingVpnProduct("Mihomo", null)?.name)
        assertEquals("Hiddify", linuxConflictingVpnProduct("tun0", "hiddify")?.name)
        assertEquals("NekoRay/NekoBox", linuxConflictingVpnProduct("tun0", "nekobox_core")?.name)
        assertEquals("sing-box", linuxConflictingVpnProduct("tun0", "sing-box")?.name)
        assertEquals("Xray/V2Ray", linuxConflictingVpnProduct("tun0", "xray")?.name)
        assertEquals(null, linuxConflictingVpnProduct("amn0", null))
        assertEquals("AmneziaVPN", linuxConflictingVpnProduct("awg0", "amneziawg")?.name)
        assertEquals("AmneziaVPN", linuxConflictingVpnProduct("awg0", "amneziawg-go uid=1000")?.name)
        assertEquals("OpenVPN", linuxConflictingVpnProduct("tun0", "openvpn")?.name)
        assertEquals("ZeroTier", linuxConflictingVpnProduct("ztabcdef", null)?.name)
        assertEquals(null, linuxConflictingVpnProduct("tun7", "unknown-daemon"))
        assertEquals(null, linuxConflictingVpnProduct(null, null))
    }

    @Test
    fun `specific helper failure codes map to distinct Russian explanations`() {
        val codes = listOf(
            "SESSION_ACTIVE", "STALE_SESSION", "INSTALLATION_INVALID", "WARP_HANDSHAKE_TIMEOUT",
            "VPN_HANDOVER_FAILED", "ROUTE_SETUP_FAILED", "DNS_REDIRECT_FAILED",
        )
        val generic = linuxHelperFailureText("HELPER_FAILED", JSONObject())
        val texts = codes.map { linuxHelperFailureText(it, JSONObject()) }
        texts.forEach { assertTrue(it != generic && it.any { char -> char in 'а'..'я' }, it) }
        assertEquals(codes.size, texts.toSet().size)
        assertTrue(linuxHelperFailureText("INSTALLATION_INVALID", JSONObject()).contains("--reinstall"))
        assertTrue(linuxHelperFailureText("DNS_REDIRECT_FAILED", JSONObject()).contains("nftables"))
        val warp = linuxHelperFailureText("ENGINE_START_FAILED", JSONObject().put("engine", "warp"))
        assertTrue(warp.contains("WARP (AmneziaWG)"), warp)
        val byedpi = linuxHelperFailureText("ENGINE_START_FAILED", JSONObject().put("engine", "byedpi"))
        assertTrue(byedpi.contains("ByeDPI"), byedpi)
        val unknown = linuxHelperFailureText("ENGINE_START_FAILED", JSONObject().put("engine", "other"))
        assertTrue(unknown.contains("туннель"), unknown)
    }

    @Test
    fun `missing nftables on hosts without systemd-resolved has its own Russian hint`() {
        val params = JSONObject().put("dependency", "nftables")
        val nft = requireNotNull(LinuxHelperDependency.fromCode("DEPENDENCY_MISSING", params))
        assertEquals(LinuxHelperDependency.NFTABLES, nft)
        assertEquals(nft, LinuxHelperDependency.fromResponse("nft is unavailable"))
        assertTrue(nft.installHint.contains("sudo apt install nftables"))
        assertTrue(nft.installHint.contains("/etc/resolv.conf"))
        assertEquals(nft.installHint, linuxHelperFailureText("DEPENDENCY_MISSING", params))
        val cause = LinuxHelperBrokerException(nft.response, missingDependency = nft)
        assertEquals(nft.installHint, linuxHelperInstallHint(IllegalStateException("Wrapped", cause)))
    }

    @Test
    fun `lease identifier validation accepts canonical UUIDs and rejects malformed values`() {
        val validLeaseId = uuid()

        validateLinuxHelperLeaseId(validLeaseId)

        listOf(
            "",
            "not-a-uuid",
            validLeaseId.uppercase(),
            "$validLeaseId-extra",
        ).forEach { invalidLeaseId ->
            assertThrows(IllegalArgumentException::class.java) {
                validateLinuxHelperLeaseId(invalidLeaseId)
            }
        }
    }

    @Test
    fun `replacement broker clears orphaned leases before a reconnect`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val routeLeaseId = uuid()
        val tunnelLeaseId = uuid()
        val reconnectLeaseId = uuid()
        val process = FakeBrokerProcess()
        val client = newClient(process)
        registry.track(routeLeaseId)
        registry.track(tunnelLeaseId)

        registry.brokerFailed(helperMayHaveOwnedLeases = true)
        registry.recoverOrphaned { client.stopOrphanedLease(it) }
        val reconnect = client.start(reconnectLeaseId, JSONObject().put("mode", "hev"))

        val requests = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
            .lineSequence()
            .filter { it.isNotBlank() }
            .map { JSONObject(it) }
            .toList()
        assertEquals(listOf("stop", "stop", "start"), requests.map { it.getString("operation") })
        assertEquals(listOf(tunnelLeaseId, routeLeaseId), requests.take(2).map { it.getString("leaseId") })
        assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
        assertFalse(registry.contains(routeLeaseId))
        assertFalse(registry.contains(tunnelLeaseId))

        reconnect.stop()
        client.close()
    }

    @Test
    fun `starts and stops multiple leases through one broker process`() {
        val launches = AtomicInteger()
        val process = FakeBrokerProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                process
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )

        try {
            val routeLease = client.start(uuid(), JSONObject().put("mode", "routes"))
            val hevLease = client.start(uuid(), JSONObject().put("mode", "hev"))
            assertEquals("READY", hevLease.ready.ready)
            routeLease.stop()
            hevLease.stop()

            assertEquals(1, launches.get())
            assertEquals(4, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `fake broker drains large requests instead of blocking the caller`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        val leaseId = uuid()
        val failure = AtomicReference<Throwable?>()
        val lease = AtomicReference<LinuxHelperSessionLease?>()
        val finished = CountDownLatch(1)
        val sender = Thread({
            runCatching {
                client.start(
                    leaseId,
                    JSONObject().put("mode", "hev").put("padding", "x".repeat(8_192)),
                )
            }.onSuccess(lease::set)
                .onFailure(failure::set)
            finished.countDown()
        }, "large-linux-helper-request-test").apply {
            isDaemon = true
            start()
        }

        assertTrue(finished.await(2, TimeUnit.SECONDS), "Large request write blocked the test thread")
        sender.join(100)
        failure.get()?.let { throw AssertionError("Large helper request failed", it) }
        assertTrue(process.requestBytes.size() > 8_192)

        lease.get()?.stop()
        client.close()
    }

    @Test
    fun `duplicate active lease ID is rejected without sending a second start request`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        val leaseId = uuid()

        try {
            val lease = client.start(leaseId, JSONObject().put("mode", "hev"))

            assertThrows(IllegalArgumentException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "warp"))
            }
            assertEquals(1, process.requestCount.get())
            lease.stop()
            assertEquals(2, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `stopping an unknown or already stopped lease does not launch or message the broker`() {
        val launches = AtomicInteger()
        val process = FakeBrokerProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                process
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )

        try {
            client.stop(uuid())
            assertEquals(0, launches.get())

            val leaseId = uuid()
            client.start(leaseId, JSONObject().put("mode", "hev"))
            client.stop(leaseId)
            client.stop(leaseId)

            assertEquals(1, launches.get())
            assertEquals(2, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `fake broker publishes exit synchronously even when another observer cancels`() {
        val process = FakeBrokerProcess(shutdownExitCode = 23)
        try {
            val cancelled = process.onExit()
            val observer = process.onExit()
            assertTrue(cancelled.cancel(false))
            assertTrue(process.isAlive)
            assertFalse(observer.isDone)

            process.signalExitBeforeStdoutEof()

            assertEquals(process, observer.getNow(null))
            assertEquals(23, process.onExit().getNow(null).exitValue())
            assertTrue(cancelled.isCancelled)
        } finally {
            process.destroy()
        }
    }

    @Test
    fun `lease stop uses a fresh broker after the privileged broker exits`() {
        val leaseId = uuid()
        val crashedBroker = FakeBrokerProcess()
        val replacementBroker = FakeBrokerProcess()
        lateinit var replacementClient: LinuxHelperSessionBrokerClient
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { crashedBroker },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            recoverOrphanedLease = { orphanedLeaseId, timeoutMillis ->
                replacementClient = LinuxHelperSessionBrokerClient(
                    launchBroker = { replacementBroker },
                    expectedUid = { 1000L },
                    startupTimeoutMillis = 2_000,
                    defaultRequestTimeoutMillis = 2_000,
                )
                replacementClient.stopOrphanedLease(orphanedLeaseId, timeoutMillis)
            },
        )

        val lease = client.start(leaseId, JSONObject().put("mode", "hev"))
        crashedBroker.destroy()
        assertThrows(ExecutionException::class.java) { lease.exitSignal.get(2, TimeUnit.SECONDS) }

        lease.stop()

        assertEquals(1, replacementBroker.requestCount.get())
        val sent = replacementBroker.requestBytes.toByteArray().toString(Charsets.UTF_8)
        val stopRequest = JSONObject(sent.trim())
        assertEquals("stop", stopRequest.getString("operation"))
        assertEquals(leaseId, stopRequest.getString("leaseId"))
        replacementClient.close()
        client.close()
    }

    @Test
    fun `authorization denial before helper readiness does not retry privileged stop`() {
        val launches = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                ClosedBeforeReadyProcess(exitCode = 126)
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        val leaseId = uuid()

        val failure = assertThrows(LinuxHelperBrokerException::class.java) {
            client.start(leaseId, JSONObject().put("mode", "warp"))
        }

        assertTrue(failure.helperDidNotRun)
        client.stop(leaseId)

        assertEquals(1, launches.get())
    }

    @Test
    fun `stop after a denied start does not invoke orphan recovery`() {
        val recoveries = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { ClosedBeforeReadyProcess(exitCode = 126) },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 250,
            startupTimeoutMillis = 250,
            defaultRequestTimeoutMillis = 250,
            recoverOrphanedLease = { _, _ -> recoveries.incrementAndGet() },
        )
        val leaseId = uuid()

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "warp"))
            }

            assertTrue(failure.helperDidNotRun)
            client.stop(leaseId)
            assertEquals(0, recoveries.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `authorization readiness timeout terminates broker before stopping an uncreated lease`() {
        val launches = AtomicInteger()
        val process = PendingReadinessProcess()
        val store = DesktopLogStore(tempDir.resolve("authorization-timeout.log"))
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                process
            },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 25,
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 100,
            shutdownTimeoutMillis = 100,
            diagnosticLogger = { message, failure ->
                DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
            },
        )
        val leaseId = uuid()

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "warp"), timeoutMillis = 100)
            }

            assertTrue(failure.helperDidNotRun)
            client.stop(leaseId)
            assertEquals(1, launches.get())
            assertEquals(1, process.destroyCalls.get())
            val logEntries = store.readRecent()
            assertTrue(logEntries.any { it.contains("TimeoutException") })
            assertTrue(logEntries.any { it.contains("LinuxHelperSessionBrokerClient.ensureReady") })
            assertTrue(logEntries.any { it.contains("Linux helper authorization timed out") })
        } finally {
            runCatching { client.close() }
        }
    }

    @Test
    fun `authorization time does not consume the readiness timeout`() {
        val process = FakeBrokerProcess(authorizationDelayMillis = 60)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 250,
            startupTimeoutMillis = 25,
            defaultRequestTimeoutMillis = 2_000,
        )

        try {
            val lease = client.start(uuid(), JSONObject().put("mode", "warp"))

            assertEquals("READY", lease.ready.ready)
            lease.stop()
        } finally {
            client.close()
        }
    }

    @Test
    fun `readiness timeout begins after authorization and still terminates an unready helper`() {
        val process = FakeBrokerProcess(sendReady = false)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 250,
            startupTimeoutMillis = 25,
            defaultRequestTimeoutMillis = 100,
            shutdownTimeoutMillis = 100,
        )

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), JSONObject().put("mode", "warp"), timeoutMillis = 100)
            }

            assertTrue(failure.helperDidNotRun)
            assertEquals(1, process.destroyCalls.get())
        } finally {
            runCatching { client.close() }
        }
    }

    @Test
    fun `helper cannot report readiness before authorization`() {
        val process = FakeBrokerProcess(authorizationEvent = null)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 250,
            startupTimeoutMillis = 250,
            defaultRequestTimeoutMillis = 100,
        )

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), JSONObject().put("mode", "warp"), timeoutMillis = 100)
            }

            assertTrue(failure.message.orEmpty().contains("invalid readiness metadata"))
        } finally {
            runCatching { client.close() }
        }
    }

    @Test
    fun `structured route conflict response is mapped to a safe Russian message`() {
        val process = FakeBrokerProcess(
            startError = "A conflicting VPN route policy is active; disconnect the other VPN and retry. " +
                "Ozero left existing routes unchanged.",
            startErrorCode = "ROUTE_CONFLICT",
            startErrorParams = JSONObject()
                .put("interface", "karing0")
                .put("owner", "karing")
                .put("handoverManager", "network-manager"),
        )
        val client = newClient(process)

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), JSONObject().put("mode", "routes"))
            }

            assertTrue(failure.message.orEmpty().contains("Обнаружен конфликт маршрутизации"))
            assertFalse(failure.message.orEmpty().contains("A conflicting VPN route policy is active"))
            assertEquals(
                LinuxHelperFailureDetails("ROUTE_CONFLICT", "karing0", "karing", "network-manager"),
                linuxHelperFailureDetails(failure),
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun `structured error responses reject fields outside each mode allowlist`() {
        val invalidErrors = listOf(
            "ROUTE_CONFLICT" to JSONObject().put("interface", "lo\nsecret=value"),
            "PORT_IN_USE" to JSONObject().put("engine", "opera"),
            "DEPENDENCY_MISSING" to JSONObject().put("dependency", "untrusted-package"),
            "TOOL_UNSUPPORTED" to JSONObject().put("tool", "unexpected-tool"),
        )

        invalidErrors.forEach { (code, params) ->
            val process = FakeBrokerProcess(
                startError = "Unsafe structured error details",
                startErrorCode = code,
                startErrorParams = params,
            )
            val client = newClient(process)

            try {
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(uuid(), JSONObject().put("mode", "routes"))
                }

                assertTrue(failure.message.orEmpty().contains("unsupported error code"))
                assertFalse(failure.message.orEmpty().contains("untrusted-package"))
                assertEquals(1, process.requestCount.get())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `failed start cleanup makes a later stop a no-op`() {
        val process = FakeBrokerProcess(ignoreStarts = true)
        val client = newClient(process)
        val leaseId = uuid()

        try {
            assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "hev"), timeoutMillis = 50)
            }

            client.stop(leaseId)

            assertEquals(2, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `asynchronous exit event completes the matching lease signal`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        try {
            val lease = client.start(uuid(), JSONObject().put("mode", "hev"))
            process.send(
                JSONObject()
                    .put("event", "exit")
                    .put("leaseId", lease.leaseId)
                    .put("exitCode", 23),
            )

            assertEquals(23, lease.exitSignal.get(2, TimeUnit.SECONDS))
        } finally {
            client.close()
        }
    }

    @Test
    fun `broker EOF completes active lease signals exceptionally`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        try {
            val lease = client.start(uuid(), JSONObject().put("mode", "hev"))
            process.closeStdout()

            assertThrows(ExecutionException::class.java) {
                lease.exitSignal.get(2, TimeUnit.SECONDS)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `broker launch failure records sanitized cause and stack details`() {
        val store = DesktopLogStore(tempDir.resolve("desktop.log"))
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { throw IOException("launch failed token=secret-value-should-not-be-logged") },
            expectedUid = { 1000L },
            diagnosticLogger = { message, failure ->
                DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
            },
        )

        val failure = assertThrows(LinuxHelperBrokerException::class.java) {
            client.start(uuid(), JSONObject().put("mode", "hev"), 2_000)
        }
        assertTrue(failure.helperDidNotRun)

        val log = store.readRecent().joinToString("\n")
        assertTrue(log.contains("caused by: java.io.IOException: launch failed"))
        assertTrue(log.contains("LinuxHelperSessionBrokerClient.ensureReady"))
        assertFalse(log.contains("secret-value-should-not-be-logged"))
    }

    @Test
    fun `shutdown cleanup failure is recorded through the diagnostic logger once`() {
        val store = DesktopLogStore(tempDir.resolve("shutdown.log"))
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { throw IOException("not launched") },
            diagnosticLogger = { message, failure ->
                DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
            },
        )
        val failure = IOException("helper cleanup failed")

        client.recordShutdownFailure(failure)
        client.recordShutdownFailure(failure)

        val entries = store.readRecent()
        assertEquals(1, entries.count { it.contains("Linux helper lease cleanup failed during shutdown") })
        assertTrue(entries.any { it.contains("java.io.IOException: helper cleanup failed") })
    }

    @Test
    fun `remote diagnostics retain sanitized message and bounded remote stack`() {
        val store = DesktopLogStore(tempDir.resolve("remote-diagnostic.log"))
        val frame = JSONObject()
            .put("event", "diagnostic")
            .put("version", 1)
            .put("operation", "start")
            .put("requestId", "12345678-1234-1234-1234-123456789abc")
            .put("mode", "singbox-tun")
            .put("type", "ValueError")
            .put("message", "bad credentials token=remote-secret-value-should-not-leak")
            .put(
                "stack",
                JSONArray().put(
                    JSONObject()
                        .put("file", "/private/path/session_helper.py")
                        .put("line", 42)
                        .put("function", "start_lease"),
                ),
            )

        val remoteFailure = requireNotNull(parseLinuxHelperDiagnosticFrame(frame.toString()))
        DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", "Remote helper failure", remoteFailure)
        val log = store.readRecent().joinToString("\n")

        assertTrue(
            log.contains(
                "Remote helper start mode=singbox-tun requestId=12345678-1234-1234-1234-123456789abc " +
                    "failed: ValueError: bad credentials token=<redacted>",
            ),
        )
        assertTrue(log.contains("ozero.helper.start_lease(session_helper.py:42)"))
        assertFalse(log.contains("remote-secret-value-should-not-leak"))
        assertFalse(log.contains("/private/path"))
    }

    @Test
    fun `remote request diagnostic retains ID when unsupported mode is omitted and sanitizes log`() {
        val store = DesktopLogStore(tempDir.resolve("remote-request-diagnostic.log"))
        val requestId = "12345678-1234-1234-1234-123456789abc"
        val secret = "request-diagnostic-secret-should-not-leak"
        val frame = JSONObject()
            .put("event", "diagnostic")
            .put("version", 1)
            .put("operation", "request")
            .put("requestId", requestId)
            .put("mode", JSONObject.NULL)
            .put("type", "HelperError")
            .put("message", "Request mode is unsupported token=$secret")
            .put(
                "stack",
                JSONArray().put(
                    JSONObject()
                        .put("file", "ozero-net-helper")
                        .put("line", 4718)
                        .put("function", "validate_session_start_payload"),
                ),
            )

        val remoteFailure = requireNotNull(parseLinuxHelperDiagnosticFrame(frame.toString()))
        DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", "Remote helper failure", remoteFailure)
        val log = store.readRecent().joinToString("\n")

        assertTrue(
            log.contains(
                "Remote helper request requestId=$requestId failed: " +
                    "HelperError: Request mode is unsupported token=<redacted>",
            ),
        )
        assertTrue(log.contains("ozero.helper.validate_session_start_payload(ozero-net-helper:4718)"))
        assertFalse(log.contains(secret))
    }

    @Test
    fun `remote diagnostic parser rejects malformed and oversized frames`() {
        assertEquals(null, parseLinuxHelperDiagnosticFrame("{not-json"))
        assertEquals(null, parseLinuxHelperDiagnosticFrame("{" + "x".repeat(8_200) + "}"))
        val excessiveStack = JSONArray()
        repeat(13) {
            excessiveStack.put(
                JSONObject()
                    .put("file", "ozero-net-helper")
                    .put("line", 1)
                    .put("function", "validate_session_start_payload"),
            )
        }
        assertEquals(
            null,
            parseLinuxHelperDiagnosticFrame(
                JSONObject()
                    .put("event", "diagnostic")
                    .put("version", 1)
                    .put("operation", "request")
                    .put("requestId", "12345678-1234-1234-1234-123456789abc")
                    .put("mode", JSONObject.NULL)
                    .put("type", "HelperError")
                    .put("message", "Request mode is unsupported")
                    .put("stack", excessiveStack)
                    .toString(),
            ),
        )
        assertEquals(
            null,
            parseLinuxHelperDiagnosticFrame(
                JSONObject()
                    .put("event", "diagnostic")
                    .put("version", 1)
                    .put("operation", "request")
                    .put("requestId", "invalid")
                    .put("mode", "invalid")
                    .put("type", "ValueError")
                    .put("message", "bad")
                    .put("stack", JSONArray())
                    .put("payload", "must be rejected")
                    .toString(),
            ),
        )
    }

    @Test
    fun `diagnostic stream read failures retain sanitized cause and stack`() {
        val store = DesktopLogStore(tempDir.resolve("diagnostic-stream-failure.log"))
        val streamFailure = IOException("stderr pipe failed password=diagnostic-secret")

        drainLinuxHelperDiagnostics(
            input = object : InputStream() {
                override fun read(): Int = throw streamFailure
            },
            recordFailure = { message, failure ->
                DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
            },
        )

        val log = store.readRecent().joinToString("\n")
        assertTrue(log.contains("Linux helper diagnostic stream failed"))
        assertTrue(log.contains("caused by: java.io.IOException: stderr pipe failed password=<redacted>"))
        assertTrue(log.contains("LinuxHelperSessionBrokerTest"))
        assertFalse(log.contains("diagnostic-secret"))
    }

    @Test
    fun `engine log frames reach the log store with bounded sanitized severity`() {
        val store = DesktopLogStore(tempDir.resolve("engine-log.log"))
        val frame = JSONObject()
            .put("event", "engine_log")
            .put("version", 1)
            .put("level", "WARN")
            .put("component", "sing-box")
            .put("message", "outbound failed token=engine-secret")
            .toString()
        val events = mutableListOf<String>()

        drainLinuxHelperDiagnostics(
            ByteArrayInputStream(frame.toByteArray() + byteArrayOf('\n'.code.toByte())),
            { _, _ -> throw AssertionError("An engine log must not be handled as a broker failure") },
        ) { level, component, message ->
            events += "$level [$component] $message"
            store.append(level, component, message)
        }

        assertEquals(listOf("WARN [sing-box] outbound failed token=<redacted>"), events)
        val savedLog = store.readRecent().single()
        assertTrue(savedLog.contains(" WARN [sing-box] outbound failed token=<redacted>"))
        assertFalse(savedLog.contains("engine-secret"))
    }

    @Test
    fun `shutdown timeout leaves helper alive instead of killing before cleanup`() {
        val process = FakeBrokerProcess(stayAliveOnClose = true)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 10,
        )
        client.start(uuid(), JSONObject().put("mode", "hev"))

        assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
        assertEquals(0, process.destroyCalls.get())
        process.destroy()
    }

    @Test
    fun `unclean helper shutdown preserves active lease for replacement broker recovery`() {
        val leaseId = uuid()
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val process = FakeBrokerProcess(shutdownExitCode = 1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            onBrokerFailure = registry::brokerFailed,
        )
        val replacementProcess = FakeBrokerProcess(stopFailureCount = 1)
        val replacement = newClient(replacementProcess)

        try {
            client.start(leaseId, JSONObject().put("mode", "hev"))
            registry.track(leaseId)

            assertThrows(LinuxHelperBrokerException::class.java) { client.close() }

            assertEquals(listOf(leaseId), registry.orphanedInCleanupOrder())
            assertEquals(0, process.destroyCalls.get())

            assertThrows(LinuxHelperBrokerException::class.java) {
                registry.recoverOrphaned { replacement.stopOrphanedLease(it) }
            }
            assertEquals(listOf(leaseId), registry.orphanedInCleanupOrder())

            registry.recoverOrphaned { replacement.stopOrphanedLease(it) }

            val recoveryRequests = replacementProcess.requestBytes.toByteArray().toString(Charsets.UTF_8)
                .lineSequence()
                .filter { it.isNotBlank() }
                .map(::JSONObject)
                .toList()
            assertEquals(listOf("stop", "stop"), recoveryRequests.map { it.getString("operation") })
            assertEquals(listOf(leaseId, leaseId), recoveryRequests.map { it.getString("leaseId") })
            assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
        } finally {
            runCatching { client.close() }
            replacement.close()
        }
    }

    @Test
    fun `broker EOF fails a pending start instead of leaving it usable`() {
        val process = FakeBrokerProcess(ignoreStarts = true)
        val client = newClient(process)
        val failure = AtomicReference<Throwable?>()
        val start = Thread {
            runCatching { client.start(uuid(), JSONObject().put("mode", "hev"), 10_000) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(process.requestSeen.await(2, TimeUnit.SECONDS))
            process.closeStdout()
            start.join(2_000)
            assertFalse(start.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
        } finally {
            client.close()
        }
    }

    @Test
    fun `blocked broker write is bounded and does not hold the state lock`() {
        val process = FakeBrokerProcess().apply { blockRequestWritesWithFullPipe() }
        val failed = CountDownLatch(1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            defaultRequestTimeoutMillis = 200,
            shutdownTimeoutMillis = 100,
            onBrokerFailure = { failed.countDown() },
        )
        val failure = AtomicReference<Throwable?>()
        val start = Thread {
            runCatching { client.start(uuid(), JSONObject().put("mode", "hev"), 200) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }
        val cancelled = AtomicReference<Boolean>()
        val cancellationFinished = CountDownLatch(1)
        var cancellation: Thread? = null

        try {
            assertTrue(process.writeEntered.await(2, TimeUnit.SECONDS))
            cancellation = Thread {
                cancelled.set(client.cancelPendingStartsAsync(setOf("hev"), 200))
                cancellationFinished.countDown()
            }.apply {
                isDaemon = true
                start()
            }
            assertTrue(cancellationFinished.await(1, TimeUnit.SECONDS))
            assertEquals(true, cancelled.get())
            assertTrue(failed.await(2, TimeUnit.SECONDS))
            start.join(2_000)
            assertFalse(start.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
            val startFailure = failure.get() as LinuxHelperBrokerException
            assertTrue(startFailure.message.orEmpty().contains("request write timed out"))
            assertTrue(process.waitFor(1, TimeUnit.SECONDS))
            assertEquals(0, process.destroyCalls.get())
        } finally {
            process.destroy()
            start.join(1_000)
            cancellation?.join(1_000)
            runCatching { client.close() }
        }
    }

    @Test
    fun `closed helper stdin fails request and terminates broker`() {
        val process = FakeBrokerProcess()
        val failed = CountDownLatch(1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            defaultRequestTimeoutMillis = 1_000,
            shutdownTimeoutMillis = 100,
            onBrokerFailure = { failed.countDown() },
        )
        process.closeStdin()

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), JSONObject().put("mode", "hev"), 1_000)
            }
            assertTrue(failure.message.orEmpty().contains("Could not write"))
            assertTrue(failed.await(1, TimeUnit.SECONDS))
            assertTrue(process.waitFor(1, TimeUnit.SECONDS))
            assertEquals(0, process.destroyCalls.get())
        } finally {
            process.destroy()
            runCatching { client.close() }
        }
    }

    @Test
    fun `stop during pending start sends a concurrent lease cancellation`() {
        val process = FakeBrokerProcess(ignoreStarts = true)
        val client = newClient(process)
        val leaseId = uuid()
        val failure = AtomicReference<Throwable?>()
        val startFailure = Thread {
            runCatching { client.start(leaseId, JSONObject().put("mode", "hev"), 10_000) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(process.requestSeen.await(2, TimeUnit.SECONDS))
            val cancellationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var cancelled = false
            while (!cancelled && System.nanoTime() < cancellationDeadline) {
                cancelled = client.cancelPendingStarts(setOf("hev"), 2_000)
                if (!cancelled) Thread.yield()
            }
            assertTrue(cancelled)
            startFailure.join(2_000)
            assertFalse(startFailure.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
            assertEquals(2, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `synchronous cancellation terminates a broker still waiting for readiness`() {
        assertPendingReadinessStartCanBeCancelled { client, mode ->
            client.cancelPendingStarts(setOf(mode), 2_000)
        }
    }

    @Test
    fun `asynchronous cancellation terminates a broker still waiting for readiness`() {
        assertPendingReadinessStartCanBeCancelled { client, mode ->
            client.cancelPendingStartsAsync(setOf(mode), 2_000)
        }
    }

    private fun assertPendingReadinessStartCanBeCancelled(cancel: (LinuxHelperSessionBrokerClient, String) -> Boolean) {
        val launches = AtomicInteger()
        val process = PendingReadinessProcess()
        val launched = CountDownLatch(1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                launched.countDown()
                process
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 5_000,
            defaultRequestTimeoutMillis = 5_000,
            shutdownTimeoutMillis = 100,
        )
        val leaseId = uuid()
        val mode = "warp"
        val failure = AtomicReference<Throwable?>()
        val start = Thread {
            runCatching { client.start(leaseId, JSONObject().put("mode", mode), 5_000) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(launched.await(2, TimeUnit.SECONDS))
            assertTrue(cancel(client, mode))
            start.join(1_000)

            assertFalse(start.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
            val brokerFailure = failure.get() as LinuxHelperBrokerException
            assertTrue(brokerFailure.helperDidNotRun)
            assertTrue(brokerFailure.discardBroker)
            assertEquals(1, process.destroyCalls.get())
            assertEquals(0, process.exitValue())
            assertTrue(process.requestBytes.toByteArray().isEmpty())

            client.stop(leaseId)
            client.stop(leaseId)
            assertEquals(1, launches.get())
            assertTrue(process.requestBytes.toByteArray().isEmpty())
        } finally {
            process.destroy()
            start.join(1_000)
            runCatching { client.close() }
        }
    }

    private fun newClient(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
    )

    private fun uuid(): String = UUID.randomUUID().toString()

    private class ClosedBeforeReadyProcess(private val exitCode: Int) : Process() {
        override fun getOutputStream() = java.io.ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitCode
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = exitCode
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
    }

    private class PendingReadinessProcess : Process() {
        private val exited = CountDownLatch(1)
        private val clientInput = object : InputStream() {
            override fun read(): Int {
                try {
                    exited.await()
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Fake helper input was interrupted", interrupted)
                }
                return -1
            }
        }
        val destroyCalls = AtomicInteger()
        val requestBytes = java.io.ByteArrayOutputStream()
        private var resultCode = 0

        override fun getOutputStream() = requestBytes
        override fun getInputStream() = clientInput
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            exited.await()
            return resultCode
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exited.await(timeout, unit)
        override fun exitValue(): Int = if (exited.count == 0L) resultCode else throw IllegalThreadStateException()

        override fun destroy() {
            destroyCalls.incrementAndGet()
            resultCode = 0
            exited.countDown()
        }

        override fun destroyForcibly(): Process = apply { destroy() }
    }

    internal class FakeBrokerProcess(
        private val ignoreStarts: Boolean = false,
        private val stayAliveOnClose: Boolean = false,
        private val shutdownExitCode: Int = 0,
        private val startError: String? = null,
        private val startErrorCode: String? = null,
        stopFailureCount: Int = 0,
        stopTimeoutCount: Int = 0,
        private val startErrorParams: JSONObject = JSONObject(),
        private val authorizationDelayMillis: Long = 0,
        private val sendReady: Boolean = true,
        private val startResultOverride: JSONObject? = null,
        /** The authorization event the fake helper sends first; null models a helper that never authorizes. */
        private val authorizationEvent: JSONObject? =
            JSONObject().put("event", "authorized").put("version", 1).put("uid", 1000),
        private val readyEventOverride: JSONObject? = null,
        private val responseOverride: ((JSONObject) -> JSONObject)? = null,
        private val awaitExitBeforeFlush: Boolean = false,
    ) : Process() {
        private val clientOutput = PipedInputStream()
        private val serverOutput = PipedOutputStream(clientOutput)
        private val serverFrames = LinkedBlockingQueue<Any>()
        private val serverOutputEnd = Any()
        private val serverOutputClosed = AtomicBoolean(false)
        private val serverWriter = Thread({
            try {
                while (true) {
                    val frame = serverFrames.take()
                    if (frame === serverOutputEnd) break
                    synchronized(serverOutput) {
                        serverOutput.write((frame as String).toByteArray(Charsets.UTF_8))
                        serverOutput.flush()
                    }
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                runCatching { serverOutput.close() }
            }
        }, "fake-linux-helper-output")
        private val serverInput = PipedInputStream()
        private val clientInput = PipedOutputStream(serverInput)
        private val requestFrames = LinkedBlockingQueue<Any>()
        private val requestOutputEnd = Any()
        private val requestOutputClosed = AtomicBoolean(false)
        private val requestWriter = Thread({
            try {
                while (true) {
                    val frame = requestFrames.take()
                    if (frame === requestOutputEnd) break
                    clientInput.write(frame as Int)
                    if (frame == '\n'.code) clientInput.flush()
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                runCatching { clientInput.close() }
            }
        }, "fake-linux-helper-request-writer")
        private val blockedPipeInput = PipedInputStream(1_024)
        private val blockedPipeOutput = PipedOutputStream(blockedPipeInput)
        private val releaseBlockedPipeReader = CountDownLatch(1)
        private var blockRequestWrites = false
        private val holdNextRequestWrite = AtomicBoolean(false)
        private val heldWriteRelease = CountDownLatch(1)
        val heldWriteEntered = CountDownLatch(1)
        private val exited = CountDownLatch(1)
        private val exitFuture = CompletableFuture<Process>()
        private val stopFailuresRemaining = AtomicInteger(stopFailureCount)
        private val stopTimeoutsRemaining = AtomicInteger(stopTimeoutCount)
        private val processedRequests = Semaphore(0)
        val requestBytes = java.io.ByteArrayOutputStream()
        private val requestOutput = object : OutputStream() {
            override fun write(value: Int) {
                if (holdNextRequestWrite.compareAndSet(true, false)) {
                    heldWriteEntered.countDown()
                    heldWriteRelease.await()
                }
                if (blockRequestWrites) {
                    writeEntered.countDown()
                    blockedPipeOutput.write(value)
                    return
                }
                if (requestOutputClosed.get()) throw IOException("Fake helper stdin is closed")
                requestFrames.offer(value)
            }

            override fun flush() {
                if (awaitExitBeforeFlush) check(exited.await(5, TimeUnit.SECONDS))
                if (requestOutputClosed.get()) throw IOException("Fake helper stdin is closed")
            }

            override fun close() {
                closeStdin()
                closeStdout()
                if (!stayAliveOnClose) signalExit()
            }
        }
        private var pendingStart: JSONObject? = null
        val requestSeen = CountDownLatch(1)
        val writeEntered = CountDownLatch(1)
        val requestCount = AtomicInteger()
        val destroyCalls = AtomicInteger()
        val destroyed = CountDownLatch(1)

        init {
            serverWriter.isDaemon = true
            serverWriter.start()
            requestWriter.isDaemon = true
            requestWriter.start()
            Thread({
                serverInput.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        synchronized(requestBytes) {
                            requestBytes.write(line.toByteArray(Charsets.UTF_8))
                            requestBytes.write('\n'.code)
                        }
                        onRequest(line)
                    }
                }
            }, "fake-linux-helper-input").apply {
                isDaemon = true
                start()
            }
            val sendStartupEvents = {
                if (authorizationDelayMillis > 0) Thread.sleep(authorizationDelayMillis)
                authorizationEvent?.let(::send)
                if (sendReady) {
                    send(
                        readyEventOverride ?: JSONObject().put("event", "ready").put("version", 1).put("uid", 1000),
                    )
                }
            }
            if (authorizationDelayMillis > 0) {
                Thread({
                    sendStartupEvents()
                    try {
                        exited.await()
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }, "fake-linux-helper-startup").apply {
                    isDaemon = true
                    start()
                }
            } else {
                sendStartupEvents()
            }
        }

        override fun getOutputStream() = requestOutput

        override fun getInputStream() = clientOutput
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))

        private fun onRequest(line: String) {
            requestCount.incrementAndGet()
            processedRequests.release()
            requestSeen.countDown()
            val request = JSONObject(line)
            responseOverride?.let { responseFactory ->
                send(responseFactory(request))
                return
            }
            if (request.optString("operation") == "start" && startError != null) {
                val response = JSONObject()
                    .put("requestId", request.getString("requestId"))
                    .put("ok", false)
                    .put("error", startError)
                startErrorCode?.let { code ->
                    response.put("error_code", code).put("error_params", startErrorParams)
                }
                send(response)
                return
            }
            if (request.optString("operation") == "stop" &&
                stopTimeoutsRemaining.getAndUpdate {
                    it.coerceAtLeast(0) - 1
                } > 0
            ) {
                return
            }
            if (request.optString("operation") == "stop" &&
                stopFailuresRemaining.getAndUpdate {
                    it.coerceAtLeast(0) - 1
                } > 0
            ) {
                send(
                    JSONObject()
                        .put("requestId", request.getString("requestId"))
                        .put("ok", false)
                        .put("error", "Stop failed"),
                )
                return
            }
            if (request.getString("operation") == "start" && ignoreStarts) {
                pendingStart = request
                return
            }
            if (request.getString("operation") == "stop" && pendingStart != null) {
                val start = pendingStart!!
                send(
                    JSONObject()
                        .put("requestId", start.getString("requestId"))
                        .put("ok", false)
                        .put("error", "Start cancelled"),
                )
                pendingStart = null
            }
            val result = if (request.optString("operation") == "start" && startResultOverride != null) {
                JSONObject(startResultOverride.toString())
            } else {
                when (request.optJSONObject("payload")?.optString("mode")) {
                    "hev", "warp" -> JSONObject().put("ready", "READY")
                    "byedpi" -> JSONObject().put("ready", "READY 42").put("pid", 42)
                    "warp-full-egress" ->
                        JSONObject().put("ready", "READY").put("port", 12345).put("token", "A".repeat(43))
                    else -> JSONObject()
                }
            }
            send(
                JSONObject()
                    .put("requestId", request.getString("requestId"))
                    .put("ok", true)
                    .put("result", if (request.getString("operation") == "stop") JSONObject() else result),
            )
        }

        fun send(frame: JSONObject) {
            if (!serverOutputClosed.get()) serverFrames.offer(frame.toString() + "\n")
        }

        fun signalExitBeforeStdoutEof() = signalExit()

        private fun signalExit() {
            exited.countDown()
            exitFuture.complete(this)
        }

        override fun onExit(): CompletableFuture<Process> = exitFuture.copy()

        fun closeStdout() {
            if (serverOutputClosed.compareAndSet(false, true)) serverFrames.offer(serverOutputEnd)
        }

        fun closeStdin() {
            if (requestOutputClosed.compareAndSet(false, true)) requestFrames.offer(requestOutputEnd)
        }

        fun blockRequestWritesWithFullPipe() {
            val initialReadCompleted = CountDownLatch(1)
            blockedPipeOutput.write(0)
            Thread {
                check(blockedPipeInput.read() == 0)
                initialReadCompleted.countDown()
                releaseBlockedPipeReader.await()
            }.apply {
                isDaemon = true
                start()
            }
            check(initialReadCompleted.await(1, TimeUnit.SECONDS))
            blockedPipeOutput.write(ByteArray(1_024))
            check(blockedPipeInput.available() == 1_024)
            blockRequestWrites = true
        }

        fun holdNextWrite() {
            check(holdNextRequestWrite.compareAndSet(false, true))
        }

        fun releaseHeldWrite() = heldWriteRelease.countDown()

        fun awaitRequestCount(expectedCount: Int, timeoutMillis: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (requestCount.get() < expectedCount) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) return false
                try {
                    if (!processedRequests.tryAcquire(remainingNanos, TimeUnit.NANOSECONDS)) return false
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return true
        }

        override fun waitFor(): Int {
            exited.await()
            return shutdownExitCode
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exited.await(timeout, unit)
        override fun exitValue(): Int =
            if (exited.count == 0L) shutdownExitCode else throw IllegalThreadStateException()

        override fun destroy() {
            destroyCalls.incrementAndGet()
            destroyed.countDown()
            releaseBlockedPipeReader.countDown()
            runCatching { blockedPipeInput.close() }
            runCatching { blockedPipeOutput.close() }
            closeStdout()
            closeStdin()
            signalExit()
        }

        override fun destroyForcibly(): Process = apply { destroy() }
    }
}
