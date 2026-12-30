package ru.ozero.enginefptn

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder

class FptnEngineTunLifecycleTest : FptnEngineTestFixture() {

    @Test
    fun `start never silently replaces an active transport`() = runTest {
        val ws = FakeWebSocketClient()
        val config = EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}")
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(),
        )
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        assertIs<TunAttachResult.Success>(engine.attachTun(DETACHED_READ_WRITE_FD))
        assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        assertTrue(ws.stoppedHandles.isEmpty())
        assertTrue(ws.destroyedHandles.isEmpty())
        engine.stop()
        assertEquals(listOf(11L), ws.destroyedHandles)
    }

    @Test
    fun `native stop exception does not skip destruction and later stop is idempotent`() = runTest {
        val ws = FakeWebSocketClient()
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )
        assertIs<TunAttachResult.Success>(engine.attachTun(DETACHED_READ_WRITE_FD))

        ws.stopFailure = IllegalStateException("stop unavailable")
        assertFailsWith<IllegalStateException> { engine.stop() }
        assertEquals(listOf(11L), ws.destroyedHandles)
        assertIs<TunAttachResult.Failure>(engine.attachTun(DETACHED_READ_WRITE_FD))
        engine.stop()
        assertEquals(listOf(11L), ws.destroyedHandles)
    }

    @Test
    fun `attachTun completes fd transfer only after native startup succeeds`() = runTest {
        var attachCompleted = false
        engine = FptnEngine(
            store,
            wsClient = FakeWebSocketClient(),
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(onAttachComplete = { attachCompleted = true }),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )

        assertIs<TunAttachResult.Success>(engine.attachTun(DETACHED_READ_WRITE_FD))

        assertTrue(attachCompleted)
        engine.stop()
    }

    @Test
    fun `attachTun aborts ownership transfer when tun completion throws`() = runTest {
        var attachAborted = false
        val ws = FakeWebSocketClient()
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(
                onAttachComplete = { error("caller fd transfer failed") },
                onAttachAbort = { attachAborted = true },
            ),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )

        val failure = assertIs<TunAttachResult.Failure>(engine.attachTun(DETACHED_READ_WRITE_FD))

        assertTrue(failure.reason.contains("ownership transfer failed"))
        assertTrue(attachAborted)
        assertEquals(listOf(11L), ws.destroyedHandles)
        assertNull(checkNotNull(engine.getPrivate("transport")).getPrivate("_pfd"))
    }

    @Test
    fun `websocket socket protection failure fails the engine`() = runTest {
        val ws = FakeWebSocketClient()
        val failures = mutableListOf<String>()
        engine = FptnEngine(
            store,
            onEngineFailed = { failures += it },
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )
        assertIs<TunAttachResult.Success>(engine.attachTun(DETACHED_READ_WRITE_FD))
        val protector = VpnSocketProtector { false }
        VpnSocketProtectorHolder.bind(protector)
        try {
            ws.onSocketOpened(43)
        } finally {
            VpnSocketProtectorHolder.unbind(protector)
        }

        assertEquals(listOf("fptn-ws-socket-protection-failed"), failures)
        engine.stop()
    }

    @Test
    fun `start returns native library load failure before auth`() = runTest {
        val https = FakeHttpsClient(
            postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
        )
        engine = FptnEngine(
            store,
            wsClient = FakeWebSocketClient(libraryLoaded = false, loadError = "missing lib"),
            httpsClient = https,
        )

        val result = engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64()}"), Upstream.None)

        val failure = assertIs<StartResult.Failure>(result)
        assertTrue(failure.reason.contains("not loaded"))
        assertEquals(emptyList(), https.createdHosts)
    }

    @Test
    fun `start maps native create exception and destroys no auth handle`() = runTest {
        val https = FakeHttpsClient(createFailure = IllegalStateException("resolve failed"))
        engine = FptnEngine(store, wsClient = FakeWebSocketClient(), httpsClient = https)

        val result = engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64()}"), Upstream.None)

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_DNS_FAILED, failure.reason)
        assertEquals(emptyList(), https.destroyedHandles)
    }

    @Test
    fun `start manual without selected server returns no server failure before native load`() = runTest {
        val result = engine.start(
            EngineConfig.Fptn(
                token = "fptn:${validTokenB64()}",
                autoSelect = false,
                selectedServerName = null,
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_NO_SERVER_AVAILABLE, failure.reason)
    }
}
