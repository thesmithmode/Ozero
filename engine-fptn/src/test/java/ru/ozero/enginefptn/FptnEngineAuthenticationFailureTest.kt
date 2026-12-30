package ru.ozero.enginefptn

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import kotlin.test.assertEquals
import kotlin.test.assertIs

class FptnEngineAuthenticationFailureTest : FptnEngineTestFixture() {

    @org.junit.jupiter.api.Disabled("mockkStatic(System::class) can corrupt the Gradle test worker")
    @Test
    fun `start aborts auth loop when startup auth deadline has already passed`() = runTest {
        mockkStatic(System::class)
        try {
            var calls = 0
            every { System.currentTimeMillis() } answers {
                calls++
                when (calls) {
                    1 -> 0L
                    else -> 20_000L
                }
            }
            val result = FptnEngine(
                store,
                wsClient = FakeWebSocketClient(),
                httpsClient = FakeHttpsClient(
                    postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
                ),
            ).start(
                EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"),
                Upstream.None,
            )
            assertIs<StartResult.Failure>(result)
            assertEquals(FptnEngine.FPTN_AUTH_TIMEOUT, result.reason)
        } finally {
            unmockkStatic(System::class)
        }
    }

    @Test
    fun `start reports dns failure when resolve has no IPv4 address`() = runTest {
        val result = FptnEngine(
            store,
            wsClient = FakeWebSocketClient(),
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
        ).start(
            EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "::1")}"),
            Upstream.None,
        )

        assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_DNS_FAILED, result.reason)
    }

    @Test
    fun `attachTun fails when authenticated state has no resolved ip or access token`() = runTest {
        engine.setPrivate("_currentServer", server("S1"))

        val noIp = engine.attachTun(42)

        assertEquals("No resolved server IP", assertIs<TunAttachResult.Failure>(noIp).reason)
        engine.setPrivate("_currentServerIp", "127.0.0.1")

        val noToken = engine.attachTun(42)

        assertEquals("No access token", assertIs<TunAttachResult.Failure>(noToken).reason)
    }
}
