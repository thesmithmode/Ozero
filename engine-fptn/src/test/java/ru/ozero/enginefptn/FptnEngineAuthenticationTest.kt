package ru.ozero.enginefptn

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream

class FptnEngineAuthenticationTest : FptnEngineTestFixture() {

    @Test
    fun `start authenticates selected server and exposes exit node after success`() = runTest {
        val https = FakeHttpsClient(
            postResponses = ArrayDeque(
                listOf(FptnNativeResponse(200, """{"access_token":"access"}""", "")),
            ),
        )
        engine = FptnEngine(store, wsClient = FakeWebSocketClient(), httpsClient = https)

        val result = engine.start(
            EngineConfig.Fptn(
                token = "fptn:${validTokenB64(host = "127.0.0.1", countryCode = "de")}",
                autoSelect = true,
            ),
            Upstream.None,
        )

        assertIs<StartResult.Success>(result)
        assertEquals(listOf("127.0.0.1"), https.createdHosts)
        assertEquals(listOf(1L), https.destroyedHandles)
        val strategy = assertIs<ExitNodeStrategy.ProviderLabel>(engine.exitNodeStrategy(0))
        assertEquals("127.0.0.1", strategy.ip)
        assertEquals("DE", strategy.countryCode)
    }

    @Test
    fun `manual reconnect after rejection keeps saved server and clears previous exit node`() = runTest {
        val saved = FptnConfig(
            token = "fptn:${multiServerTokenB64()}",
            autoSelect = false,
            selectedServerName = "S2",
            sniDomain = "custom.example.org",
            resetServerOnDisconnect = false,
        )
        store.inject { saved }
        val success = FptnNativeResponse(200, """{"access_token":"access"}""", "")
        val https = FakeHttpsClient(
            postResponses = ArrayDeque(listOf(success, FptnNativeResponse(401, "", "unauthorized"), success)),
        )
        engine = FptnEngine(store, wsClient = FakeWebSocketClient(), httpsClient = https)

        suspend fun connect() = engine.start(requireNotNull(engine.buildManualConfig(null)), Upstream.None)

        assertIs<StartResult.Success>(connect())
        assertIs<ExitNodeStrategy.ProviderLabel>(engine.exitNodeStrategy(0))
        engine.stop()
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        assertEquals(FptnEngine.FPTN_TOKEN_REJECTED, assertIs<StartResult.Failure>(connect()).reason)
        assertIs<ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        assertEquals(saved, store.snapshot)

        assertIs<StartResult.Success>(connect())
        assertEquals("127.0.0.1", assertIs<ExitNodeStrategy.ProviderLabel>(engine.exitNodeStrategy(0)).ip)
        assertEquals(List(3) { "127.0.0.1" }, https.createdHosts)
        assertEquals(listOf(1L, 2L, 3L), https.destroyedHandles)
        engine.stop()
    }

