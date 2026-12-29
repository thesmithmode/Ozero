package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainConnectActionsTest : MainDesktopActionFixture() {
    @Test
    fun `manual WARP power action checks the saved MASQUE transport`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "WARP", warpTransportId = "MASQUE")
            connectDesktopEngine()
            assertTrue(profileError.orEmpty().contains("MASQUE"))
            assertEquals("WARP", userPreferences.manualEngineId)
        }
    }

    @Test
    fun `empty gfVPN reports missing input without leaving home for manual and auto connection`() {
        with(desktop) {
            assumeTrue(gfVpnController.supported)
            userPreferences = userPreferences.copy(manualEngineId = DesktopEngineOption.GFVPN.name, languageTag = "ru")
            navigationState.openTab(DesktopTab.Home)

            connectDesktopEngine()

            assertEquals(DesktopTab.Home, navigationState.selectedTabState.value)
            assertNull(navigationState.settingsDestinationState.value)
            assertTrue(profileError.orEmpty().contains("Добавьте ссылку"))
            assertFalse(autoConnectPending)

            autoConnectDesktopEngine()
            assertEquals(DesktopTab.Home, navigationState.selectedTabState.value)
            assertNull(navigationState.settingsDestinationState.value)
            assertTrue(profileError.orEmpty().contains("Добавьте ссылку"))
            assertFalse(autoConnectPending)
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows rejects a selective WARP profile before handover and checks the actual startup slot`() {
        val valid = localWarpSlot("Full")
        val config = valid.profile.config.copy(allowedIps = listOf("10.123.0.0/16"))
        val partial = valid.copy(id = "partial", name = "Partial", profile = valid.profile.withConfig(config))
        with(desktop) {
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            warpProfiles = listOf(partial)
            val reason = checkNotNull(desktopRoutingSetupFailure("WARP"))
            assertTrue(reason.contains("AllowedIPs"))
            assertEquals(reason, karingStartupSetupFailure("WARP"))
            val expected = DesktopEngineStartOutcome.Failed(true, reason)
            assertEquals(expected, startDesktopEngine("WARP").get(5, TimeUnit.SECONDS))
            warpProfiles = listOf(valid)
            assertNull(desktopRoutingSetupFailure("WARP"))
            assertEquals(expected, startIdleDesktopEngine("WARP", false, partial).get(5, TimeUnit.SECONDS))
            assertFalse(warpConnection.snapshot().sessionPresent)
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `WARP cannot register without runtime support or while another registration owns the job`() {
        with(desktop) {
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, warpRuntimeSupport.connectionUnavailableReason),
                startDesktopEngine("WARP").get(5, TimeUnit.SECONDS),
            )
            assertNull(warpFirstConnectCancellation.get())
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            val registration = Job()
            warpRegistrationJob = registration
            try {
                assertEquals(
                    DesktopEngineStartOutcome.Failed(true, "Регистрация WARP уже выполняется."),
                    startDesktopEngine("WARP").get(5, TimeUnit.SECONDS),
                )
                assertSame(registration, warpRegistrationJob)
                assertTrue(registration.isActive)
                assertNull(warpFirstConnectCancellation.get())
            } finally {
                registration.cancel()
            }
        }
    }

    @Test
    fun `per engine actions expose setup failures and release the pending flag`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            connectGfVpn()
            awaitUi { gfVpnError != null }
            val reason = if (gfVpnController.supported) {
                "Добавьте ссылку на сервер или подписку gfVPN перед подключением."
            } else {
                "gfVPN v2 на ПК пока доступен только в Linux x64 / Windows x64"
            }
            assertEquals(reason, gfVpnError)
            connectFptn()
            awaitUi { fptnConnectionError != null }
            assertEquals(null, fptnImportError)
            assertEquals("Импортируйте токен и выберите сервер FPTN перед подключением.", fptnConnectionError)
            userPreferences = userPreferences.copy(languageTag = "en")
            assertEquals("Import a token and select an FPTN server before connecting.", fptnConnectionError)
            connectByeDpi()
            awaitUi { !byeDpiOperationPending && byeDpiFailure != null }
            assertEquals("Offline ByeDPI", byeDpiFailure)
            assertEquals(State.STOPPED, byeDpiState)
            disconnectByeDpi()
            awaitUi { !byeDpiOperationPending }
            assertEquals(State.STOPPED, byeDpiState)
            assertNull(activeEngineId)
        }
    }

    @Test
    fun `duplicate connect clicks report rejection without taking ownership away from the original switch`() {
        desktop.userPreferences = desktop.userPreferences.copy(languageTag = "ru")
        val messages = mapOf(
            "GFVPN" to "Не удалось подключить gfVPN.",
            "FPTN" to "Другое переключение уже выполняется.",
            "BYEDPI" to "Другое переключение уже выполняется.",
        )
        for ((id, message) in messages) {
            val result = runBlocking {
                desktop.engineSwitch.connect(id, emptyList()) {
                    connect(id)
                    awaitUi { errorFor(id) != null }
                    assertEquals(message, desktop.errorFor(id))
                    DesktopEngineStartOutcome.Cancelled
                }
            }
            assertEquals(DesktopEngineStartOutcome.Cancelled, result)
            assertFalse(desktop.byeDpiOperationPending)
            assertNull(desktop.activeEngineId)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["GFVPN", "BYEDPI", "FPTN"])
    fun `failure to stop a previous session is propagated to the selected engine`(id: String) {
        desktop.switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
            readState = { State.VERIFIED },
            cancelStart = { error("Session already started") },
            stop = { throw IOException("offline cleanup failed ${fixturePosixPath("token.json")}?key=secret") },
        )
        connect(id)
        awaitUi { errorFor(id) != null }
        if (id == "GFVPN") {
            desktop.userPreferences = desktop.userPreferences.copy(languageTag = "en")
            assertEquals("Could not connect to gfVPN.", desktop.errorFor(id))
        } else {
            desktop.userPreferences = desktop.userPreferences.copy(languageTag = "en")
            assertEquals(
                "Could not disconnect the previous VPN session. Try disconnecting again.", desktop.errorFor(id),
            )
            desktop.userPreferences = desktop.userPreferences.copy(languageTag = "ru")
            assertEquals("Не удалось отключить прежний VPN-сеанс. Повторите отключение.", desktop.errorFor(id))
        }
        assertFalse(desktop.byeDpiOperationPending)
        assertNull(desktop.policyRuntime.currentPolicySession)
    }

    @Test
    fun `auto cannot replace an outstanding attempt or reset an existing pending error`() {
        with(desktop) {
            autoConnectPending = true
            profileError = "pending"
            connectDesktopEngine()
            assertEquals("pending", profileError)
            assertTrue(autoConnectPending)
            autoConnectPending = false
            val result = CompletableFuture<DesktopEngineStartOutcome>()
            val first = autoConnectCoordinator.connect(
                priority = listOf("WARP"),
                eligible = { true },
                allowFallback = false,
                start = { result },
            )
            try {
                userPreferences = userPreferences.copy(languageTag = "ru")
                connectDesktopEngine()
                awaitUi { !autoConnectPending }
                assertEquals("Auto-подключение уже выполняется.", profileError)
                userPreferences = userPreferences.copy(languageTag = "en")
                assertEquals("Auto connection is already in progress.", profileError)
                assertFalse(first.isDone)
            } finally {
                result.complete(DesktopEngineStartOutcome.Cancelled)
            }
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, first.get(5, TimeUnit.SECONDS))
        }
    }

    private fun connect(id: String) {
        when (id) {
            "GFVPN" -> desktop.connectGfVpn()
            "BYEDPI" -> desktop.connectByeDpi()
            "FPTN" -> desktop.connectFptn()
            else -> error("Unknown engine")
        }
    }

    private fun DesktopAppState.errorFor(id: String): String? = when (id) {
        "GFVPN" -> gfVpnError
        "BYEDPI" -> byeDpiFailure
        "FPTN" -> fptnConnectionError
        else -> error("Unknown engine")
    }
}
