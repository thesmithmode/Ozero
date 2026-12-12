package ru.ozero.desktop

import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.fptn.DesktopFptnEgressTarget
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnRunnerSession
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan

@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainIsolatedPolicyTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["retrieved", "unavailable", "cancelled"])
    fun metadataAvailabilityDoesNotChangeVerifiedPolicyOwnership(expected: String) {
        saveLocalFptnToken()
        val traffic = DesktopTrafficStatsStore()
        val events = CopyOnWriteArrayList<String>()
        val policy = DesktopRoutingPolicyStore()
        val runtime = DesktopPolicyRuntime(policy) { desktopPolicyRuntimeFakeRunner(home.resolve("policy"), events) }
        val fptn = FptnDesktopConnection(tunInterfaceExists = { true }, resolveServerIpv4 = { "192.0.2.3" })
        fptn.runnerStarterForTests = { _, _, _, _, mode ->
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
        }
        val calls = AtomicInteger()
        val release = CountDownLatch(1)
        val cancelled = CompletableFuture<Boolean>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            if (expected == "cancelled") {
                check(release.await(15, TimeUnit.SECONDS))
                cancelled.complete(chain.call().isCanceled())
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (expected == "unavailable") 503 else 200).message("offline fixture")
                .body("""{"ip":"192.0.2.2","city":"Test","country_code":"de"}""".toResponseBody())
                .build()
        }.build()
        val fixture = DesktopAppTestFixture(
            home, policy, trafficStatsStore = traffic, policyRuntime = runtime, fptnConnection = fptn,
        )
        fixture.use {
            fixture.navigationState.openHomeDestination(SettingsDestination.Fptn)
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content()
                }
                settle()
                runOnIdle {
                    val provider = data.rememberedObjects().filterIsInstance<DesktopIpInfoProvider>().distinct().single()
                    val field = DesktopIpInfoProvider::class.java.getDeclaredField("client")
                    field.isAccessible = true
                    field.set(provider, client)
                    check(field.get(provider) === client)
                }
                click("Подключить FPTN")
                try {
                    awaitState { calls.get() > 0 }
                    if (expected != "cancelled") {
                        awaitState { fixture.logStore.readRecent().any { "Connection IP metadata $expected" in it } }
                    }
                    assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
                    assertEquals("fptn", runtime.snapshot().engineId)
                    awaitState { traffic.load().singleOrNull()?.status == DesktopSessionStatus.RUNNING }
                    click("Отключить FPTN")
                } finally {
                    release.countDown()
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
        assertEquals(1, events.count { it == "process:stop" })
        assertEquals(1, events.count { it == "egress:routes" })
        assertEquals(1, events.count { it == "egress:tun" })
        assertEquals(1, events.count { it == "routes:close" })
        assertTrue(events.indexOf("routes:close") < events.indexOf("egress:tun"))
    }

    private class OfflineProcess : Process() {
        private val exit = CompletableFuture<Process>()
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun onExit() = exit
        override fun isAlive() = !exit.isDone
        override fun destroy() { exit.complete(this) }
        override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0
        override fun waitFor(): Int { destroy(); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean { destroy(); return true }
    }
}
