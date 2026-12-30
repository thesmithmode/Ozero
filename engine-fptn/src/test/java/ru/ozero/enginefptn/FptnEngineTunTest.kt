package ru.ozero.enginefptn

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FptnEngineTunTest : FptnEngineTestFixture() {

    @Test
    fun `attachTun starts websocket callbacks and stop tears native handle down`() = runTest {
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

        val attach = engine.attachTun(DETACHED_READ_WRITE_FD)

        assertIs<TunAttachResult.Success>(attach)
        assertEquals(listOf("127.0.0.1"), ws.createdServerIps)
        assertEquals(listOf("access"), ws.createdAccessTokens)
        assertEquals(listOf(11L), ws.runHandles)
        assertIs<EnginePlugin.ReadyResult.Ready>(engine.awaitReady())
        val protectedSockets = mutableListOf<Int>()
        val protector = VpnSocketProtector { socketFd ->
            protectedSockets += socketFd
            true
        }
        VpnSocketProtectorHolder.bind(protector)
        try {
            ws.onSocketOpened(43)
            assertEquals(listOf(43), protectedSockets)
        } finally {
            VpnSocketProtectorHolder.unbind(protector)
        }
        ws.onOpen()
        assertEquals(1, engine.stats().first().activeConnections)
        ws.onMessage(byteArrayOf(1, 2, 3))
        ws.onFailure()
        assertEquals(listOf("fptn-ws-reconnect-exhausted"), failures)
        assertEquals(0, engine.stats().first().activeConnections)

        engine.stop()

        assertEquals(listOf(11L), ws.stoppedHandles)
        assertEquals(listOf(11L), ws.destroyedHandles)
    }

    @Test
    fun `attachTun cancels previous tun scope before reconnecting`() = runTest {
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

        val first = engine.attachTun(DETACHED_READ_WRITE_FD)
        val second = engine.attachTun(DETACHED_READ_WRITE_FD)

        assertIs<TunAttachResult.Success>(first)
        assertIs<TunAttachResult.Success>(second)
        assertEquals(listOf("127.0.0.1", "127.0.0.1"), ws.createdServerIps)
        assertEquals(listOf("access", "access"), ws.createdAccessTokens)
        assertEquals(listOf(11L, 11L), ws.runHandles)
        assertEquals(listOf(11L), ws.stoppedHandles)
        assertEquals(listOf(11L), ws.destroyedHandles)

        engine.stop()
        assertEquals(listOf(11L, 11L), ws.stoppedHandles)
        assertEquals(listOf(11L, 11L), ws.destroyedHandles)
    }

    @Test
    fun `attachTun forwards readable tun bytes to websocket native send`() = runTest {
        val ws = FakeWebSocketClient()
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(byteArrayOf(9, 8, 7, 6)),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )

        val attach = engine.attachTun(DETACHED_READ_WRITE_FD)
        val delivered = waitUntil { ws.sentPayloads.isNotEmpty() }

        engine.stop()

        assertIs<TunAttachResult.Success>(attach)
        assertEquals(true, delivered)
        assertEquals(
            listOf(listOf(9.toByte(), 8.toByte(), 7.toByte(), 6.toByte())),
            ws.sentPayloads.map { it.toList() },
        )
        assertEquals(listOf(4L), ws.sentLengths)
    }

    @Test
    fun `attachTun read loop swallows active input exception until stop`() = runTest {
        val ws = FakeWebSocketClient()
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(input = failingInputStream()),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )

        val attach = engine.attachTun(DETACHED_READ_WRITE_FD)
        val readAttempted = waitUntil { ws.runHandles.isNotEmpty() }

        assertIs<TunAttachResult.Success>(attach)
        assertTrue(readAttempted)
        engine.stop()
        assertEquals(emptyList(), ws.sentPayloads)
    }

    @Test
    fun `attachTun ignores websocket message write failure and keeps session alive`() = runTest {
        val ws = FakeWebSocketClient()
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(output = failingOutputStream()),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )

        val attach = engine.attachTun(DETACHED_READ_WRITE_FD)
        ws.onOpen()
        ws.onMessage(byteArrayOf(1, 2, 3))

        assertIs<TunAttachResult.Success>(attach)
        assertEquals(1, engine.stats().first().activeConnections)
        engine.stop()
    }

    @Test
    fun `attachTun maps native create exception to attach failure`() = runTest {
        val ws = FakeWebSocketClient(createFailure = IllegalStateException("create boom"))
        var outputClosed = false
        var attachAborted = false
        val output = object : ByteArrayOutputStream() {
            override fun close() {
                outputClosed = true
            }
        }
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(output = output, onAttachAbort = { attachAborted = true }),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )

        val attach = engine.attachTun(DETACHED_READ_WRITE_FD)

        val failure = assertIs<TunAttachResult.Failure>(attach)
        assertTrue(failure.reason.contains("nativeCreate failed"))
        assertEquals(emptyList(), ws.destroyedHandles)
        assertTrue(outputClosed)
        assertTrue(attachAborted)
    }

    @Test
    fun `attachTun destroys handle when native run throws`() = runTest {
        val ws = FakeWebSocketClient(runFailure = IllegalStateException("run boom"))
        var outputClosed = false
        var attachAborted = false
        val output = object : ByteArrayOutputStream() {
            override fun close() {
                outputClosed = true
            }
        }
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(output = output, onAttachAbort = { attachAborted = true }),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )

        val attach = engine.attachTun(DETACHED_READ_WRITE_FD)

        val failure = assertIs<TunAttachResult.Failure>(attach)
        assertTrue(failure.reason.contains("nativeRun failed"))
        assertEquals(listOf(11L), ws.destroyedHandles)
        assertTrue(outputClosed)
        assertTrue(attachAborted)
    }

    @Test
    fun `failure to open tun is reported without allocating a native client`() = runTest {
        val ws = FakeWebSocketClient()
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = object : FptnTunIo {
                override fun open(tunFd: Int): FptnTunStreams = throw IOException("fixture open failure")
            },
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )
        assertEquals("Could not open FPTN TUN", assertIs<TunAttachResult.Failure>(engine.attachTun(42)).reason)
        assertTrue(ws.createdServerIps.isEmpty())
        engine.stop()
        assertTrue(ws.destroyedHandles.isEmpty())
    }

    @Test
    fun `empty native handle never starts or transfers tun ownership`() = runTest {
        val ws = FakeWebSocketClient(createdHandle = 0L)
        var aborted = false
        var transferred = false
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(onAttachAbort = { aborted = true }, onAttachComplete = { transferred = true }),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )

        assertIs<TunAttachResult.Failure>(engine.attachTun(DETACHED_READ_WRITE_FD))
        assertTrue(aborted)
        assertFalse(transferred)
        assertTrue(ws.runHandles.isEmpty())
        assertTrue(ws.destroyedHandles.isEmpty())
    }

    @Test
    fun `native refusal to start aborts transfer and releases the client`() = runTest {
        val ws = FakeWebSocketClient(runResult = false)
        var aborted = false
        var transferred = false
        engine = FptnEngine(
            store,
            wsClient = ws,
            httpsClient = FakeHttpsClient(
                postResponses = ArrayDeque(listOf(FptnNativeResponse(200, """{"access_token":"access"}""", ""))),
            ),
            tunIo = fakeTunIo(onAttachAbort = { aborted = true }, onAttachComplete = { transferred = true }),
        )
        assertIs<StartResult.Success>(
            engine.start(EngineConfig.Fptn(token = "fptn:${validTokenB64(host = "127.0.0.1")}"), Upstream.None),
        )

        assertIs<TunAttachResult.Failure>(engine.attachTun(DETACHED_READ_WRITE_FD))
        assertTrue(aborted)
        assertFalse(transferred)
        assertEquals(listOf(11L), ws.destroyedHandles)
        engine.stop()
        assertEquals(listOf(11L), ws.destroyedHandles)
    }

    @Test
    fun `failed native destruction retains owner for retry instead of replacing it`() = runTest {
        val ws = FakeWebSocketClient(runResult = false)
        ws.destroyFailure = IllegalStateException("destroy unavailable")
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
        assertIs<TunAttachResult.Failure>(engine.attachTun(DETACHED_READ_WRITE_FD))
        assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        assertEquals(listOf(11L, 11L), ws.destroyedHandles)
        assertEquals(listOf(11L), ws.runHandles)
        assertFailsWith<IllegalStateException> { engine.stop() }
        assertEquals(listOf(11L, 11L, 11L), ws.destroyedHandles)

        // The chain may have removed the failed engine from its active list.
        // The next start itself must perform the retained cleanup before auth.
        ws.destroyFailure = null
        assertIs<StartResult.Success>(engine.start(config, Upstream.None))
        assertEquals(listOf(11L, 11L, 11L, 11L), ws.destroyedHandles)
    }

}
