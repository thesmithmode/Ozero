package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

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
            if (sendStartError(request) || handleStopFailure(request)) return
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

        private fun sendStartError(request: JSONObject): Boolean {
            if (request.optString("operation") != "start" || startError == null) return false
            val response = JSONObject()
                .put("requestId", request.getString("requestId"))
                .put("ok", false)
                .put("error", startError)
            startErrorCode?.let { code ->
                response.put("error_code", code).put("error_params", startErrorParams)
            }
            send(response)
            return true
        }

        private fun handleStopFailure(request: JSONObject): Boolean {
            if (request.optString("operation") != "stop") return false
            if (stopTimeoutsRemaining.getAndUpdate { it.coerceAtLeast(0) - 1 } > 0) return true
            if (stopFailuresRemaining.getAndUpdate { it.coerceAtLeast(0) - 1 } <= 0) return false
            send(
                JSONObject()
                    .put("requestId", request.getString("requestId"))
                    .put("ok", false)
                    .put("error", "Stop failed"),
            )
            return true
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
