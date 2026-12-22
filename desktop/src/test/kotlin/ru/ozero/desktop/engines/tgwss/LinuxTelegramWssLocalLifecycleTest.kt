package ru.ozero.desktop.engines.tgwss

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.Dns
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxTelegramUnderlayRelay
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.linux.currentLinuxUid

/**
 * Exercises the production client, SOCKS and helper protocols against a local helper and peer.
 * The helper records requested route ownership. This does not install or verify OS routes,
 * perform a WARP handshake, or contact Telegram. The controlled peer uses local TLS.
 */
class LinuxTelegramWssLocalLifecycleTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val telegram = InetAddress.getByName("149.154.175.50")
    private val parentId = "12345678-1234-4234-8234-123456789abc"

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `owned WARP and physical underlay requests recover and release their leases`() {
        assumeTrue(currentLinuxUid() > 0)
        LocalHelper().use { helper ->
            exerciseOwnedCycles(helper)
        }
    }

    private fun exerciseOwnedCycles(helper: LocalHelper) {
        val process = FakeBrokerProcess(responseOverride = helper::brokerResponse)
        LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L }).use { broker ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(broker).use {
                val parentStops = AtomicInteger()
                val connection = connection(parentStops)
                connection.use {
                    repeat(2) { cycle -> verifyCycle(connection, helper, parentStops, cycle) }
                }
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `controlled TLS websocket uses owned routes and reconnects after both fail`() {
        assumeTrue(currentLinuxUid() > 0)
        LocalTelegramWssPeer().use { peer ->
            LocalHelper(peer.port).use { helper ->
                withControlledBroker(peer, helper)
            }
        }
    }

    private fun withControlledBroker(peer: LocalTelegramWssPeer, helper: LocalHelper) {
        val process = FakeBrokerProcess(responseOverride = helper::brokerResponse)
        LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L }).use { broker ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(broker).use {
                exerciseControlledWss(peer, helper)
            }
        }
    }

    private fun connection(parentStops: AtomicInteger) = DesktopWarpConnection(
        egressStartupOutcomeProvider = { _, _ ->
            val lease = LinuxHelperSessionLease(
                parentId, LinuxHelperReady("READY"), CompletableFuture(),
            ) { parentStops.incrementAndGet() }
            DesktopWarpConnection.StartupOutcome.Started(
                LinuxWarpSessionProvider.LinuxWarpSession(lease),
                "ozero-warp0",
                listOf("198.51.100.1"),
            )
        },
    )

    private fun exerciseControlledWss(peer: LocalTelegramWssPeer, helper: LocalHelper) {
        val parentStops = AtomicInteger()
        connection(parentStops).use { connection ->
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Local").get(5, TimeUnit.SECONDS),
            )
            val config = JSONObject(connection.createTelegramWssEngineConfig("{}"))
            LinuxTelegramUnderlayRelay().start().use { underlay ->
                val underlayLease = helper.currentLease("tgwss-underlay")
                val warpLease = helper.currentLease("tgwss-warp-egress")
                controlledProxy(peer, config, underlay).use { proxy ->
                    verifyControlledRoutes(proxy, peer, helper, underlayLease, warpLease)
                }
            }
            connection.closeEgressSession()
            assertFalse(connection.snapshot().sessionPresent)
            assertEquals(1, parentStops.get())
            helper.assertLeaseCycle()
        }
    }

    private fun verifyControlledRoutes(
        proxy: TelegramWssProxy,
        peer: LocalTelegramWssPeer,
        helper: LocalHelper,
        underlayLease: String,
        warpLease: String,
    ) {
        val port = proxy.start()
        helper.rejectWarp.set(true)
        exchangeWss(port, peer)
        helper.awaitRequest(underlayLease)

        helper.rejectUnderlay.set(true)
        helper.rejectWarp.set(false)
        exchangeWss(port, peer)
        helper.awaitRequest(warpLease)

        helper.rejectedUnderlay.clear()
        helper.rejectedWarp.clear()
        helper.rejectWarp.set(true)
        assertFailedWss(port)
        assertTrue(helper.rejectedUnderlay.poll(5, TimeUnit.SECONDS) != null)
        assertTrue(helper.rejectedWarp.poll(5, TimeUnit.SECONDS) != null)

        helper.rejectUnderlay.set(false)
        exchangeWss(port, peer)
        helper.awaitRequest(underlayLease)
        assertTrue(proxy.bytesOut >= 3 * TelegramInit.SIZE)
        assertTrue(proxy.bytesIn >= 3 * TelegramInit.SIZE)
        assertTrue(peer.requests.isNotEmpty())
        peer.requests.forEach { request ->
            assertEquals("/apiws", request.path)
            assertEquals("https://web.telegram.org", request.getHeader("Origin"))
            assertEquals("binary", request.getHeader("Sec-WebSocket-Protocol"))
        }
    }

    private fun controlledProxy(
        peer: LocalTelegramWssPeer,
        config: JSONObject,
        underlay: LinuxTelegramUnderlayRelay.Session,
    ): TelegramWssProxy {
        val clients = createTelegramWssTransportClients(
            warpPort = config.getInt("warpSocksPort"),
            warpUsername = config.getString("warpSocksUsername"),
            warpPassword = config.getString("warpSocksPassword"),
            dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    require(hostname.endsWith(".web.telegram.org"))
                    return listOf(telegram)
                }
            },
            protectSocket = { error("Unprotected socket") },
            directSocketFactory = underlay.socketFactory(),
        )
        val primary = clients.primary.newBuilder()
            .sslSocketFactory(peer.clientSocketFactory, peer.trustManager).build()
        val fallback = requireNotNull(clients.fallback).newBuilder()
            .sslSocketFactory(peer.clientSocketFactory, peer.trustManager).build()
        return TelegramWssProxy(primary, clients.warpRelay, fallbackWebSockets = fallback) {
            listOf(primary, fallback).forEach {
                it.dispatcher.cancelAll()
                it.connectionPool.evictAll()
                it.dispatcher.executorService.shutdownNow()
            }
        }
    }

    private fun exchangeWss(port: Int, peer: LocalTelegramWssPeer) {
        withTelegramClient(port) { socket, header ->
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val expectedInit = checkNotNull(TelegramInit.prepare(header, TelegramDestination(1, false)))
            assertArrayEquals(expectedInit, ByteArray(expectedInit.size).also(input::readFully))
            assertArrayEquals(expectedInit, checkNotNull(peer.messages.poll(5, TimeUnit.SECONDS)))

            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(header.copyOfRange(8, 40), "AES"),
                IvParameterSpec(header.copyOfRange(40, 56)),
            )
            cipher.update(header)
            val packet = cipher.update(byteArrayOf(1, 11, 22, 33, 44))
            output.write(packet)
            output.flush()
            assertArrayEquals(packet, ByteArray(packet.size).also(input::readFully))
            assertArrayEquals(packet, checkNotNull(peer.messages.poll(5, TimeUnit.SECONDS)))
        }
    }

    private fun assertFailedWss(port: Int) {
        withTelegramClient(port) { socket, _ ->
            assertEquals(-1, socket.getInputStream().read())
        }
    }

    private fun withTelegramClient(port: Int, block: (Socket, ByteArray) -> Unit) {
        Socket(loopback, port).use { socket ->
            socket.soTimeout = 15_000
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            output.write(byteArrayOf(5, 1, 0))
            assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also(input::readFully))
            output.write(byteArrayOf(5, 1, 0, 1) + telegram.address + byteArrayOf(1, 187.toByte()))
            assertArrayEquals(byteArrayOf(5, 0, 0, 1) + ByteArray(6), ByteArray(10).also(input::readFully))
            val header = telegramInit()
            output.write(header)
            output.flush()
            block(socket, header)
        }
    }

    private fun verifyCycle(
        connection: DesktopWarpConnection,
        helper: LocalHelper,
        parentStops: AtomicInteger,
        cycle: Int,
    ) {
        assertEquals(
            DesktopWarpConnection.StartupAttemptResult.Active,
            connection.connectEgressOnly(profile(), "Local").get(5, TimeUnit.SECONDS),
        )
        val config = JSONObject(connection.createTelegramWssEngineConfig("{}"))
        val socks = WarpSocksSocketFactory(
            config.getInt("warpSocksPort"),
            config.getString("warpSocksUsername"),
            config.getString("warpSocksPassword"),
        )
        val warpLease = helper.currentLease("tgwss-warp-egress")
        helper.failNextWarp.set(true)
        assertThrows(IOException::class.java) {
            socks.createSocket(telegram, 443).close()
        }
        helper.awaitRequest(warpLease)
        socks.createSocket(telegram, 443).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().write(0x42)
            assertEquals(0x43, socket.getInputStream().read())
        }
        helper.awaitRequest(warpLease)

        val engine = TelegramWssDesktopEngine(
            directSocketGuard = { error("Unprotected socket") },
            dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    require(hostname.endsWith(".web.telegram.org"))
                    return listOf(telegram)
                }
            },
        )
        engine.start(config.toString()).use { session ->
            val underlayLease = helper.currentLease("tgwss-underlay")
            assertRejectedCommand(session.host, session.port)
            exchangeTelegram(session.host, session.port, helper, underlayLease)
        }
        connection.closeEgressSession()
        assertFalse(connection.snapshot().sessionPresent)
        assertEquals(cycle + 1, parentStops.get())
        assertThrows(IllegalStateException::class.java) {
            connection.createTelegramWssEngineConfig("{}")
        }
        helper.assertLeaseCycle()
    }

    private fun exchangeTelegram(host: String, port: Int, helper: LocalHelper, lease: String) {
        Socket().use { client ->
            client.connect(InetSocketAddress(host, port), 5_000)
            client.soTimeout = 5_000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            output.write(byteArrayOf(5, 1, 0))
            output.flush()
            assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also(input::readFully))
            output.write(byteArrayOf(5, 1, 0, 1) + telegram.address + byteArrayOf(1, 187.toByte()))
            output.flush()
            assertArrayEquals(byteArrayOf(5, 0, 0, 1) + ByteArray(6), WarpSocksRelay.readResponse(input, 1))
            output.write(telegramInit())
            output.flush()
            helper.awaitRequest(lease)
        }
    }

    private fun assertRejectedCommand(host: String, port: Int) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 5_000)
            socket.soTimeout = 5_000
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            output.write(byteArrayOf(5, 1, 0))
            output.flush()
            assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also(input::readFully))
            output.write(byteArrayOf(5, 2, 0, 1, 127, 0, 0, 1, 0, 80))
            output.flush()
            assertArrayEquals(byteArrayOf(5, 7, 0, 1) + ByteArray(6), WarpSocksRelay.readResponse(input, 1))
        }
    }

    private fun telegramInit(): ByteArray {
        val header = ByteArray(TelegramInit.SIZE) { it.toByte() }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
        val stream = cipher.update(ByteArray(TelegramInit.SIZE))
        for (index in 56..59) header[index] = (stream[index].toInt() xor 0xef).toByte()
        header[60] = (stream[60].toInt() xor 1).toByte()
        header[61] = stream[61]
        return header
    }

    private fun profile(): DesktopWarpProfile {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
        check(parsed is DesktopWarpProfileResult.Parsed)
        return parsed.profile
    }

    private data class Route(val mode: String, val requests: LinkedBlockingQueue<Unit> = LinkedBlockingQueue())

    private inner class LocalHelper(private val tlsPeerPort: Int? = null) : AutoCloseable {
        private val helper = ServerSocket(0, 50, loopback)
        private val peer = ServerSocket(0, 50, loopback)
        private val sockets = ConcurrentHashMap.newKeySet<Socket>()
        private val workers = Executors.newCachedThreadPool { task ->
            Thread(task, "local-tgwss-fixture").apply { isDaemon = true }
        }
        private val tokens = ConcurrentHashMap<String, Route>()
        private val leases = ConcurrentHashMap<String, Route>()
        private val frames = LinkedBlockingQueue<JSONObject>()
        val failNextWarp = AtomicBoolean()
        val rejectUnderlay = AtomicBoolean()
        val rejectWarp = AtomicBoolean()
        val rejectedUnderlay = LinkedBlockingQueue<Unit>()
        val rejectedWarp = LinkedBlockingQueue<Unit>()

        init {
            accept(helper, ::serveHelper)
            accept(peer) { socket ->
                val marker = socket.getInputStream().read()
                if (marker == 0x42 || marker == 0x16) socket.getOutputStream().write(marker + 1)
            }
        }

        fun brokerResponse(request: JSONObject): JSONObject {
            val operation = request.getString("operation")
            frames.offer(JSONObject(request.toString()))
            val result = if (operation == "start") {
                val leaseId = request.getString("leaseId")
                val mode = request.getJSONObject("payload").getString("mode")
                val token = MessageDigest.getInstance("SHA-256")
                    .digest(leaseId.toByteArray(Charsets.US_ASCII))
                val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(token)
                val route = Route(mode)
                tokens[encoded] = route
                leases[leaseId] = route
                JSONObject().put("ready", "READY").put("port", helper.localPort).put("token", encoded)
            } else {
                JSONObject()
            }
            return JSONObject().put("requestId", request.getString("requestId"))
                .put("ok", true).put("result", result)
        }

        fun currentLease(mode: String): String = frames.last {
            it.optString("operation") == "start" && it.getJSONObject("payload").getString("mode") == mode
        }.getString("leaseId")

        fun awaitRequest(leaseId: String) {
            assertEquals(Unit, checkNotNull(leases[leaseId]).requests.poll(10, TimeUnit.SECONDS))
        }

        private fun accept(listener: ServerSocket, handler: (Socket) -> Unit) {
            workers.execute {
                while (!listener.isClosed) {
                    val socket = try {
                        listener.accept()
                    } catch (_: IOException) {
                        break
                    }
                    sockets.add(socket)
                    workers.execute {
                        try {
                            socket.use {
                                it.soTimeout = 5_000
                                handler(it)
                            }
                        } catch (_: IOException) {
                            // A cancelled WebSocket may close during the handshake.
                        } finally {
                            sockets.remove(socket)
                        }
                    }
                }
            }
        }

        private fun serveHelper(socket: Socket) {
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            check(ByteArray(3).also(input::readFully).contentEquals(byteArrayOf(5, 1, 2)))
            output.write(byteArrayOf(5, 2))
            check(input.readUnsignedByte() == 1)
            val username = ByteArray(input.readUnsignedByte()).also(input::readFully)
            check(String(username, Charsets.US_ASCII) == "ozero-tgwss")
            val credential = ByteArray(input.readUnsignedByte()).also(input::readFully)
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(credential)
            val route = checkNotNull(tokens[encoded])
            output.write(byteArrayOf(1, 0))
            check(ByteArray(4).also(input::readFully).contentEquals(byteArrayOf(5, 1, 0, 1)))
            check(ByteArray(4).also(input::readFully).contentEquals(telegram.address))
            check(input.readUnsignedShort() == 443)
            if (tlsPeerPort != null) {
                serveTlsRoute(socket, route, tlsPeerPort)
                return
            }
            if (route.mode == "tgwss-warp-egress" && failNextWarp.compareAndSet(true, false)) {
                route.requests.offer(Unit)
                output.write(byteArrayOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0))
                return
            }
            Socket().use { localPeer ->
                localPeer.connect(InetSocketAddress(loopback, peer.localPort), 5_000)
                localPeer.soTimeout = 5_000
                output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                val marker = input.read()
                if (marker < 0) return
                check(marker == 0x16 || (route.mode == "tgwss-warp-egress" && marker == 0x42))
                localPeer.getOutputStream().write(marker)
                val response = localPeer.getInputStream().read()
                check(response == marker + 1)
                route.requests.offer(Unit)
                if (marker == 0x42) output.write(response)
            }
        }

        private fun serveTlsRoute(socket: Socket, route: Route, peerPort: Int) {
            val isWarp = route.mode == "tgwss-warp-egress"
            val rejected = if (isWarp) rejectWarp.get() else rejectUnderlay.get()
            if (rejected) {
                (if (isWarp) rejectedWarp else rejectedUnderlay).offer(Unit)
                socket.getOutputStream().write(byteArrayOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0))
                return
            }
            Socket().use { localPeer ->
                localPeer.connect(InetSocketAddress(loopback, peerPort), 5_000)
                socket.soTimeout = 0
                route.requests.offer(Unit)
                socket.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                workers.execute {
                    try {
                        socket.getInputStream().copyTo(localPeer.getOutputStream())
                    } catch (_: IOException) {
                        Unit
                    } finally {
                        runCatching { localPeer.shutdownOutput() }
                    }
                }
                localPeer.getInputStream().copyTo(socket.getOutputStream())
            }
        }

        fun assertLeaseCycle() {
            val startWarp = checkNotNull(frames.poll(5, TimeUnit.SECONDS))
            val startUnderlay = checkNotNull(frames.poll(5, TimeUnit.SECONDS))
            val stopUnderlay = checkNotNull(frames.poll(5, TimeUnit.SECONDS))
            val stopWarp = checkNotNull(frames.poll(5, TimeUnit.SECONDS))
            val warpPayload = startWarp.getJSONObject("payload")
            val physicalPayload = startUnderlay.getJSONObject("payload")
            assertEquals("start", startWarp.getString("operation"))
            assertEquals("tgwss-warp-egress", warpPayload.getString("mode"))
            assertEquals(parentId, warpPayload.getString("parentLeaseId"))
            assertEquals("ozero-warp0", warpPayload.getString("interfaceName"))
            assertEquals(439, warpPayload.getInt("socketMark"))
            assertEquals("start", startUnderlay.getString("operation"))
            assertEquals("tgwss-underlay", physicalPayload.getString("mode"))
            assertEquals(438, physicalPayload.getInt("socketMark"))
            assertEquals("stop", stopUnderlay.getString("operation"))
            assertEquals(startUnderlay.getString("leaseId"), stopUnderlay.getString("leaseId"))
            assertEquals("stop", stopWarp.getString("operation"))
            assertEquals(startWarp.getString("leaseId"), stopWarp.getString("leaseId"))
            // The injected client bypasses the production broker's registry callback.
            LinuxHelperSessionBroker.stop(startUnderlay.getString("leaseId"))
            LinuxHelperSessionBroker.stop(startWarp.getString("leaseId"))
            assertTrue(frames.isEmpty())
        }

        override fun close() {
            helper.close()
            peer.close()
            sockets.forEach { runCatching { it.close() } }
            workers.shutdownNow()
        }
    }
}
