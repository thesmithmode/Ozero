Warning: truncated output (original token count: 17818)
Total output lines: 1928

package ru.ozero.enginefptn

import android.util.Base64
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LargeClass")
class FptnEngineTest {

    private lateinit var store: InMemoryFptnConfigStore
    private lateinit var engine: FptnEngine

    @BeforeEach
    fun setUp() {
        store = InMemoryFptnConfigStore()
        engine = FptnEngine(store)
        mockkStatic(Base64::class)
        every { Base64.decode(any<String>(), any<Int>()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>().trim())
        }
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Base64::class)
    }

    @Test
    fun `engine id is FPTN`() {
        assertEquals(EngineId.FPTN, engine.id)
    }

    @Test
    fun `capabilities require server and do not support upstream socks`() {
        val caps = engine.capabilities
        assertEquals(true, caps.requiresServer)
        assertEquals(false, caps.supportsUpstreamSocks)
        assertEquals(true, caps.supportsTcp)
        assertEquals(true, caps.supportsUdp)
    }

    @Test
    fun `stats starts with zero counters`() = runTest {
        val stats = engine.stats().first()

        assertEquals(0L, stats.bytesIn)
        assertEquals(0L, stats.bytesOut)
        assertEquals(0, stats.activeConnections)
    }

    @Test
    fun `tunSpec exposes blocking full tunnel contract`() = runTest {
        val spec = assertIs<TunSpec>(engine.tunSpec())

        assertEquals("FPTN", spec.sessionName)
        assertEquals(1500, spec.mtu)
        assertEquals(true, spec.blocking)
        assertEquals("10.10.0.1", spec.ipv4Address)
        assertEquals("fd00::1", spec.ipv6Address)
        assertEquals(true, spec.routeAllV4)
        assertEquals(true, spec.routeAllV6)
    }

    @Test
    fun `exitNodeStrategy is unavailable before authenticated start`() = runTest {
        val strategy = engine.exitNodeStrategy(0)

        val unavailable = assertIs<ExitNodeStrategy.Unavailable>(strategy)
        assertTrue(unavailable.reason.contains("FPTN"))
    }

    @Test
    fun `exitNodeStrategy omits blank resolved ip after authenticated start`() = runTest {
        engine.setPrivate("_currentServer", server("S1").copy(countryCode = "fr"))
        engine.setPrivate("_currentServerIp", "   ")

        val strategy = assertIs<ExitNodeStrategy.ProviderLabel>(engine.exitNodeStrategy(0))

        assertEquals("FR", strategy.countryCode)
        assertNull(strategy.ip)
    }

    @Test
    fun `exitNodeStrategy with null resolved ip omits ip`() = runTest {
        engine.setPrivate("_currentServer", server("S1").copy(countryCode = "de"))
        engine.setPrivate("_currentServerIp", null)

        val strategy = assertIs<ExitNodeStrategy.ProviderLabel>(engine.exitNodeStrategy(0))

        assertEquals("DE", strategy.countryCode)
        assertNull(strategy.ip)
    }

    @Test
    fun `attachTun fails before start`() = runTest {
        val result = engine.attachTun(42)

        val failure = assertIs<TunAttachResult.Failure>(result)
        assertTrue(failure.reason.contains("not started", ignoreCase = true))
    }

    @Test
    fun `awaitReady times out before attachTun creates native handle`() = runTest {
        val result = engine.awaitReady()

        val timeout = assertIs<EnginePlugin.ReadyResult.Timeout>(result)
        assertTrue(timeout.reason.contains("handle", ignoreCase = true))
    }

    @Test
    fun `start with wrong config type returns failure`() = runTest {
        val result = engine.start(EngineConfig.ByeDpi(), Upstream.None)
        assertIs<StartResult.Failure>(result)
    }

    @Test
    fun `tunSpec routes IPv6 when IPv6 family is enabled`() = runTest {
        val spec = engine.tunSpec()

        assertEquals(true, spec.allowFamilyV6)
        assertNotNull(spec.ipv6Address)
        assertEquals(true, spec.routeAllV6)
    }

    @Test
    fun `start with blank token returns failure`() = runTest {
        val result = engine.start(EngineConfig.Fptn(token = ""), Upstream.None)
        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(true, failure.reason.contains("token", ignoreCase = true))
    }

    @Test
    fun `start with whitespace-only token returns failure`() = runTest {
        val result = engine.start(EngineConfig.Fptn(token = "   "), Upstream.None)
        assertIs<StartResult.Failure>(result)
    }

    @Test
    fun `start with unknown token prefix returns failure`() = runTest {
        val result = engine.start(EngineConfig.Fptn(token = "notfptn:abc"), Upstream.None)
        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_INVALID_TOKEN, failure.reason)
    }

    @Test
    fun `start with malformed base64 returns failure`() = runTest {
        every { Base64.decode(any<String>(), any<Int>()) } throws IllegalArgumentException("bad")
        val result = engine.start(EngineConfig.Fptn(token = "fptn:!!!"), Upstream.None)
        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_INVALID_TOKEN, failure.reason)
    }

    @Test
    fun `start with empty server token returns invalid token before native load`() = runTest {
        val token = java.util.Base64.getEncoder().encodeToString(
            """{"version":1,"username":"u","password":"p","servers":[]}""".toByteArray(),
        )

        val result = engine.start(EngineConfig.Fptn(token = "fptn:$token"), Upstream.None)

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_INVALID_TOKEN, failure.reason)
    }

    @Test
    fun `start manual selected server absent returns no server failure before native load`() = runTest {
        val result = engine.start(
            EngineConfig.Fptn(
                token = "fptn:${validTokenB64()}",
                autoSelect = false,
                selectedServerName = "Missing",
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals(FptnEngine.FPTN_NO_SERVER_AVAILABLE, failure.reason)
    }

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
        assertEquals(listOf("fptn-ws-reconn…7818 tokens truncated…ier maps text signals without response code`() {
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(error = "authentication failed"),
        )
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(body = "invalid token"),
        )
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            classifyFptnAuthFailure(error = "timed out while reading"),
        )
        assertEquals(
            FptnEngine.FPTN_DNS_FAILED,
            classifyFptnAuthFailure(exceptionName = "UnresolvedAddressException"),
        )
        assertEquals(
            FptnEngine.FPTN_API_ERROR,
            classifyFptnAuthFailure(error = "connection reset"),
        )
    }

    @Test
    fun `auth failure classifier maps remaining dns and timeout aliases`() {
        listOf(
            "operation timeout",
            "Timeout while waiting",
            "request TIMED OUT",
        ).forEach { signal ->
            assertEquals(FptnEngine.FPTN_AUTH_TIMEOUT, classifyFptnAuthFailure(error = signal))
        }
        listOf(
            "dns lookup failed",
            "NoDataException nodename nor servname",
            "resolve server failed",
            "host unresolved",
        ).forEach { signal ->
            assertEquals(FptnEngine.FPTN_DNS_FAILED, classifyFptnAuthFailure(error = signal))
        }
    }

    @Test
    fun `auth failure classifier maps every token rejection alias before timeout and dns`() {
        listOf(
            "unauthorized",
            "forbidden",
            "auth failed",
            "Authentication Failed",
        ).forEach { signal ->
            assertEquals(FptnEngine.FPTN_TOKEN_REJECTED, classifyFptnAuthFailure(error = signal))
        }
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(error = "forbidden timeout dns"),
        )
    }

    @Test
    fun `auth failure classifier prefers response code over ambiguous text`() {
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(FptnNativeResponse(403, "timeout", "dns")),
        )
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(FptnNativeResponse(608, "invalid token", "")),
        )
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            classifyFptnAuthFailure(FptnNativeResponse(502, "forbidden", "")),
        )
    }

    @Test
    fun `auth failure classifier keeps timeout on HTTP 200 responses`() {
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            classifyFptnAuthFailure(FptnNativeResponse(200, "operation timeout", "temporary network issue")),
        )
    }

    @Test
    fun `auth failure classifier maps text signals before generic non-success code`() {
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            classifyFptnAuthFailure(FptnNativeResponse(500, "operation timeout", "dns unresolved")),
        )
        assertEquals(
            FptnEngine.FPTN_DNS_FAILED,
            classifyFptnAuthFailure(FptnNativeResponse(500, "", "nodename nor servname")),
        )
    }

    @Test
    fun `startup failure reason covers unknown fallback and single candidate wrapping`() {
        assertEquals(
            FptnEngine.FPTN_API_ERROR,
            startupFptnFailureReason(listOf("unexpected"), candidateCount = 1),
        )
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_API_ERROR}",
            startupFptnFailureReason(listOf("unexpected"), candidateCount = 2),
        )
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            startupFptnFailureReason(
                listOf(FptnEngine.FPTN_AUTH_TIMEOUT, FptnEngine.FPTN_TOKEN_REJECTED),
                candidateCount = 2,
            ),
        )
    }

    @Test
    fun `startup failure reason wraps empty failure list for multi candidates`() {
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_AUTH_TIMEOUT}",
            startupFptnFailureReason(emptyList(), candidateCount = 4),
        )
    }

    @Test
    fun `manual and auto policies expose their distinct retry limits`() {
        assertEquals(2, FptnEngine.MANUAL_AUTH_MAX_ATTEMPTS)
        assertEquals(2, FptnEngine.AUTO_AUTH_MAX_ATTEMPTS)
        assertEquals(15, FptnEngine.AUTH_TIMEOUT_S)
        assertEquals(10, FptnEngine.AUTO_AUTH_CANDIDATE_TIMEOUT_S)
    }

    @Test
    fun `auto scan helper leaves small candidate lists unchanged`() {
        val candidates = listOf(server("S1"), server("S2"))

        assertEquals(candidates, fptnAutoAuthCandidates(candidates))
    }

    @Test
    fun `startup failure reason prefers dns before api and timeout after api`() {
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            startupFptnFailureReason(emptyList(), candidateCount = 1),
        )
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            startupFptnFailureReason(
                listOf(FptnEngine.FPTN_AUTH_TIMEOUT, FptnEngine.FPTN_AUTH_TIMEOUT),
                candidateCount = 1,
            ),
        )
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_DNS_FAILED}",
            startupFptnFailureReason(
                listOf(FptnEngine.FPTN_AUTH_TIMEOUT, FptnEngine.FPTN_DNS_FAILED),
                candidateCount = 2,
            ),
        )
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_API_ERROR}",
            startupFptnFailureReason(
                listOf(FptnEngine.FPTN_AUTH_TIMEOUT, FptnEngine.FPTN_API_ERROR),
                candidateCount = 2,
            ),
        )
    }

    @Test
    fun `fptn tun streams close swallows every stream close failure`() {
        var inputClosed = false
        var outputClosed = false
        val streams = FptnTunStreams(
            pfd = null,
            input = object : ByteArrayInputStream(byteArrayOf(1)) {
                override fun close() {
                    inputClosed = true
                    throw IOException("input close")
                }
            },
            output = object : ByteArrayOutputStream() {
                override fun close() {
                    outputClosed = true
                    throw IOException("output close")
                }
            },
        )

        streams.close()

        assertTrue(inputClosed)
        assertTrue(outputClosed)
    }

    @Test
    fun `buildManualConfig returns null when token blank`() {
        assertNull(engine.buildManualConfig(null))
    }

    @Test
    fun `buildManualConfig returns null when token whitespace only`() {
        store.inject { it.copy(token = "   ") }
        assertNull(engine.buildManualConfig(null))
    }

    @Test
    fun `buildManualConfig returns Fptn config when token set`() {
        store.inject {
            it.copy(
                token = "fptn:abc",
                selectedServerName = "S1",
                bypassMethod = FptnBypassMethod.SNI_REALITY_CHROME_147.strategyName,
                sniDomain = "example.com",
                autoSelect = false,
                reconnectOnNetworkChange = true,
                reconnectOnIpChange = true,
                maxReconnectAttempts = 7,
                reconnectPauseSeconds = 5,
                resetServerOnDisconnect = false,
            )
        }
        val cfg = engine.buildManualConfig(null)
        val fptn = assertIs<EngineConfig.Fptn>(cfg)
        assertEquals("fptn:abc", fptn.token)
        assertEquals("S1", fptn.selectedServerName)
        assertEquals(FptnBypassMethod.SNI_REALITY_CHROME_147.strategyName, fptn.bypassMethod)
        assertEquals("example.com", fptn.sniDomain)
        assertEquals(false, fptn.autoSelect)
        assertEquals(true, fptn.reconnectOnNetworkChange)
        assertEquals(true, fptn.reconnectOnIpChange)
        assertEquals(7, fptn.maxReconnectAttempts)
        assertEquals(5, fptn.reconnectPauseSeconds)
        assertEquals(false, fptn.resetServerOnDisconnect)
    }

    @Test
    fun `buildManualConfig propagates sniDomain`() {
        store.inject { it.copy(token = "fptn:abc", sniDomain = "custom.example.com") }
        val fptn = assertIs<EngineConfig.Fptn>(engine.buildManualConfig(null))
        assertEquals("custom.example.com", fptn.sniDomain)
    }

    @Test
    fun `buildManualConfig propagates default config values when only token set`() {
        store.inject { it.copy(token = "fptn:abc") }

        val fptn = assertIs<EngineConfig.Fptn>(engine.buildManualConfig(null))

        assertEquals(null, fptn.selectedServerName)
        assertEquals(FptnBypassMethod.DEFAULT.strategyName, fptn.bypassMethod)
        assertEquals(FptnConfig.DEFAULT_SNI_DOMAIN, fptn.sniDomain)
        assertEquals(true, fptn.autoSelect)
        assertEquals(true, fptn.reconnectOnNetworkChange)
        assertEquals(false, fptn.reconnectOnIpChange)
        assertEquals(5, fptn.maxReconnectAttempts)
        assertEquals(2, fptn.reconnectPauseSeconds)
        assertEquals(true, fptn.resetServerOnDisconnect)
    }

    @Test
    fun `in memory config store update and flow expose same snapshot`() = runTest {
        store.update {
            it.copy(
                token = "fptn:updated",
                selectedServerName = "S2",
                autoSelect = false,
            )
        }

        assertEquals(store.config().first(), store.currentConfig())
        assertEquals("fptn:updated", store.snapshot.token)
        assertEquals("S2", store.snapshot.selectedServerName)
        assertEquals(false, store.snapshot.autoSelect)
    }

    @Test
    fun `buildManualConfig ignores settings parameter for FPTN-specific config`() {
        store.inject { it.copy(token = "fptn:zzz") }
        val withSettings = engine.buildManualConfig(null)
        val withoutSettings = engine.buildManualConfig(null)
        assertNotNull(withSettings)
        assertEquals(withSettings, withoutSettings)
    }

    @Test
    fun `EngineConfig Fptn default bypassMethod matches enum DEFAULT`() {
        assertEquals(
            FptnBypassMethod.DEFAULT.strategyName,
            EngineConfig.Fptn.DEFAULT_BYPASS_METHOD,
        )
        assertEquals(
            EngineConfig.Fptn.DEFAULT_BYPASS_METHOD,
            EngineConfig.Fptn().bypassMethod,
        )
    }

    @Test
    fun `DEFAULT bypass method strategyName is SNI`() {
        assertEquals("SNI", FptnBypassMethod.DEFAULT.strategyName)
        assertEquals("SNI", EngineConfig.Fptn.DEFAULT_BYPASS_METHOD)
    }

    @Test
    fun `FptnConfig DEFAULT_SNI_DOMAIN is ads x5 ru`() {
        assertEquals("ads.x5.ru", FptnConfig.DEFAULT_SNI_DOMAIN)
    }

    @Test
    fun `EngineConfig Fptn DEFAULT_SNI_DOMAIN is ads x5 ru`() {
        assertEquals("ads.x5.ru", EngineConfig.Fptn.DEFAULT_SNI_DOMAIN)
        assertEquals(EngineConfig.Fptn.DEFAULT_SNI_DOMAIN, EngineConfig.Fptn().sniDomain)
    }

    @Test
    fun `FptnBypassMethod SNI usesSni is true`() {
        assertEquals(true, FptnBypassMethod.SNI.usesSni)
    }

    @Test
    fun `FptnBypassMethod OBFUSCATION usesSni is false`() {
        assertEquals(false, FptnBypassMethod.OBFUSCATION.usesSni)
    }

    @Test
    fun `FptnBypassMethod OBFUSCATION isReality is false`() {
        assertEquals(false, FptnBypassMethod.OBFUSCATION.isReality)
    }

    @Test
    fun `FptnBypassMethod reality variants all have isReality true`() {
        FptnBypassMethod.REALITY_METHODS.forEach { method ->
            assertEquals(true, method.isReality, "Expected ${method.name} isReality=true")
            assertEquals(true, method.usesSni, "Expected ${method.name} usesSni=true")
        }
    }

    @Test
    fun `FptnBypassMethod REALITY_METHODS does not include SNI or OBFUSCATION`() {
        assertEquals(false, FptnBypassMethod.REALITY_METHODS.contains(FptnBypassMethod.SNI))
        assertEquals(false, FptnBypassMethod.REALITY_METHODS.contains(FptnBypassMethod.OBFUSCATION))
    }

    @Test
    fun `FptnBypassMethod resolves known and unknown strategy names`() {
        assertEquals(FptnBypassMethod.SNI_REALITY_YANDEX_25, FptnBypassMethod.DEFAULT_REALITY)
        FptnBypassMethod.entries.forEach { method ->
            assertEquals(method, FptnBypassMethod.fromStrategyName(method.strategyName))
            assertTrue(method.displayName.isNotBlank())
        }
        assertEquals(FptnBypassMethod.DEFAULT, FptnBypassMethod.fromStrategyName("missing"))
    }

    private fun validTokenB64(host: String = "1.2.3.4", countryCode: String = "", port: Int = 443): String {
        val json = """{"version":1,"username":"u","password":"p",
            "servers":[{"name":"S1","host":"$host","port":$port,"countryCode":"$countryCode"}]}"""
        return java.util.Base64.getEncoder().encodeToString(json.toByteArray())
    }

    private fun tokenFromJson(json: String): String =
        java.util.Base64.getEncoder().encodeToString(json.toByteArray())

    private fun multiServerTokenB64(): String {
        val json = """{"version":1,"username":"u","password":"p",
            "servers":[
              {"name":"S1","host":"203.0.113.1","port":443},
              {"name":"S2","host":"127.0.0.1","port":443}
            ]}"""
        return java.util.Base64.getEncoder().encodeToString(json.toByteArray())
    }

    private fun manyServerTokenB64(count: Int): String {
        val servers = (1..count).joinToString(",") { index ->
            """{"name":"S$index","host":"203.0.113.$index","port":443}"""
        }
        return tokenFromJson("""{"version":1,"username":"u","password":"p","servers":[$servers]}""")
    }

    private fun tokenData(vararg servers: FptnServer): FptnTokenData =
        FptnTokenData(
            version = 1,
            username = "u",
            password = "p",
            servers = servers.toList(),
        )

    private fun server(name: String): FptnServer =
        FptnServer(
            name = name,
            host = "$name.example.com",
            port = 443,
            md5Fingerprint = "",
            countryCode = "",
        )

    private companion object {
        const val DETACHED_READ_WRITE_FD = 42
    }

    private fun fakeTunIo(
        inputBytes: ByteArray = ByteArray(0),
        input: InputStream = ByteArrayInputStream(inputBytes),
        output: OutputStream = ByteArrayOutputStream(),
        onAttachComplete: () -> Unit = {},
        onAttachAbort: () -> Unit = {},
    ): FptnTunIo =
        object : FptnTunIo {
            override fun open(tunFd: Int): FptnTunStreams =
                FptnTunStreams(
                    pfd = null,
                    input = input,
                    output = output,
                    onAttachComplete = onAttachComplete,
                    onAttachAbort = onAttachAbort,
                )
        }

    private fun failingInputStream(): InputStream =
        object : InputStream() {
            override fun read(): Int {
                throw IOException("read failed")
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                throw IOException("read failed")
            }
        }

    private fun failingOutputStream(): OutputStream =
        object : OutputStream() {
            override fun write(value: Int) {
                throw IOException("write failed")
            }

            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                throw IOException("write failed")
            }
        }

    private fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (predicate()) return true
            Thread.sleep(10)
        }
        return predicate()
    }

    private fun Any.getPrivate(name: String): Any? = javaClass.getDeclaredField(name).apply {
        isAccessible = true
    }.get(this)

    private fun Any.setPrivate(name: String, value: Any?) {
        val field = javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(this, value)
    }

    private class FakeWebSocketClient(
        override val libraryLoaded: Boolean = true,
        override val loadError: String? = null,
        private val createFailure: RuntimeException? = null,
        private val runFailure: RuntimeException? = null,
    ) : FptnWebSocketClient {
        override var onOpen: () -> Unit = {}
        override var onMessage: (ByteArray) -> Unit = {}
        override var onFailure: () -> Unit = {}
        override var onSocketOpened: (Int) -> Unit = {}
        var loadCalls = 0
        val createdServerIps = mutableListOf<String>()
        val createdAccessTokens = mutableListOf<String>()
        val runHandles = mutableListOf<Long>()
        val destroyedHandles = mutableListOf<Long>()
        val stoppedHandles = mutableListOf<Long>()
        val sentPayloads = mutableListOf<ByteArray>()
        val sentLengths = mutableListOf<Long>()

        override fun loadOnce() {
            loadCalls++
        }

        override fun nativeCreate(
            serverIp: String,
            serverPort: Int,
            tunIpv4: String,
            tunIpv6: String,
            sni: String,
            accessToken: String,
            md5Fingerprint: String,
            censorshipStrategy: String,
        ): Long {
            createFailure?.let { throw it }
            createdServerIps += serverIp
            createdAccessTokens += accessToken
            return 11L
        }

        override fun nativeDestroy(handle: Long) {
            destroyedHandles += handle
        }

        override fun nativeRun(handle: Long): Boolean {
            runFailure?.let { throw it }
            runHandles += handle
            return true
        }

        override fun nativeStop(handle: Long): Boolean {
            stoppedHandles += handle
            return true
        }

        override fun nativeSend(handle: Long, data: ByteArray, length: Long): Boolean {
            sentPayloads += data.copyOf(length.toInt())
            sentLengths += length
            return true
        }
        override fun nativeIsStarted(handle: Long): Boolean = true
    }

    private class FakeHttpsClient(
        private val postResponses: ArrayDeque<FptnNativeResponse> = ArrayDeque(),
        private val postFailures: ArrayDeque<RuntimeException> = ArrayDeque(),
        private val createFailure: RuntimeException? = null,
    ) : FptnHttpsClient {
        val createdHosts = mutableListOf<String>()
        val destroyedHandles = mutableListOf<Long>()
        private var nextHandle = 1L

        override fun nativeCreate(
            host: String,
            port: Int,
            sni: String,
            md5Fingerprint: String,
            censorshipStrategy: String,
        ): Long {
            return synchronized(this) {
                createFailure?.let { throw it }
                createdHosts += host
                nextHandle++
            }
        }

        override fun nativeDestroy(handle: Long) {
            synchronized(this) {
                destroyedHandles += handle
            }
        }

        override fun nativeGet(handle: Long, path: String, timeoutSeconds: Int): FptnNativeResponse =
            error("GET is not used by FptnEngine auth")

        override fun nativePost(
            handle: Long,
            path: String,
            body: String,
            timeoutSeconds: Int,
        ): FptnNativeResponse {
            return synchronized(this) {
                if (postFailures.isNotEmpty()) throw postFailures.removeFirst()
                if (postResponses.size > 1) postResponses.removeFirst() else postResponses.first()
            }
        }
    }
}
