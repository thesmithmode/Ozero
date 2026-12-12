package ru.ozero.enginemasterdns

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream

class MasterDnsEngineReadinessFallbackTest {

    @Test
    fun `invalid readiness overrides fall back to safe defaults`() = runTest {
        val service = CapturingService()
        val engine = MasterDnsEngine(
            serviceFactory = { service },
            portAllocator = object : MasterDnsPortAllocator() {
                override fun allocate(desired: Int): Int = desired
            },
        )
        val config = EngineConfig.MasterDns(
            configToml = """
                # Comments and malformed assignments do not override defaults.
                OZERO_READINESS_HOST = "   "
                OZERO_READINESS_PORT = not-a-port
                OZERO_READINESS_TIMEOUT_MS = 0
                OZERO_READINESS_POLL_INTERVAL_MS = -50
                OZERO_READINESS_CONNECT_TIMEOUT_MS = 0
            """.trimIndent(),
            resolvers = listOf("8.8.8.8"),
            socksPort = 18000,
        )

        val result = engine.start(config, Upstream.None)

        assertEquals(StartResult.Success(18000), result)
        assertEquals(MasterDnsRuntimeConfig.DEFAULT_READINESS_HOST, service.runtime?.readinessHost)
        assertEquals(MasterDnsRuntimeConfig.DEFAULT_READINESS_PORT, service.runtime?.readinessPort)
        assertEquals(MasterDnsRuntimeConfig.DEFAULT_READINESS_TIMEOUT_MS, service.runtime?.readinessTimeoutMs)
        assertEquals(
            MasterDnsRuntimeConfig.DEFAULT_READINESS_POLL_INTERVAL_MS,
            service.runtime?.readinessPollIntervalMs,
        )
        assertEquals(
            MasterDnsRuntimeConfig.DEFAULT_READINESS_CONNECT_TIMEOUT_MS,
            service.runtime?.readinessConnectTimeoutMs,
        )
    }

    @Test
    fun `valid boundary ports survive parsing and invalid numeric overrides are ignored`() = runTest {
        for (port in listOf(0, 1, 65535, 65536)) {
            val service = CapturingService()
            val engine = MasterDnsEngine(
                serviceFactory = { service },
                portAllocator = object : MasterDnsPortAllocator() {
                    override fun allocate(desired: Int) = desired
                },
            )
            val config = EngineConfig.MasterDns(
                configToml = "OZERO_READINESS_PORT = $port\nOZERO_READINESS_TIMEOUT_MS = invalid",
                resolvers = listOf("192.0.2.1"),
                socksPort = 18000,
            )
            assertEquals(StartResult.Success(18000), engine.start(config, Upstream.None))
            val expected = if (port == 1 || port == 65535) port else MasterDnsRuntimeConfig.DEFAULT_READINESS_PORT
            assertEquals(expected, service.runtime?.readinessPort)
            assertEquals(MasterDnsRuntimeConfig.DEFAULT_READINESS_TIMEOUT_MS, service.runtime?.readinessTimeoutMs)
            engine.stop()
        }
    }

    private class CapturingService : MasterDnsClientServiceContract {
        private val mutableState = MutableStateFlow<MasterDnsClientState>(MasterDnsClientState.Idle)
        override val state: StateFlow<MasterDnsClientState> = mutableState
        var runtime: MasterDnsRuntimeConfig? = null

        override fun start(runtime: MasterDnsRuntimeConfig) {
            this.runtime = runtime
            mutableState.value = MasterDnsClientState.Running(runtime.socksPort)
        }

        override fun stop() = Unit
    }
}
