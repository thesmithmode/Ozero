package ru.ozero.enginefptn

import android.util.Base64
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.TunAttachResult
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FptnAuthLifecycleEdgesTest {
    private val server = FptnServer("A", "127.0.0.1", 443, "", null)
    private val data = FptnTokenData(1, "user", "password", listOf(server))
    private val https = mockk<FptnHttpsClient>(relaxUnitFun = true)
    private val socket = mockk<FptnWebSocketClient>(relaxed = true)
    private val store = InMemoryFptnConfigStore()
    private val engine = FptnEngine(store, wsClient = socket, httpsClient = https)

    private fun token(country: String = "US", port: Int = 443): String {
        val json = """{"username":"user","password":"password","servers":[
            {"name":"A","host":"127.0.0.1","port":$port,"country_code":"$country"}]}"""
        return "fptn:" + java.util.Base64.getEncoder().encodeToString(json.toByteArray())
    }

    private fun withDecoder(block: suspend () -> Unit) {
        mockkStatic(Base64::class) {
            every { Base64.decode(any<String>(), any<Int>()) } answers {
                java.util.Base64.getDecoder().decode(firstArg<String>())
            }
            runBlocking { block() }
        }
    }

    @Test
    fun legacyStrategyNamesResolveToCurrentVersionedEntries() {
        assertEquals(
            FptnBypassMethod.SNI_REALITY_YANDEX_26_4,
            FptnBypassMethod.fromStrategyName("SNI-REALITY-YANDEX-26"),
        )
        assertEquals(
            FptnBypassMethod.SNI_REALITY_SAFARI_26_5,
            FptnBypassMethod.fromStrategyName("SNI-REALITY-SAFARI-26"),
        )
    }

    @Test
    fun invalidCountryMetadataFallsBackToTheServerNameAtBothBoundaries() = withDecoder {
        for (code in listOf("USA", " A1 ", "ÜS", "x", " ")) {
            val parsed = assertNotNull(FptnToken.parse(token(code))).servers.single()
            assertEquals(null, parsed.countryCode)
            for (endpoint in listOf(parsed, server.copy(countryCode = code))) {
                val label = fptnExitNodeStrategy(endpoint, "", Locale.ENGLISH)
                assertEquals(ExitNodeStrategy.ProviderLabel("A", ip = null, countryCode = null), label)
            }
        }
        val unknown = fptnExitNodeStrategy(server.copy(countryCode = " qx "), null, Locale.ENGLISH)
        assertEquals(ExitNodeStrategy.ProviderLabel("A", ip = null, countryCode = "QX"), unknown)
    }

    @Test
    fun probeRejectsOverflowingPortBeforeOpeningSocket() = withDecoder {
        val invalid = InMemoryFptnConfigStore(FptnConfig(token = token(port = 65536)))
        val failure = assertIs<ProbeResult.Failure>(FptnEngine(invalid).probe())
        assertEquals("FPTN server endpoint is invalid", failure.reason)
    }

    @Test
    fun diagnosticsUseSpecificNativeSignalsBeforeGenericHttpErrors() {
        val statuses = mapOf(
            401 to "credentials_rejected", 403 to "credentials_rejected",
            603 to "dns", 608 to "timeout", 609 to "unreachable",
            299 to "transport_unknown", 300 to "http_error",
            599 to "http_error", 600 to "transport_unknown",
        )
        statuses.forEach { (code, expected) ->
            assertEquals(expected, fptnAuthDiagnosticCategory(FptnNativeResponse(code, "", ""), null), "$code")
        }
        assertEquals("unreachable", fptnAuthDiagnosticCategory(null, "No route to host"))
        assertEquals("unreachable", fptnAuthDiagnosticCategory(null, "UNREACHABLE"))
    }

    @Test
    fun manualSelectionRetriesTransportErrorsButStopsImmediatelyOnRejection() = withDecoder {
        every { socket.libraryLoaded } returns true
        every { https.nativeCreate(any(), any(), any(), any(), any()) } returns 11L
        every { https.nativePost(any(), any(), any(), any()) } returns FptnNativeResponse(403, "", "")
        val config = EngineConfig.Fptn(token(), autoSelect = false, selectedServerName = "A")
        val rejected = assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        assertEquals(FptnEngine.FPTN_TOKEN_REJECTED, rejected.reason)
        verify(exactly = 1) { https.nativeDestroy(11L) }

        every { https.nativePost(any(), any(), any(), any()) } throws IOException()
        val failure = assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
        assertEquals(FptnEngine.FPTN_API_ERROR, failure.reason)
        verify(exactly = 3) { https.nativeDestroy(11L) }
    }

    private fun assertAuthFailure(result: Any, reason: String) {
        assertEquals("Failure", result.javaClass.simpleName)
        val getter = result.javaClass.getDeclaredMethod("getReason")
        getter.isAccessible = true
        assertEquals(reason, getter.invoke(result))
    }

    private suspend fun authenticate(name: String, vararg args: Any): Any =
        suspendCoroutineUninterceptedOrReturn { continuation ->
            val target = if (name == "authenticateCandidate") {
                FptnEngine::class.java.getDeclaredField("authenticator").apply { isAccessible = true }.get(engine)
            } else {
                engine
            }
            val method = target.javaClass.declaredMethods.single { it.name == name }
            method.isAccessible = true
            method.invoke(target, *args, continuation)
        }

    @Test
    fun expiredDeadlinesPreventOpeningClientsAtEverySelectionStage() = runBlocking {
        val auto = authenticate("authenticateAutoSelection", data.servers, data, "SNI", "", 0L)
        val manual = authenticate("authenticateManualSelection", server, data, "SNI", "", 0L)
        val batch = authenticate("authenticateCandidates", data.servers, data, "SNI", "", 0L, 10)
        for (result in listOf(auto, manual, batch)) {
            assertAuthFailure(result, FptnEngine.FPTN_AUTH_TIMEOUT)
        }
        verify(exactly = 0) { https.nativeCreate(any(), any(), any(), any(), any()) }
    }

    @Test
    fun successfulLoginAfterDeadlineReleasesHandleBeforeReportingTimeout() = runBlocking {
        every { https.nativeCreate(any(), any(), any(), any(), any()) } returns 12L
        every { https.nativePost(any(), any(), any(), any()) } returns
            FptnNativeResponse(200, """{"access_token":"ok"}""", "")
        val result = authenticate("authenticateCandidate", server, data, "SNI", "", 10, 0L)
        assertAuthFailure(result, FptnEngine.FPTN_AUTH_TIMEOUT)
        verify(exactly = 1) { https.nativeDestroy(12L) }
    }

    @Test
    fun candidateRaceWithoutParentJobUsesFallbackDispatcherAndReleasesClient() = runBlocking {
        every { https.nativeCreate(any(), any(), any(), any(), any()) } returns 15L
        every { https.nativePost(any(), any(), any(), any()) } returns FptnNativeResponse(403, "", "")
        val finished = CompletableDeferred<Any>()
        val request: suspend () -> Any = {
            authenticate("authenticateCandidates", data.servers, data, "SNI", "", Long.MAX_VALUE, 10)
        }
        request.startCoroutine(
            Continuation(EmptyCoroutineContext) { result ->
                result.fold(finished::complete, finished::completeExceptionally)
            },
        )
        val result = withTimeout(10000L) { finished.await() }
        assertAuthFailure(result, FptnEngine.FPTN_TOKEN_REJECTED)
        verify(exactly = 1) { https.nativeDestroy(15L) }
    }

    @Test
    fun manualLoginThenStopReleasesBlockedReaderBeforeDestroyingNativeHandle() {
        checkReaderShutdown(releaseOnNativeStop = true)
    }

    @Test
    fun stopWaitsForCancelledReaderBeforeDestroyingNativeHandle() {
        checkReaderShutdown(releaseOnNativeStop = false)
    }

    private fun checkReaderShutdown(releaseOnNativeStop: Boolean) = withDecoder {
        val reading = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                if (!unblock.await(10, TimeUnit.SECONDS)) throw IOException("reader timed out")
                throw IOException("descriptor closed")
            }

            override fun close() = closed.countDown()
        }
        val io = mockk<FptnTunIo>()
        every { io.open(71) } returns FptnTunStreams(null, input, ByteArrayOutputStream())
        every { socket.libraryLoaded } returns true
        every { https.nativeCreate(any(), any(), any(), any(), any()) } returns 13L
        every { https.nativePost(any(), any(), any(), any()) } returns
            FptnNativeResponse(200, """{"access_token":"ok"}""", "")
        every { socket.nativeCreate(any(), any(), any(), any(), any(), any(), any(), any()) } returns 18L
        every { socket.nativeRun(18L) } returns true
        every { socket.nativeStop(18L) } answers {
            if (releaseOnNativeStop) {
                unblock.countDown()
                assertTrue(closed.await(10, TimeUnit.SECONDS))
            }
            true
        }
        val subject = FptnEngine(store, wsClient = socket, httpsClient = https, tunIo = io)
        val config = EngineConfig.Fptn(token(), autoSelect = false, selectedServerName = "A")
        assertIs<StartResult.Success>(subject.start(config, Upstream.None))
        try {
            assertEquals(TunAttachResult.Success, subject.attachTun(71))
            assertTrue(reading.await(10, TimeUnit.SECONDS))
        } finally {
            coroutineScope {
                val stopping = async(start = CoroutineStart.UNDISPATCHED) { subject.stop() }
                try {
                    if (!releaseOnNativeStop) {
                        verify(exactly = 0) { socket.nativeDestroy(18L) }
                    }
                } finally {
                    unblock.countDown()
                }
                stopping.await()
                assertEquals(0L, closed.count)
            }
        }
        verify(exactly = 1) { socket.nativeDestroy(18L) }
        verify(exactly = 0) { socket.nativeSend(any(), any(), any()) }
        assertIs<TunAttachResult.Failure>(subject.attachTun(71))
    }
}
