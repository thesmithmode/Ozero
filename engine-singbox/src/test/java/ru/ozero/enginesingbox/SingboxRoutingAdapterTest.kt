package ru.ozero.enginesingbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SingboxRoutingAdapterTest {
    private val config = EngineConfig.Singbox(
        beanBlob = byteArrayOf(),
        protocolType = SingboxEngine.PROTOCOL_VLESS,
        ipv6Enabled = true,
        routingConfigJson = "policy",
    )

    @Test
    fun `no policy leaves original configuration intact`() = runTest {
        val adapter = SingboxRoutingAdapter { _, _, _, _ -> error("unexpected invocation") }
        assertEquals("raw", adapter.applyPolicy("raw", config.copy(routingConfigJson = null)))
        assertEquals("raw", (null as SingboxRoutingAdapter?).applyPolicy("raw", config.copy(routingConfigJson = null)))
    }

    @Test
    fun `policy requires an adapter and forwards platform options`() = runTest {
        assertNull((null as SingboxRoutingAdapter?).applyPolicy("raw", config))
        val adapter = SingboxRoutingAdapter { json, policy, ipv6, proxy ->
            assertEquals("raw", json)
            assertEquals("policy", policy)
            assertEquals(true, ipv6)
            assertEquals(true, proxy)
            "compiled"
        }
        assertEquals("compiled", adapter.applyPolicy("raw", config, proxyMode = true))
    }

    @Test
    fun `policy failure blocks startup and cancellation propagates`() = runTest {
        val failing = SingboxRoutingAdapter { _, _, _, _ -> throw IllegalStateException("unavailable") }
        val cancelled = SingboxRoutingAdapter { _, _, _, _ -> throw CancellationException("cancelled") }
        assertNull(failing.applyPolicy("raw", config))
        assertFailsWith<CancellationException> { cancelled.applyPolicy("raw", config) }
    }
}
