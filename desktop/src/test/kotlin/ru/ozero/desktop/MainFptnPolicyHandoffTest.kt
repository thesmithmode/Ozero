package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.engines.fptn.DesktopFptnEgressTarget
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnRunnerSession
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.desktop.vpn.routing.RoutePlan

internal fun saveLocalMasqueProfile(): MasqueProfile {
    val profile = MasqueProfile.parse(
        """{"private_key":"synthetic-private-key","endpoint_pub_key":"synthetic-public-key",""" +
            """"endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
            """"ipv6":"2001:db8::2","id":"synthetic-account","access_token":"synthetic-access-token"}""",
    )
    DesktopMasqueProfileStore().save(DesktopMasqueSettings(profile, MasqueTransport.H2))
    return profile
}

@OptIn(ExperimentalTestApi::class)
internal class MainFptnPolicyHandoffTest : MainOrchestrationFixture() {
    private val events = CopyOnWriteArrayList<String>()
    private val policy by lazy { desktopPolicyTestStore() }
    private val runtime by lazy {
        DesktopPolicyRuntime(policy) {
            events += "classifier"
            throw IOException("Ошибка запуска классификатора.")
        }
    }
    private val fptn by lazy {
        FptnDesktopConnection.forTesting(
            tunInterfaceExists = { true },
            resolveServerIpv4 = { "192.0.2.3" },
            runnerStarter = { _, _, _, _, mode ->
                check(mode == FptnDesktopConnection.RoutingMode.EGRESS_ONLY)
                events += "prepare"
                val process = BridgeProcess()
                FptnRunnerSession(
                    process, "".reader().buffered(), process.outputStream,
                    AutoCloseable { events += "routes" },
                    AutoCloseable { events += "tun" },
                    Files.createTempDirectory(home, "bridge"),
                    DesktopFptnEgressTarget(
                        RoutePlan.FPTN_WINDOWS_INTERFACE, listOf("10.0.0.2/32"), 1400,
                        listOf("192.0.2.3"), null, CompletableFuture.completedFuture(Unit),
                        CompletableFuture(), process::isAlive, { true },
                    ),
                )
            },
        )
    }

    @Test
    fun `missing default target closes the bridge before classifier startup`() {
        savePolicy("masque")
        verifyFailure(
            "Routing policy references unavailable live targets: masque. " +
                "Configure the referenced engine before connecting.",
        )
    }

    @Test
    fun `missing domain rule target closes the bridge before classifier startup`() {
        savePolicy("fptn", "masque")
        verifyFailure(
            "Routing policy references unavailable live targets: masque. " +
                "Configure the referenced engine before connecting.",
        )
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows rejects a WARP policy before preparing the FPTN bridge`() {
        savePolicy("warp")
        verifyFailure(
            "Windows не поддерживает WARP внутри пользовательских правил маршрутизации. " +
                "Уберите WARP из правил или выберите отдельный полный туннель WARP.",
            nativeStartExpected = false,
        )
    }

    @Test
    fun `conflicting profiles sharing a local port release FPTN before opening either proxy`() {
        savePolicy("singbox", "byedpi-singbox")
        verifyFailure(
            "The standalone Sing-box profile and Sing-box → ByeDPI chain share a fixed local SOCKS port " +
                "and cannot run together.",
        )
    }

    @Test
    fun `configured secondary engines are planned before a closed classifier rejects the transfer`() {
        val group = cachedSource("Primary")
        DesktopSubscriptionStore().save(listOf(group))
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                lastEngineId = "singbox",
                selectedServerId = "sb-${group.profiles.first().id}",
                operaServerAddress = "old.example,192.0.2.7:443",
            ),
        )
        saveLocalMasqueProfile()
        savePolicy("masque", "opera", "singbox")
        // Reject ownership before any of the secondary target factories can run.
        assertTrue(runtime.stopAndClose())
        verifyFailure("Протокол не запустился: состояние сеанса изменилось.")
    }

    @Test
    fun `classifier failure after transfer releases FPTN and reports the startup error`() {
        verifyFailure("Ошибка запуска классификатора.", classifierStarted = true)
    }

    private fun savePolicy(default: String, vararg engines: String) {
        val rules = engines.mapIndexed { index, engine ->
            DesktopRoutingRule(
                "rule$index", index, true,
                domains = listOf("host$index.example"),
                action = DesktopRoutingAction.ENGINE,
                engineId = engine,
            )
        }
        policy.save(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, rules, default))
    }

    private fun verifyFailure(
        message: String,
        classifierStarted: Boolean = false,
        nativeStartExpected: Boolean = true,
    ) {
        saveLocalFptnToken()
        val preferences = DesktopPreferencesStore()
        preferences.save(preferences.load().copy(manualEngineId = "FPTN"))
        val fixture = DesktopAppTestFixture(home, policy, policyRuntime = runtime, fptnConnection = fptn)
        app(fixture = fixture) {
            click(onNodeWithContentDescription("Подключить VPN"))
            try {
                awaitState { fixture.logStore.readRecent().any { message in it } }
            } catch (failure: TimeoutException) {
                val snapshot = fptn.snapshot()
                throw AssertionError(
                    "FPTN handoff timed out: state=${snapshot.state}, pending=${snapshot.operationPending}, " +
                        "prepare=${events.count { it == "prepare" }}, " +
                        "classifier=${events.count { it == "classifier" }}, " +
                        "routes=${events.count { it == "routes" }}, tun=${events.count { it == "tun" }}",
                    failure,
                )
            }
            awaitMessage("Ошибка")
            onNodeWithText("Ошибка").assertIsDisplayed()
            onNodeWithText(message).assertDoesNotExist()
            assertEquals(DesktopVpnController.State.STOPPED, fptn.snapshot().state)
            assertFalse(fptn.snapshot().operationPending)
        }
        val started = if (classifierStarted) listOf("prepare", "classifier") else listOf("prepare")
        assertEquals(
            if (nativeStartExpected) started + listOf("routes", "tun") else emptyList(),
            events.toList(),
        )
    }

    private class BridgeProcess : Process() {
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
}
