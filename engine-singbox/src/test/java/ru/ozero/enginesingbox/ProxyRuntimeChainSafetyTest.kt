package ru.ozero.enginesingbox

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.singboxconfig.ConfigBuilder
import kotlin.test.assertEquals

class ProxyRuntimeChainSafetyTest {
    @Test
    fun `upstream rejects internal chain including missing profiles`() {
        val selected = EngineConfig.Singbox(beanBlob = byteArrayOf(1), protocolType = 1)
        val chains = listOf(
            selected.copy(chainBeanBlobs = listOf(byteArrayOf(2))),
            selected.copy(chainProfileIds = listOf(2L)),
            selected.copy(missingChainProfileIds = setOf(2L)),
        )
        for (config in chains) {
            assertEquals(
                ProxyConfigResult.Failure("chain unavailable"),
                buildProxyRuntimeConfig(config, 1080, ConfigBuilder.Upstream("127.0.0.1", 1081)),
            )
        }
    }
}
