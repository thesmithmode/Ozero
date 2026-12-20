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
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainConnectActionsTest : MainDesktopActionFixture() {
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
            connectGfVpn()
            awaitUi { gfVpnError != null }
            val reason = if (gfVpnController.supported) {
                DesktopGfVpnController.MISSING_NODES_MESSAGE
            } else {
                GfVpnV2Runtime.UNSUPPORTED_MESSAGE
            }
            assertEquals(reason, gfVpnError)
            connectFptn()
            awaitUi { fptnConnectionError != null }
            assertEquals(null, fptnImportError)
            assertEquals("Импортируйте токен и выберите сервер FPTN перед подключением.", fptnConnectionError)
            connectMasterDns()
            awaitUi { masterDnsError != null }
            assertEquals("Добавьте конфигурацию MasterDNS перед подключением.", masterDnsError)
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
        val messages = mapOf(
            "GFVPN" to "Не удалось подключить gfVPN.",
            "MASTERDNS" to "Не удалось подключить MasterDNS.",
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
    @ValueSource(strings = ["GFVPN", "MASTERDNS", "BYEDPI", "FPTN"])
    fun `failure to stop a previous session is propagated to the selected engine`(id: String) {
        desktop.switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
            readState = { State.VERIFIED },
            cancelStart = { error("Session already started") },
            stop = { throw IOException("offline cleanup failed") },
        )
        connect(id)
        awaitUi { errorFor(id) != null }
        assertTrue(checkNotNull(desktop.errorFor(id)).contains("offline cleanup failed"))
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
                connectDesktopEngine()
                awaitUi { !autoConnectPending }
                assertEquals("Auto-подключение уже выполняется.", profileError)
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
            "MASTERDNS" -> desktop.connectMasterDns()
            "BYEDPI" -> desktop.connectByeDpi()
            "FPTN" -> desktop.connectFptn()
            else -> error("Unknown engine")
        }
    }

    private fun DesktopAppState.errorFor(id: String): String? = when (id) {
        "GFVPN" -> gfVpnError
        "MASTERDNS" -> masterDnsError
        "BYEDPI" -> byeDpiFailure
        "FPTN" -> fptnConnectionError
        else -> error("Unknown engine")
    }
}
