package ru.ozero.enginesingbox

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.BeanSupportError
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals
import kotlin.test.assertIs

class XhttpChainRejectionTest {
    @Test
    fun `unsupported xhttp wrapper rejects the complete chain before startup`() = runTest {
        val wrapper = VLESSBean().apply {
            serverAddress = "wrapper.example"
            serverPort = 443
            uuid = "00000000-0000-0000-0000-000000000001"
            type = "splithttp"
            security = "none"
        }
        val request = EngineConfig.Singbox(
            beanBlob = makeVlessBlob(),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
            chainBeanBlobs = listOf(makeVlessBlob("first.example"), KryoSerializer.serialize(wrapper)),
            chainProfileIds = listOf(10L, 11L),
        )
        val failure = assertIs<BuildConfigResult.Failure>(buildPendingConfig(request, 39000))
        assertEquals(11L, failure.inputFailures.single().profileId)
        assertEquals(BeanSupportError.CORE_UNSUPPORTED_XHTTP, failure.inputFailures.single().reason)
        assertIs<ProxyConfigResult.Failure>(buildProxyRuntimeConfig(request, 39000, null))
        val result = assertIs<StartResult.Failure>(buildEngine().start(request, Upstream.None))
        assertEquals("config failed: UNSUPPORTED_PROFILE", result.reason)
    }
}
