package ru.ozero.desktop.engines.singbox

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import ru.ozero.desktop.DesktopEngineSessionVerifier
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.desktop.vpn.core.DesktopInternetVerifier
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

/** Only the local SOCKS child rewrites the trap port to the HTTP receiver. */
internal class LocalPolicyTraffic(private val executable: Path, private val directory: Path) : AutoCloseable {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val trap = ServerSocket(0, 8, loopback)
    private val server = MockWebServer().apply { start(loopback, 0) }
    private val targets = mutableListOf<PolicyTunTargetProxy>()
    private lateinit var child: Process
    val upstreamHosts = listOf("192.0.2.100")

    fun rejectInvalidStart() {
        val port = availableSingboxTestPort()
        SingboxDesktopProxyEngine(executable, directory.resolve("invalid"), port).use { engine ->
            val invalid = config(port, trap.localPort, server.port).replace("\"direct\"", "\"invalid-outbound\"")
            val failure = assertThrows(IllegalStateException::class.java) { engine.start(invalid) }
            assertTrue(failure.message.orEmpty().contains("sing-box config rejected (exit"))
        }
    }

    fun startAndVerify(
        runtime: DesktopPolicyRuntime,
        id: String,
        protection: ProtectedAutoStart?,
    ): DesktopPolicyRuntime.PolicySession {
        val port = availableSingboxTestPort(*targets.map { it.port }.toIntArray())
        val index = targets.size + 1
        val engine = SingboxDesktopProxyEngine(
            executable, directory.resolve("client-$index"), port,
            processStarter = { builder ->
                startParentBoundProcess(builder).also { if ("run" in builder.command()) child = it }
            },
        )
        // TEST-NET is metadata for the fake route lease only. The child accepts loopback destinations only.
        val policyId = checkNotNull(DesktopEngineSessionVerifier.policyEngineIdForAttempt(id))
        val target = PolicyTunTargetProxy.startOwned(
            engine, config(port, trap.localPort, server.port), upstreamHosts, policyId,
        )
        targets += target
        assertTrue(child.isAlive)
        val outcome = runtime.startTargets(listOf(target), false, ipv6Enabled = false, autoStart = protection)
        assertEquals(StartOutcome.Started, outcome.get(10, TimeUnit.SECONDS))
        val session = checkNotNull(runtime.currentPolicySession)
        assertEquals(policyId, session.engineId)
        val result = verify(target, session, index)
        assertTrue(runtime.markVerified(session, result))
        assertEquals(State.VERIFIED, runtime.snapshot().state)
        return session
    }

    private fun proxy(target: PolicyTunTargetProxy) = Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, target.port))

    private fun verify(
        target: PolicyTunTargetProxy,
        session: DesktopPolicyRuntime.PolicySession,
        index: Int,
    ): LinuxPolicyProbeResult {
        val ip = "192.0.2.$index"
        val path = "/verify-$index"
        server.enqueue(MockResponse().setBody("""{"ip":"$ip"}""").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        val client = OkHttpClient.Builder().proxy(proxy(target)).retryOnConnectionFailure(false)
            .followRedirects(false).callTimeout(5, TimeUnit.SECONDS).build()
        val destination = trap.localPort
        val verifier = DesktopInternetVerifier(client, listOf("http://127.0.0.1:$destination$path"))
        val result = runBlocking { verifier.verify(session.policy, session.engineId) }
        assertEquals(path, server.takeRequest(5, TimeUnit.SECONDS)?.path)
        assertEquals(LinuxPolicyProbeResult.Verified(DesktopIpInfo(ip, null, null, null)), result)
        return result
    }

    fun interruptRequest() {
        val target = targets.single()
        val exit = checkNotNull(target.exitSignal()).toCompletableFuture()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        Socket(proxy(target)).use { socket ->
            socket.soTimeout = 5_000
            socket.connect(InetSocketAddress(loopback, trap.localPort), 5_000)
            val request = "GET /inflight HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray())
            assertEquals("/inflight", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            assertTrue(child.isAlive)
            assertTrue(child.destroyForcibly().waitFor(5, TimeUnit.SECONDS))
            exit.get(5, TimeUnit.SECONDS)
            assertTrue(target.isExited())
            try {
                assertEquals(-1, socket.getInputStream().read())
            } catch (_: SocketException) {
                // A reset also terminates this established stream. A read timeout must fail.
            }
        }
    }

    fun assertNoDirectConnection() {
        trap.soTimeout = 250
        assertThrows(SocketTimeoutException::class.java) { trap.accept().use { } }
    }

    override fun close() {
        trap.use { server.use { targets.asReversed().forEach { it.close() } } }
    }

    private fun config(port: Int, destination: Int, receiver: Int) = """
        {
          "inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":$port}],
          "outbounds":[{"type":"direct","tag":"local"}],
          "route":{"rules":[
            {"ip_cidr":"127.0.0.1/32","port":$destination,
             "action":"route","outbound":"local","override_port":$receiver},
            {"action":"reject"}
          ]}
        }
    """.trimIndent()
}
