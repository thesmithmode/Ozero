package ru.ozero.enginewarp

import io.mockk.every
import io.mockk.mockk
import java.io.DataInputStream
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.VpnSocketProtector
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class EngineWarpSocksProbeBehaviorTest {
    @Test
    fun `successful proxy probe completes a no-auth SOCKS handshake`() = runTest {
        val server = ServerSocket(0)
        val serverFailure = AtomicReference<Throwable?>()
        val acceptedGreeting = AtomicReference<ByteArray?>()
        val worker = thread(isDaemon = true) {
            try {
                server.accept().use { socket ->
                    val greeting = ByteArray(3)
                    DataInputStream(socket.getInputStream()).readFully(greeting)
                    acceptedGreeting.set(greeting)
                    socket.getOutputStream().write(byteArrayOf(0x05, 0x00))
                    socket.getOutputStream().flush()
                }
            } catch (failure: Throwable) {
                serverFailure.set(failure)
            }
        }

        try {
            val bridge = FakeWarpSdkBridge(proxyResult = WarpSdkBridge.ProxyResult.Success)
            val store = mockk<WarpConfigSlotStore>()
            val slot = WarpConfigSlot(name = "probe", config = WARP_CONFIG, isActive = true)
            every { store.activeSlot() } returns flowOf(slot)
            val engine = EngineWarp(
                autoConfig = object : WarpAutoConfig {
                    override suspend fun register(onProgress: ((String) -> Unit)?): Result<RegisteredWarpConfig> =
                        error("active slot should avoid auto registration")
                },
                configStore = store,
                sdkBridge = bridge,
                uapiPathProvider = { "/tmp/uapi" },
                socketProtector = VpnSocketProtector { true },
                runtimeControl = WarpRuntimeControl(
                    pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                ),
            )

            val start = engine.start(EngineConfig.WarpProxy(server.localPort), Upstream.None)
            assertEquals(StartResult.Success(socksPort = server.localPort), start)
            assertEquals(1, bridge.startProxyCalls)

            assertIs<ProbeResult.Success>(engine.probe())
            worker.join(1_000)
            assertNull(serverFailure.get(), "local SOCKS probe server should finish without errors")
            assertEquals(listOf(0x05, 0x01, 0x00), acceptedGreeting.get()?.map { it.toInt() and 0xff })

            engine.stop()
            assertEquals(1, bridge.stopProxyCalls)
            assertIs<ProbeResult.Failure>(engine.probe())
        } finally {
            server.close()
            worker.join(1_000)
        }
    }

    private companion object {
        val WARP_CONFIG = WarpConfig(
            privateKey = "private",
            peerPublicKey = "peer-public",
            peerEndpoint = "162.159.192.1:2408",
            interfaceAddressV4 = "172.16.0.2/32",
            interfaceAddressV6 = "2606:4700::1/128",
        )
    }
}
