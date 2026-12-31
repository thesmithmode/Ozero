package ru.ozero.desktop

import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.fptn.DesktopFptnEgressTarget
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnRunnerSession
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.routing.RoutePlan

@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainIsolatedPolicyTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["retrieved", "unavailable", "cancelled", "superseded"])
    fun metadataAvailabilityDoesNotChangeVerifiedPolicyOwnership(expected: String) {
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            linuxPolicyProbeDoesNotStartAnUnboundMetadataLookup(expected)
            return
        }
        metadataAvailabilityDoesNotChangeVerifiedPolicyOwnership(expected, auto = false)
    }

    @ParameterizedTest
    @ValueSource(strings = ["retrieved", "unavailable", "cancelled", "superseded"])
    fun `Auto on Windows retains policy ownership across metadata outcomes`(expected: String) {
        assumeTrue(OS.current() == OS.WINDOWS)
        metadataAvailabilityDoesNotChangeVerifiedPolicyOwnership(expected, auto = true)
    }

    private fun metadataAvailabilityDoesNotChangeVerifiedPolicyOwnership(expected: String, auto: Boolean) {
        saveLocalFptnToken()
        val preferences = if (auto) {
            DesktopUserPreferences(engineAutoPriority = listOf("FPTN"))
        } else {
            DesktopUserPreferences(manualEngineId = "FPTN")
        }
        DesktopPreferencesStore().save(preferences)
        val traffic = DesktopTrafficStatsStore()
        val events = CopyOnWriteArrayList<String>()
        val policy = desktopPolicyTestStore()
        val runtime = DesktopPolicyRuntime(policy) { desktopPolicyRuntimeFakeRunner(home.resolve("policy"), events) }
        val fptn = offlineFptn(home, events)
        val calls = AtomicInteger()
        val release = CountDownLatch(1)
        val cancelled = CompletableFuture<Boolean>()
        val client = metadataClient(expected, calls, release, cancelled)
        val fixture = DesktopAppTestFixture(
            home, policy, trafficStatsStore = traffic, policyRuntime = runtime, fptnConnection = fptn,
        )
        fixture.use {
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content()
                }
                settle()
                runOnIdle {
                    data.rememberedAppState().physicalNetwork = { listOf("fixture-network") }
                    val provider = data.rememberedAppState().desktopIpInfoProvider
                    val field = DesktopIpInfoProvider::class.java.getDeclaredField("client")
                    field.isAccessible = true
                    field.set(provider, client)
                    check(field.get(provider) === client)
                }
                click(onNodeWithContentDescription("Подключить VPN"))
                val replacement = Job()
                try {
                    awaitState { calls.get() > 0 }
                    if (expected == "superseded") {
                        assertSupersededMetadata(data, replacement, release)
                    } else if (expected != "cancelled") {
                        awaitState { fixture.logStore.readRecent().any { "Connection IP metadata $expected" in it } }
                    }
                    assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
                    assertEquals("fptn", runtime.snapshot().engineId)
                    awaitState { traffic.load().singleOrNull()?.status == DesktopSessionStatus.RUNNING }
                    awaitState { onAllNodesWithContentDescription("Отключить VPN").fetchSemanticsNodes().isNotEmpty() }
                    click(onNodeWithContentDescription("Отключить VPN"))
                    if (expected == "superseded") assertTrue(replacement.isCancelled)
                } finally {
                    release.countDown()
                    replacement.cancel()
                }
                if (expected == "cancelled") {
                    assertTrue(cancelled.get(5, TimeUnit.SECONDS))
                    awaitState { client.dispatcher.runningCallsCount() == 0 }
                    assertTrue(fixture.logStore.readRecent().none { "Connection IP metadata" in it })
                }
                awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED }
                awaitState { traffic.load().singleOrNull()?.status == DesktopSessionStatus.DISCONNECTED }
                assertEquals(DesktopVpnController.State.STOPPED, fptn.snapshot().state)
            }
        }
        assertMetadataCleanup(events)
    }

    private fun assertMetadataCleanup(events: List<String>) {
        assertEquals(1, events.count { it == "process:stop" })
        assertEquals(1, events.count { it == "egress:routes" })
        assertEquals(1, events.count { it == "egress:tun" })
        assertEquals(1, events.count { it == "routes:close" })
        assertTrue(events.indexOf("routes:close") < events.indexOf("egress:tun"))
    }

    private fun ComposeUiTest.assertSupersededMetadata(
        data: CompositionData,
        replacement: Job,
        release: CountDownLatch,
    ) {
        val state = runOnIdle { data.rememberedAppState() }
        val old = runOnIdle {
            state.desktopIpMetadataRequestGeneration.incrementAndGet()
            checkNotNull(
                state.desktopIpMetadataLookup.getAndSet(DesktopIpMetadataLookup(replacement, "FPTN"))?.job,
            )
        }
        release.countDown()
        awaitState { old.isCompleted }
        assertSame(replacement, state.desktopIpMetadataLookup.get()?.job)
        assertEquals("FPTN", state.desktopIpMetadataLookup.get()?.engineId)
        assertNull(state.desktopConnectionIpMetadata)
    }

    private fun metadataClient(
        expected: String,
        calls: AtomicInteger,
        release: CountDownLatch,
        cancelled: CompletableFuture<Boolean>,
    ): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        calls.incrementAndGet()
        if (expected == "cancelled" || expected == "superseded") {
            check(release.await(15, TimeUnit.SECONDS))
            cancelled.complete(chain.call().isCanceled())
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(if (expected == "unavailable") 503 else 200).message("offline fixture")
            .body("""{"ip":"192.0.2.2","city":"Test","country_code":"de"}""".toResponseBody())
            .build()
    }.build()

    private fun linuxPolicyProbeDoesNotStartAnUnboundMetadataLookup(expected: String) {
        saveLocalFptnToken()
        DesktopPreferencesStore().save(DesktopUserPreferences(engineAutoPriority = listOf("FPTN")))
        val events = CopyOnWriteArrayList<String>()
        val policy = desktopPolicyTestStore()
        val runtime = DesktopPolicyRuntime(policy) { desktopPolicyRuntimeFakeRunner(home.resolve("policy"), events) }
        val fixture = DesktopAppTestFixture(
            home, policy, policyRuntime = runtime, fptnConnection = offlineFptn(home, events),
        )
        val requests = AtomicInteger()
        val probes = AtomicInteger()
        val finished = AtomicBoolean(false)
        val answer = CompletableDeferred<LinuxPolicyProbeResult>()
        val probe = DesktopPolicyProbe {
            // A recheck on the new network cannot reuse the old network's deferred answer.
            if (probes.incrementAndGet() > 1 && expected == "superseded") awaitCancellation()
            try {
                answer.await()
            } finally {
                finished.set(true)
            }
        }
        fixture.use {
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content(policyProbe = probe)
                }
                settle()
                val state = runOnIdle { data.rememberedAppState() }
                runOnIdle {
                    forbidUnboundMetadataLookup(state, requests)
                }
                click(onNodeWithContentDescription("Подключить VPN"))
                awaitState { probes.get() == 1 }
                awaitLinuxProbeHome(state, DesktopHomeAccess.Checking)
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
                val info = DesktopIpInfo("192.0.2.2", "Test", "DE", null)
                when (expected) {
                    "retrieved" -> answer.complete(LinuxPolicyProbeResult.Verified(info))
                    "unavailable" -> answer.complete(LinuxPolicyProbeResult.Unavailable("Нет DNS proof"))
                    "superseded" -> {
                        runtime.networkChanged()
                        answer.complete(LinuxPolicyProbeResult.Verified(info))
                    }
                    "cancelled" -> click(onNodeWithContentDescription("Отменить подключение"))
                }
                if (expected != "cancelled") {
                    awaitState { runtime.currentPolicySession?.probeResult != null }
                    val wanted = if (expected == "retrieved") {
                        DesktopVpnController.State.VERIFIED
                    } else {
                        DesktopVpnController.State.ACTIVE_UNVERIFIED
                    }
                    assertEquals(wanted, runtime.snapshot().state)
                    when (expected) {
                        "retrieved" -> awaitMessage("192.0.2.2")
                        "superseded" -> awaitLinuxProbeHome(state, DesktopHomeAccess.Recovering)
                        "unavailable" -> awaitLinuxProbeHome(state, DesktopHomeAccess.Unconfirmed)
                    }
                    if (expected != "retrieved") onNodeWithText("192.0.2.2").assertDoesNotExist()
                    click(onNodeWithContentDescription("Отключить VPN"))
                }
                awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED && finished.get() }
                assertEquals(0, requests.get())
                assertNull(runtime.currentPolicySession)
            }
        }
        assertEquals(1, events.count { it == "process:stop" })
        assertEquals(1, events.count { it == "routes:close" })
        assertEquals(1, events.count { it == "egress:tun" })
    }

    private fun forbidUnboundMetadataLookup(state: DesktopAppState, requests: AtomicInteger) {
        state.physicalNetwork = { listOf("fixture-network") }
        val provider = state.desktopIpInfoProvider
        val field = DesktopIpInfoProvider::class.java.getDeclaredField("client")
        field.isAccessible = true
        field.set(
            provider,
            OkHttpClient.Builder().addInterceptor {
                requests.incrementAndGet()
                throw java.io.IOException("Unbound metadata lookup is forbidden")
            }.build(),
        )
    }

    private fun ComposeUiTest.awaitLinuxProbeHome(state: DesktopAppState, expected: DesktopHomeAccess) {
        // Checking and Unconfirmed share a title. The session labels aren't rendered on Home.
        val action = if (expected == DesktopHomeAccess.Checking) "Отменить подключение" else "Отключить VPN"
        val title = if (expected == DesktopHomeAccess.Recovering) "Переподключение…" else "Подключение…"
        awaitState {
            val access = runOnUiThread {
                state.homeAccess(state.policyRuntime.currentPolicySession?.probeResult, state.takeoverBaseline.value)
            }
            access == expected &&
                onAllNodesWithContentDescription(action).fetchSemanticsNodes().isNotEmpty() &&
                onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Подключено").assertDoesNotExist()
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX)
    @ValueSource(strings = ["verified", "unavailable", "failed", "cancelled"])
    fun `Auto waits for Linux route evidence and never starts a second metadata request`(expected: String) {
        saveLocalFptnToken()
        DesktopPreferencesStore().save(DesktopUserPreferences(engineAutoPriority = listOf("FPTN")))
        val events = CopyOnWriteArrayList<String>()
        val policy = desktopPolicyTestStore()
        val runtime = DesktopPolicyRuntime(policy) { desktopPolicyRuntimeFakeRunner(home.resolve("policy"), events) }
        val fptn = offlineFptn(home, events)
        val probes = AtomicInteger()
        val lookups = AtomicInteger()
        val answer = CompletableDeferred<LinuxPolicyProbeResult>()
        val probe = DesktopPolicyProbe { session ->
            assertEquals("fptn", session.engineId)
            assertEquals(policy.load(), session.policy)
            probes.incrementAndGet()
            answer.await()
        }
        val fixture = DesktopAppTestFixture(home, policy, policyRuntime = runtime, fptnConnection = fptn)
        fixture.use {
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content(policyProbe = probe)
                }
                settle()
                val state = runOnIdle { data.rememberedAppState() }
                runOnIdle {
                    state.physicalNetwork = { listOf("fixture-network") }
                    val provider = state.desktopIpInfoProvider
                    val field = DesktopIpInfoProvider::class.java.getDeclaredField("client")
                    field.isAccessible = true
                    val client = OkHttpClient.Builder().addInterceptor {
                        lookups.incrementAndGet()
                        throw java.io.IOException("No unbound metadata lookup is allowed")
                    }.build()
                    field.set(provider, client)
                    check(field.get(provider) === client)
                }
                click(onNodeWithContentDescription("Подключить VPN"))
                awaitState { probes.get() == 1 }
                awaitLinuxProbeHome(state, DesktopHomeAccess.Checking)
                settle()
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
                assertEquals(1, probes.get())
                assertEquals(0, lookups.get())
                assertFalse(answer.isCompleted)
                onNodeWithText("Подключено").assertDoesNotExist()
                val info = DesktopIpInfo("192.0.2.7", null, null, null)
                finishLinuxAutoProbe(expected, answer, info, state, fixture)
                awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED }
                assertNull(runtime.currentPolicySession)
                answer.complete(LinuxPolicyProbeResult.Verified(info))
                val finalStatus = if (expected == "failed") "Ошибка" else "Отключено"
                awaitMessage(finalStatus)
                settle()
                onNodeWithText(finalStatus).assertExists()
                onNodeWithText(if (expected == "failed") "Отключено" else "Ошибка").assertDoesNotExist()
                assertFalse(runtime.snapshot().operationPending)
                onNodeWithText("192.0.2.7").assertDoesNotExist()
                assertEquals(0, lookups.get())
                assertEquals(1, probes.get())
            }
        }
        assertEquals(1, events.count { it == "routes:close" })
        assertEquals(1, events.count { it == "egress:tun" })
    }

    private fun ComposeUiTest.finishLinuxAutoProbe(
        expected: String,
        answer: CompletableDeferred<LinuxPolicyProbeResult>,
        info: DesktopIpInfo,
        state: DesktopAppState,
        fixture: DesktopAppTestFixture,
    ) {
        when (expected) {
            "verified" -> {
                answer.complete(LinuxPolicyProbeResult.Verified(info))
                awaitMessage("192.0.2.7")
                settle()
                onNodeWithText("Подключено").assertExists()
                onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertTextEquals("FPTN")
                click(onNodeWithContentDescription("Отключить VPN"))
            }
            "unavailable" -> {
                answer.complete(LinuxPolicyProbeResult.Unavailable("Сервис временно недоступен."))
                awaitLinuxProbeHome(state, DesktopHomeAccess.Unconfirmed)
                settle()
                onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertTextEquals("FPTN")
                onNodeWithText("Подключено").assertDoesNotExist()
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, state.policyRuntime.snapshot().state)
                click(onNodeWithContentDescription("Отключить VPN"))
            }
            "failed" -> {
                answer.complete(LinuxPolicyProbeResult.Failed("Сбой проверки DNS"))
                awaitState {
                    fixture.logStore.readRecent().any { "Не удалось подключиться: Сбой проверки DNS" in it }
                }
            }
            "cancelled" -> click(onNodeWithContentDescription("Отменить подключение"))
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Auto on Windows connects and releases policy ownership`() {
        saveLocalFptnToken()
        DesktopPreferencesStore().save(DesktopUserPreferences(engineAutoPriority = listOf("FPTN")))
        val events = CopyOnWriteArrayList<String>()
        val policy = desktopPolicyTestStore()
        val runtime = DesktopPolicyRuntime(policy) { desktopPolicyRuntimeFakeRunner(home.resolve("policy"), events) }
        val fptn = offlineFptn(home, events)
        val lookups = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            lookups.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("offline fixture")
                .body("""{"ip":"192.0.2.7","city":"Test","country_code":"de"}""".toResponseBody())
                .build()
        }.build()
        DesktopAppTestFixture(home, policy, policyRuntime = runtime, fptnConnection = fptn).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content()
                }
                settle()
                runOnIdle {
                    data.rememberedAppState().physicalNetwork = { listOf("fixture-network") }
                    val provider = data.rememberedAppState().desktopIpInfoProvider
                    val field = DesktopIpInfoProvider::class.java.getDeclaredField("client")
                    field.isAccessible = true
                    field.set(provider, client)
                    check(field.get(provider) === client)
                }
                click(onNodeWithContentDescription("Подключить VPN"))
                awaitState { runtime.snapshot().state == DesktopVpnController.State.VERIFIED && lookups.get() == 1 }
                awaitState { onAllNodesWithContentDescription("Отключить VPN").fetchSemanticsNodes().isNotEmpty() }
                assertEquals("fptn", runtime.snapshot().engineId)
                click(onNodeWithContentDescription("Отключить VPN"))
                awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED }
                assertNull(runtime.currentPolicySession)
                assertFalse(runtime.snapshot().operationPending)
                assertEquals(1, lookups.get())
            }
        }
        assertEquals(1, events.count { it == "routes:close" })
        assertEquals(1, events.count { it == "egress:tun" })
    }
}

@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainIsolatedHandoverPolicyTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @EnabledOnOs(OS.LINUX)
    @ValueSource(
        strings = [
            "consent", "manual-retry", "manual-engine", "cancel", "cleanup-pending", "restore-start", "restore-probe",
            "changed-route", "new-owner", "second-conflict", "last-candidate", "restore-unknown",
            "auto-karing-fallback",
            "manual-karing-unreachable", "manual-karing-verified", "manual-karing-ambiguous",
            "manual-karing-partial", "manual-karing-cancel", "manual-karing-cleanup", "manual-karing-prompt-replaced",
        ],
    )
    fun `handover preserves the original engine selection and probe rules`(scenario: String) {
        saveLocalFptnToken()
        val events = CopyOnWriteArrayList<String>()
        val probeEntered = AtomicBoolean(false)
        val probeRelease = CompletableDeferred<Unit>()
        val policy = desktopPolicyTestStore()
        val other = DesktopVpnRouteOwner("tun1", "Other", 8)
        val runtime = DesktopPolicyRuntime(policy) {
            if (scenario == "second-conflict" && "probe:warp" in events) {
                throw LinuxHelperBrokerException(
                    "Conflict",
                    errorCode = "ROUTE_CONFLICT",
                    conflictInterface = other.interfaceName,
                    conflictOwner = other.displayName,
                    handoverManager = "systemd-openvpn",
                )
            }
            desktopPolicyRuntimeFakeRunner(home.resolve("policy"), events)
        }
        val warp = conflictingWarp(scenario, events)
        val karing = handoverUsesKaring(scenario)
        val route = if (karing) testHandoverRoute.copy(displayName = "karing") else testHandoverRoute
        val fixture = DesktopAppTestFixture(
            home, policy, warpConnection = warp, policyRuntime = runtime, fptnConnection = offlineFptn(home, events),
        )
        val state = fixture.contentState().apply {
            physicalNetwork = { listOf("fixture-network") }
            val slot = localWarpSlot("Offline")
            warpProfiles = listOf(slot)
            preferredWarpProfileId = slot.id
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            userPreferences = userPreferences.copy(
                manualEngineId = "WARP".takeIf { scenario == "manual-engine" || scenario.startsWith("manual-karing-") },
                engineAutoPriority = if (scenario == "last-candidate") {
                    listOf("WARP")
                } else {
                    listOf("SINGBOX", "WARP", "URNETWORK", "FPTN")
                },
                urNetworkTermsAccepted = false,
            )
            takeoverRouteSnapshot = {
                val replaced = scenario == "second-conflict" && "probe:warp" in events
                setOf(if (replaced) other else route)
            }
            karingHandover = failingKaringRestore(
                events,
                route = route,
                isKaring = karing,
                unknownAfterProbe = scenario == "restore-unknown",
                restoreSucceeds = scenario.startsWith("manual-karing-"),
            )
            policyProbe = handoverProbe(scenario, events, probeEntered, probeRelease)
        }
        fixture.use {
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent {
                    state.coroutineScope = rememberCoroutineScope()
                    state.HandoverPromptDialog()
                }
                resolveConflict(state, scenario, probeEntered, probeRelease, events)
                assertHandoverResult(state, events, scenario)
                assertAttemptEvidence(fixture.logStore, scenario)
            }
        }
    }

    private fun handoverProbe(
        scenario: String,
        events: MutableList<String>,
        probeEntered: AtomicBoolean,
        probeRelease: CompletableDeferred<Unit>,
    ) = DesktopPolicyProbe { session ->
        events += "probe:${session.engineId}"
        if (scenario in setOf("cancel", "manual-karing-cancel", "manual-karing-prompt-replaced")) {
            probeEntered.set(true)
            withContext(NonCancellable) { probeRelease.await() }
        }
        if (
            session.engineId == "fptn" &&
            scenario in setOf("restore-start", "restore-probe", "restore-unknown")
        ) {
            LinuxPolicyProbeResult.Unavailable(
                "FPTN unreachable", LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE,
            )
        } else if (session.engineId == "warp" &&
            scenario !in setOf("manual-karing-verified", "manual-karing-cancel", "cancel")
        ) {
            val kind = when (scenario) {
                "manual-karing-ambiguous" -> LinuxPolicyProbeResult.UnavailableKind.REGIONAL_RULE_AMBIGUOUS
                "manual-karing-partial" -> LinuxPolicyProbeResult.UnavailableKind.TUNNEL_TRAFFIC_CONFIRMED
                else -> LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE
            }
            LinuxPolicyProbeResult.Unavailable("Unreachable", kind)
        } else {
            LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.7", null, null, null))
        }
    }

    private fun ComposeUiTest.assertAttemptEvidence(log: DesktopLogStore, scenario: String) {
        val expected = when (scenario) {
            "manual-karing-cancel" -> "cancelled"
            "manual-karing-unreachable" -> "failed"
            "manual-karing-verified" -> "completed"
            else -> return
        }
        var attempt = ""
        var run = ""
        awaitState {
            val lines = log.readRecent()
            val released = lines.lastOrNull {
                "engineId=WARP" in it && "subject=karing status=confirmed" in it
            }
            if (released != null) {
                attempt = released.substringAfter("attempt=").substringBefore(' ')
                run = released.substringAfter("run=").substringBefore(' ')
            }
            val related = lines.filter { "attempt=$attempt " in it && "run=$run " in it }
            val identified = attempt.isNotEmpty() && run.isNotEmpty()
            val proofComplete = related.any { "subject=https " in it } &&
                related.any { "subject=restore " in it }
            val terminal = related.any { "connect phase=" in it && "outcome=$expected" in it }
            val cancellationRecorded = expected != "cancelled" || related.any { "outcome=cancel_requested" in it }
            identified && proofComplete && terminal && cancellationRecorded
        }
        val related = log.readRecent().filter { "attempt=$attempt " in it && "run=$run " in it }
        assertFinalAttemptEvidence(related, expected)
    }

    private fun assertFinalAttemptEvidence(related: List<String>, expected: String) {
        if (expected == "completed") {
            assertTrue(related.any { "subject=https status=confirmed" in it })
            assertTrue(related.any { "subject=restore status=finish_skipped" in it })
        } else {
            assertTrue(related.none { "subject=https status=confirmed" in it })
            assertTrue(related.any { "subject=restore status=finish_skipped" in it })
            if (expected == "cancelled") {
                assertTrue(related.any { "outcome=cancel_requested" in it })
            }
        }
    }

    private fun ComposeUiTest.resolveConflict(
        state: DesktopAppState,
        scenario: String,
        probeEntered: AtomicBoolean,
        probeRelease: CompletableDeferred<Unit>,
        events: List<String>,
    ) {
        settle()
        runOnIdle { state.connectDesktopEngine() }
        awaitState { !state.autoConnectPending && state.handoverPrompt != null }
        assertEquals(listOf("request:false"), events.filter { it.startsWith("request:") })
        assertTrue(events.none { it.startsWith("karing:") })
        assertFalse("preflight:confirmed" in events)
        val expected = when (scenario) {
            "manual-engine", "manual-karing-unreachable", "manual-karing-verified", "manual-karing-ambiguous",
            "manual-karing-partial", "manual-karing-cancel", "manual-karing-cleanup",
            "manual-karing-prompt-replaced" -> null
            "last-candidate" -> listOf("WARP")
            else -> listOf("WARP", "URNETWORK", "FPTN")
        }
        assertEquals(expected, state.handoverPrompt?.remainingAutoPriority)
        runOnIdle {
            if (scenario == "changed-route") {
                state.takeoverRouteSnapshot = { setOf(testHandoverRoute.copy(interfaceIndex = 8)) }
            }
            if (scenario == "new-owner") {
                state.switchSessionsByOwner["CONNECTION"] = DesktopEngineSwitch.Session(
                    readState = { DesktopVpnController.State.VERIFIED },
                    cancelStart = { error("Unexpected cancellation") },
                    stop = { error("Unexpected replacement") },
                )
            }
        }
        val action = if (scenario == "manual-retry") "Повторить" else "Отключить и продолжить"
        awaitMessage(action)
        click(action)
        if (scenario == "cancel" || scenario == "manual-karing-cancel") {
            try {
                awaitState { probeEntered.get() }
                awaitMessage("Отменить подключение")
                click("Отменить подключение")
                awaitMessage("Отмена…")
                onNodeWithText("Отмена…").assertIsNotEnabled()
                assertTrue(state.handoverRetryInProgress)
                awaitState { state.engineSwitch.isCurrentAttemptCancelled("WARP") }
            } finally {
                probeRelease.complete(Unit)
            }
        } else if (scenario == "manual-karing-prompt-replaced") {
            try {
                awaitState { probeEntered.get() }
                val replacement = checkNotNull(state.handoverPrompt).copy(interfaceName = "tun-replacement")
                runOnIdle {
                    state.handoverPrompt = replacement
                    state.handoverRetryInProgress = false
                }
                probeRelease.complete(Unit)
                awaitState { "warp:close" in events }
                settle()
                assertSame(replacement, state.handoverPrompt)
            } finally {
                probeRelease.complete(Unit)
            }
        }
        awaitState { !state.autoConnectPending && !state.handoverRetryInProgress }
        settle()
    }

    private fun failingKaringRestore(
        events: MutableList<String>,
        route: DesktopVpnRouteOwner,
        isKaring: Boolean,
        unknownAfterProbe: Boolean,
        restoreSucceeds: Boolean = false,
    ): KaringHandover {
        val active = AtomicBoolean(true)
        return KaringHandover(
            // Before the conflict the owner cannot yet be verified; retry can confirm it.
            linuxPreflight = {
                route.takeIf { isKaring && active.get() && "request:false" in events }
                    ?.also { events += "preflight:confirmed" }
            },
            snapshot = {
                when {
                    active.get() -> setOf(route)
                    unknownAfterProbe && "probe:warp" in events -> null
                    else -> emptySet()
                }
            },
            send = { connect ->
                events += "karing:$connect"
                active.set(connect && restoreSucceeds)
                !connect || restoreSucceeds
            },
            windows = { false },
            pause = {},
        )
    }

    private fun conflictingWarp(scenario: String, events: MutableList<String>): DesktopWarpConnection {
        val attempts = AtomicInteger()
        val cleanupAttempts = AtomicInteger()
        val karing = handoverUsesKaring(scenario)
        val conflict = LinuxHelperBrokerException(
            "Conflict",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "tun0",
            conflictOwner = if (karing) "karing" else "Office",
            handoverManager = when {
                karing -> "karing"
                scenario == "manual-retry" -> "manual"
                else -> "network-manager"
            },
        )
        return DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, consent ->
                events += "request:$consent"
                when {
                    attempts.incrementAndGet() == 1 -> DesktopWarpConnection.StartupOutcome.Failed(conflict)
                    scenario == "restore-start" -> DesktopWarpConnection.StartupOutcome.Failed(
                        java.io.IOException("Offline"),
                    )
                    scenario == "cleanup-pending" ->
                        DesktopWarpConnection.StartupOutcome.Failed(conflict, AutoCloseable { events += "cleanup" })
                    else -> DesktopWarpConnection.StartupOutcome.Started(
                        session = AutoCloseable {
                            events += "warp:close"
                            if (scenario == "manual-karing-cleanup" && cleanupAttempts.incrementAndGet() == 1) {
                                throw java.io.IOException("cleanup pending")
                            }
                        },
                        interfaceName = "ozero-test",
                        upstreamHosts = listOf("198.51.100.11"),
                        peerHandshakeConfirmed = true,
                    )
                }
            },
        )
    }

    private fun assertHandoverResult(state: DesktopAppState, events: List<String>, scenario: String) {
        val runtime = state.policyRuntime
        val probes = events.filter { it.startsWith("probe:") }
        assertHandoverCommands(events, scenario)
        when (scenario) {
            "last-candidate" -> {
                assertEquals(listOf("probe:warp"), probes)
                assertNull(runtime.currentPolicySession)
                assertTrue(state.homeFailureCleanupComplete)
                assertEquals("Unreachable", state.handoverRetryError)
            }
            "changed-route", "new-owner" -> {
                val expected = if (scenario == "new-owner") "состояние сеанса изменилось" else "VPN изменился"
                assertTrue(state.handoverRetryError?.contains(expected) == true)
                assertTrue(probes.isEmpty())
            }
            "second-conflict" -> {
                assertNull(runtime.currentPolicySession)
                assertEquals(listOf("probe:warp"), probes)
                assertEquals("tun1", state.handoverPrompt?.interfaceName)
                assertEquals(listOf("FPTN"), state.handoverPrompt?.remainingAutoPriority)
            }
            "restore-start", "restore-probe", "restore-unknown" -> {
                assertRestoreFailure(state, events, probes, scenario)
            }
            "manual-karing-unreachable", "manual-karing-cancel" -> {
                assertEquals(listOf("probe:warp"), probes)
                assertNull(runtime.currentPolicySession)
                assertTrue(events.indexOf("routes:close") in 0 until events.indexOf("warp:close"))
                assertFalse("karing:true" in events)
            }
            "manual-karing-prompt-replaced" -> {
                assertEquals("tun-replacement", state.handoverPrompt?.interfaceName)
                assertEquals(listOf("probe:warp"), probes)
                assertNull(runtime.currentPolicySession)
            }
            "manual-karing-cleanup" -> {
                assertEquals(listOf("probe:warp"), probes)
                assertTrue(state.warpConnection.snapshot().sessionPresent)
                assertFalse(state.homeFailureCleanupComplete)
                assertFalse("karing:true" in events)
            }
            "manual-karing-verified" -> {
                assertEquals(listOf("probe:warp"), probes)
                assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            }
            "manual-karing-ambiguous", "manual-karing-partial" -> {
                assertEquals(listOf("probe:warp"), probes)
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            }
            "manual-engine" -> {
                assertNull(state.handoverPrompt)
                assertEquals(listOf("probe:warp"), probes)
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            }
            "cancel" -> {
                assertEquals("Подключение отменено.", state.handoverRetryError)
                assertNull(runtime.currentPolicySession)
                assertEquals(listOf("probe:warp"), probes)
            }
            "cleanup-pending" -> {
                assertTrue(state.warpConnection.snapshot().sessionPresent)
                assertTrue(probes.isEmpty())
                assertNull(runtime.currentPolicySession)
            }
            else -> {
                assertNull(state.handoverPrompt)
                assertEquals(listOf("probe:warp", "probe:fptn"), probes)
                assertTrue(events.indexOf("routes:close") in 0 until events.indexOf("warp:close"))
                assertTrue(events.indexOf("warp:close") < events.indexOf("probe:fptn"))
                assertEquals("fptn", runtime.currentPolicySession?.engineId)
                assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            }
        }
    }

    private fun assertHandoverCommands(events: List<String>, scenario: String) {
        val karing =
            scenario.startsWith("restore-") ||
                scenario.startsWith("manual-karing-") ||
                scenario == "auto-karing-fallback"
        val helperConsent = scenario != "manual-retry" && !karing
        val blocked = scenario == "changed-route" || scenario == "new-owner"
        val requests = events.filter { it.startsWith("request:") }
        assertEquals(
            if (blocked) listOf("request:false") else listOf("request:false", "request:$helperConsent"),
            requests,
            handoverCounts(requests, "request"),
        )
        val expectedCommands = if (karing) listOf("karing:false") else emptyList()
        val commands = events.filter { it.startsWith("karing:") }
        assertEquals(expectedCommands, commands, handoverCounts(commands, "karing"))
        assertHandoverPreflight(events, karing)
        if (karing) {
            val release = events.indexOf("karing:false")
            assertTrue(events.indexOf("request:false") in 0 until release)
            assertTrue(release < events.lastIndexOf("request:false"))
        }
    }

    private fun assertHandoverPreflight(events: List<String>, karing: Boolean) {
        val firstConfirmation = events.indexOf("preflight:confirmed")
        if (karing) {
            assertTrue(firstConfirmation > events.indexOf("request:false"))
            assertTrue(firstConfirmation < events.indexOf("karing:false"))
        } else {
            assertEquals(-1, firstConfirmation)
        }
    }

    private fun assertRestoreFailure(
        state: DesktopAppState,
        events: List<String>,
        probes: List<String>,
        scenario: String,
    ) {
        assertEquals("FPTN unreachable", state.handoverRetryError)
        assertNull(state.policyRuntime.currentPolicySession)
        assertTrue(state.homeFailureCleanupComplete)
        assertEquals(
            if (scenario == "restore-start") listOf("probe:fptn") else listOf("probe:warp", "probe:fptn"),
            probes,
        )
        assertTrue("egress:routes" in events)
        assertTrue("egress:tun" in events)
        if (scenario != "restore-start") {
            assertTrue(events.indexOf("routes:close") in 0 until events.indexOf("warp:close"))
            assertTrue(events.indexOf("warp:close") < events.indexOf("probe:fptn"))
        }
    }

    private fun handoverCounts(events: List<String>, group: String): String {
        val falseCount = events.count { it == "$group:false" }.coerceAtMost(99)
        val trueCount = events.count { it == "$group:true" }.coerceAtMost(99)
        val otherCount = events.count { it != "$group:false" && it != "$group:true" }.coerceAtMost(99)
        return "OZERO_HANDOVER_COUNTS group=$group false=$falseCount true=$trueCount other=$otherCount"
    }
}

private fun handoverUsesKaring(scenario: String): Boolean =
    scenario.startsWith("restore-") || scenario.startsWith("manual-karing-") || scenario == "auto-karing-fallback"

internal fun offlineFptn(home: Path, events: MutableList<String>): FptnDesktopConnection {
    val fptn = FptnDesktopConnection.forTesting(
        tunInterfaceExists = { true },
        resolveServerIpv4 = { "192.0.2.3" },
        runnerStarter = { _, _, _, _, mode ->
            check(mode == FptnDesktopConnection.RoutingMode.EGRESS_ONLY)
            val process = OfflineProcess()
            FptnRunnerSession(
                process, "".reader().buffered(), process.outputStream,
                AutoCloseable { events += "egress:routes" },
                AutoCloseable { events += "egress:tun" },
                Files.createTempDirectory(home, "bridge"),
                DesktopFptnEgressTarget(
                    RoutePlan.FPTN_WINDOWS_INTERFACE, listOf("10.0.0.2/32"), 1400,
                    listOf("192.0.2.3"), null, CompletableFuture.completedFuture(Unit),
                    CompletableFuture(), process::isAlive, { true },
                ),
            )
        },
    )
    return fptn
}

private class OfflineProcess : Process() {
    private val exit = CompletableFuture<Process>()
    override fun getOutputStream() = ByteArrayOutputStream()
    override fun getInputStream(): InputStream = InputStream.nullInputStream()
    override fun getErrorStream(): InputStream = InputStream.nullInputStream()
    override fun onExit() = exit
    override fun isAlive() = !exit.isDone
    override fun destroy() {
        exit.complete(this)
    }
    override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0
    override fun waitFor(): Int {
        destroy()
        return 0
    }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        destroy()
        return true
    }
}
