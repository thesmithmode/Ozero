package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopConnectActionsBoundaryTest : MainDesktopActionFixture() {
    private val fptnEntered = CountDownLatch(1)
    private val fptnRelease = CountDownLatch(1)
    private val urEntered = CountDownLatch(1)

    @Test
    fun `metadata publication rejects cancelled generations and never replaces another lookup`() = runBlocking {
        val published = AtomicReference<Job?>(null)
        var launched = 0
        val stale = launch(start = CoroutineStart.LAZY) { launched++ }
        assertFalse(publishDesktopIpLookup(stale, published, { false }, {}))
        assertTrue(stale.isCancelled)
        var current = true
        val cancelledDuringPublication = launch(start = CoroutineStart.LAZY) { launched++ }
        assertFalse(publishDesktopIpLookup(cancelledDuringPublication, published, { current }) { current = false })
        assertTrue(cancelledDuringPublication.isCancelled)
        assertNull(published.get())
        val existing = launch(start = CoroutineStart.LAZY) { launched++ }
        published.set(existing)
        val competing = launch(start = CoroutineStart.LAZY) { launched++ }
        assertFalse(publishDesktopIpLookup(competing, published, { true }, {}))
        assertTrue(published.get() === existing)
        assertTrue(competing.isCancelled)
        assertEquals(0, launched)
        existing.cancel()
    }

    override fun createFptnConnection() = FptnDesktopConnection(resolveServerIpv4 = {
        fptnEntered.countDown()
        check(fptnRelease.await(5, TimeUnit.SECONDS))
        throw IOException("offline resolver")
    })

    override fun createUrnetworkConnection() =
        UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home.resolve("urnetwork"), "desktop-test")) {
            urEntered.countDown()
            check(CountDownLatch(1).await(15, TimeUnit.SECONDS)) { "URnetwork cancellation timed out" }
            error("Unexpected continuation")
        }

    @ParameterizedTest
    @EnumSource(DesktopEngineOption::class)
    fun `idle cancellation leaves every engine stopped`(engine: DesktopEngineOption) {
        assertFalse(desktop.cancelEngineStart(engine.name))
        assertNull(desktop.activeEngineId)
    }

    @ParameterizedTest
    @CsvSource("false,false,false", "true,false,true", "false,true,true", "true,true,true")
    fun `cancellation signals both prepared egress and policy`(first: Boolean, second: Boolean, expected: Boolean) {
        val calls = mutableListOf<String>()
        val accepted = cancelDesktopStarts(
            {
                calls += "egress"
                first
            },
            {
                calls += "policy"
                second
            },
        )
        assertEquals(expected, accepted)
        assertEquals(listOf("egress", "policy"), calls)
    }

    @Test
    fun `cancel reaches the FPTN owner when no policy is starting`() {
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "192.0.2.1", 443, "fingerprint", null)
        val attempt = desktop.fptnConnection.connectEgressAsync(token, server, "example.org")
        try {
            assertTrue(fptnEntered.await(5, TimeUnit.SECONDS))
            assertTrue(desktop.cancelEngineStart("FPTN"))
        } finally {
            fptnRelease.countDown()
        }
        assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, attempt.get(5, TimeUnit.SECONDS))
        assertFalse(desktop.cancelEngineStart("FPTN"))
    }

    @Test
    fun `cancel reaches the URnetwork owner when no policy is starting`() {
        val attempt = CompletableFuture.supplyAsync { desktop.urNetworkConnection.connect(termsAccepted = true) }
        try {
            assertTrue(urEntered.await(5, TimeUnit.SECONDS))
            assertTrue(desktop.cancelEngineStart("URNETWORK"))
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CANCELLED, attempt.get(5, TimeUnit.SECONDS))
            assertFalse(desktop.cancelEngineStart("URNETWORK"))
        } finally {
            desktop.cancelEngineStart("URNETWORK")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["SINGBOX", "FPTN", "URNETWORK", "OPERA", "MASQUE", "BYEDPI"])
    fun `unconfigured attempts fail safely with and without handover consent`(id: String) {
        val expected = checkNotNull(desktop.karingStartupSetupFailure(id))
        for (consent in listOf(false, true)) {
            val result = desktop.startDesktopEngineAttempt(id, consent).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopEngineStartOutcome.Failed(true, expected), result)
            assertNull(desktop.policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `chained ByeDPI failure displays the policy state after a rejected switch`() {
        with(desktop) {
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "byedpi-singbox")
            runBlocking {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                var previousState = State.VERIFIED
                val session = DesktopEngineSwitch.Session(
                    readState = { previousState },
                    cancelStart = {},
                    stop = {
                        entered.complete(Unit)
                        release.await()
                        previousState = State.STOPPED
                    },
                )
                val held = async(start = CoroutineStart.UNDISPATCHED) {
                    engineSwitch.connect("held", listOf(session)) { DesktopEngineStartOutcome.Cancelled }
                }
                try {
                    withTimeout(5_000) { entered.await() }
                    connectByeDpi()
                    awaitUi { !byeDpiOperationPending && byeDpiFailure != null }
                    assertEquals(State.VERIFIED, byeDpiState)
                    assertEquals("Другое переключение уже выполняется.", byeDpiFailure)
                } finally {
                    release.complete(Unit)
                }
                assertEquals(DesktopEngineStartOutcome.Cancelled, held.await())
            }
        }
    }

    @Test
    fun `startup errors distinguish cancellation rejection and missing diagnostics`() {
        fun message(result: DesktopEngineStartOutcome?, failure: Throwable?) =
            engineStartError(result, failure, "fallback", "exception", "rejected", "cancelled")

        assertEquals("fallback", message(null, null))
        assertNull(message(DesktopEngineStartOutcome.Started, null))
        assertEquals("cancelled", message(DesktopEngineStartOutcome.Cancelled, null))
        assertEquals("rejected", message(DesktopEngineStartOutcome.Rejected, null))
        assertEquals("detail", message(DesktopEngineStartOutcome.Failed(true, "detail"), null))
        assertEquals("cancelled", message(null, CompletionException(ExecutionException(CancellationException()))))
        assertEquals("offline", message(null, IOException("offline")))
        assertEquals("exception", message(null, IOException()))
    }

    @Test
    fun `system VPN is required for policy engines and Linux full tunnel ByeDPI only`() {
        assertTrue(requiresDesktopSystemVpn("SINGBOX", "singbox", false, false))
        assertTrue(requiresDesktopSystemVpn("BYEDPI", null, true, true))
        assertFalse(requiresDesktopSystemVpn("BYEDPI", null, false, true))
        assertFalse(requiresDesktopSystemVpn("BYEDPI", null, true, false))
        assertFalse(requiresDesktopSystemVpn("OTHER", null, true, true))
    }
}
