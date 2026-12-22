package ru.ozero.enginesingbox

import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import kotlin.test.assertEquals

class SingboxLocalBridgeContractTest {
    @Test
    fun `invalid upstream or missing policy cannot bind a bridge`() = runTest {
        val context = mockk<Context>(relaxed = true)
        val engine = SingboxEngine(context, mockk(), mockk(), mockk())
        val config = EngineConfig.Singbox(
            beanBlob = byteArrayOf(),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
            localSocksBridge = true,
            routingConfigJson = "policy",
        )
        assertEquals(
            StartResult.Failure("local SOCKS bridge requires an upstream"),
            engine.start(config, Upstream.None),
        )
        val invalid = StartResult.Failure("invalid local SOCKS bridge")
        assertEquals(invalid, engine.start(config, Upstream.Socks5("192.0.2.1", 1080)))
        assertEquals(invalid, engine.start(config, Upstream.Socks5("127.0.0.1", 0)))
        assertEquals(invalid, engine.start(config, Upstream.Socks5("127.0.0.1", 65536)))
        assertEquals(invalid, engine.start(config.copy(routingConfigJson = null), Upstream.Socks5("127.0.0.1", 1080)))
        engine.stop()
        verify(exactly = 0) { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) }
    }

    @Test
    fun `unavailable routing adapter prevents bridge binding in both modes`() = runTest {
        val context = mockk<Context>(relaxed = true)
        val engine = SingboxEngine(context, mockk(), mockk(), mockk())
        val config = EngineConfig.Singbox(
            beanBlob = byteArrayOf(),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
            localSocksBridge = true,
            routingConfigJson = "policy",
        )
        for (proxy in listOf(false, true)) {
            assertEquals(
                StartResult.Failure("routing policy unavailable"),
                engine.start(config.copy(proxyMode = proxy), Upstream.Socks5("127.0.0.1", 1080)),
            )
        }
        engine.stop()
        verify(exactly = 0) { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) }
    }
}