    @Test
    fun `start returns token rejected on terminal auth response`() = runTest {
        engine = FptnEngine(
            store,
            wsClient = FakeWebSocketClient(),
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(401, "", "unauthorized"))),
            ),
        )

        val result = engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64()}"), Upstream.None)

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_TOKEN_REJECTED, failure.reason)
    }

    @Test
    fun `start maps missing access token to api error`() = runTest {
        engine = FptnEngine(
            store,
            wsClient = FakeWebSocketClient(),
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"ok":true}""", ""))),
            ),
        )

        val result = engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64()}"), Upstream.None)

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_API_ERROR, failure.reason)
    }

    @Test
    fun `start maps non success auth response to api error and destroys handle`() = runTest {
        val https = FakeHttpsClient(
            postResponses = ArrayDeque(listOf(FptnNativeResponse(500, "", "server error"))),
        )
        engine = FptnEngine(store, wsClient = FakeWebSocketClient(), httpsClient = https)

        val result = engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64()}"), Upstream.None)

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_API_ERROR, failure.reason)
        assertEquals(listOf(1L, 2L), https.destroyedHandles)
    }

    @Test
    fun `start maps native post exception and continues to next auto candidate`() = runTest {
        val https = FakeHttpsClient(
            postFailures = ArrayDeque(listOf(IllegalStateException("timed out"))),
            postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access-2"}""", ""))),
        )
        engine = FptnEngine(store, wsClient = FakeWebSocketClient(), httpsClient = https)

        val result = engine.start(EngineConfig.Fptn(token = "fptn:${multiServerTokenB64()}"), Upstream.None)

        assertIs<StartResult.Success>(result)
        assertEquals(setOf("203.0.113.1", "127.0.0.1"), https.createdHosts.toSet())
        assertEquals(2, https.createdHosts.size)
        assertTrue(waitUntil { https.destroyedHandles.size == 2 })
        assertEquals(setOf(1L, 2L), https.destroyedHandles.toSet())
        assertEquals(2, https.destroyedHandles.size)
    }

    @Test
    fun `start tries next auto candidate after non terminal auth failure`() = runTest {
        val https = FakeHttpsClient(
            postResponses = ArrayDeque(
                listOf(
                    FptnNativeResponse(608, "", "timeout"),
                    FptnNativeResponse(200, """{"access_token":"access-2"}""", ""),
                ),
            ),
        )
        engine = FptnEngine(store, wsClient = FakeWebSocketClient(), httpsClient = https)

        val result = engine.start(
            EngineConfig.Fptn(token = "fptn:${multiServerTokenB64()}"),
            Upstream.None,
        )

        assertIs<StartResult.Success>(result)
        assertEquals(setOf("203.0.113.1", "127.0.0.1"), https.createdHosts.toSet())
        assertEquals(2, https.createdHosts.size)
    }

    @Test
    fun `start reports all candidates failed when auto auth never succeeds`() = runTest {
        engine = FptnEngine(
            store,
            wsClient = FakeWebSocketClient(),
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(
                    listOf(
                        FptnNativeResponse(608, "", "timeout"),
                        FptnNativeResponse(500, "", "server error"),
                    ),
                ),
            ),
        )

        val result = engine.start(EngineConfig.Fptn(token = "fptn:${multiServerTokenB64()}"), Upstream.None)

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals("${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_API_ERROR}", failure.reason)
    }

    @Test
    fun `auto scan covers every server and retries mixed transient failures`() = runTest {
        val https = FakeHttpsClient(
            postResponses = ArrayDeque(
                (1..34).map { index ->
                    if (index % 2 == 0) {
                        FptnNativeResponse(608, "", "timeout")
                    } else {
                        FptnNativeResponse(600, "", "server error")
                    }
                },
            ),
        )
        engine = FptnEngine(store, wsClient = FakeWebSocketClient(), httpsClient = https)

        val result = engine.start(
            EngineConfig.Fptn(token = "fptn:${manyServerTokenB64(34)}", autoSelect = true),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals("${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_API_ERROR}", failure.reason)
        assertEquals(34 * FptnEngine.AUTO_AUTH_MAX_ATTEMPTS, https.createdHosts.size)
        assertEquals(
            (1..34).map { "203.0.113.$it" }.toSet(),
            https.createdHosts.toSet(),
        )
    }

    @Test
    fun `manual server retries only the selected server without auto fallback`() = runTest {
        val https = FakeHttpsClient(
            postResponses = ArrayDeque(
                List(FptnEngine.MANUAL_AUTH_MAX_ATTEMPTS) {
                    FptnNativeResponse(608, "", "timeout")
                },
            ),
        )
        engine = FptnEngine(store, wsClient = FakeWebSocketClient(), httpsClient = https)

        val result = engine.start(
            EngineConfig.Fptn(
                token = "fptn:${manyServerTokenB64(34)}",
                autoSelect = false,
                selectedServerName = "S34",
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_AUTH_TIMEOUT, failure.reason)
        assertEquals(
            List(FptnEngine.MANUAL_AUTH_MAX_ATTEMPTS) { "203.0.113.34" },
            https.createdHosts,
        )
    }

    @Test
    fun `manual authentication cancellation does not start a retry or auto fallback`() = runTest {
        val https = FakeHttpsClient(
            postFailures = ArrayDeque(listOf(CancellationException("switch cancelled"))),
        )
        engine = FptnEngine(store, wsClient = FakeWebSocketClient(), httpsClient = https)

        assertFailsWith<CancellationException> {
            engine.start(
                EngineConfig.Fptn(
                    token = "fptn:${manyServerTokenB64(34)}",
                    autoSelect = false,
                    selectedServerName = "S34",
                ),
                Upstream.None,
            )
        }
        assertEquals(listOf("203.0.113.34"), https.createdHosts)
    }

    @Test
    fun `start returns dns failure when authenticated host cannot resolve`() = runTest {
        engine = FptnEngine(
            store,
            wsClient = FakeWebSocketClient(),
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
        )

        val result = engine.start(
            EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "invalid.invalid.invalid")}"),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_DNS_FAILED, failure.reason)
    }
}
