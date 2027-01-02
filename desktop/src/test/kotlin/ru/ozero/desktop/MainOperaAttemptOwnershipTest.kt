package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager

@EnabledOnOs(OS.LINUX)
internal class MainOperaAttemptOwnershipTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["region", "selection", "server", "ipv6", "lan", "engine", "changed_back"])
    fun `changed Opera inputs cannot cross the pending route preflight`(change: String) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        with(desktop) {
            // A closed classifier guarantees that even a broken guard cannot run an external process.
            assertTrue(policyRuntime.stopAndClose())
            userPreferences = userPreferences.copy(manualEngineId = "OPERA")
            val original = userPreferences
            takeoverRouteSnapshot = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                emptySet()
            }
            try {
                val attempt = startDesktopEngineAttempt("OPERA", false)
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    userPreferences = when (change) {
                        "region", "changed_back" -> original.copy(
                            operaRegion = if (original.operaRegion == "AS") "EU" else "AS",
                        )
                        "selection" -> original.copy(
                            operaSelection = if (original.operaSelection == "FIRST") "FASTEST" else "FIRST",
                        )
                        "server" -> original.copy(operaServerAddress = "other.example,192.0.2.9:443")
                        "ipv6" -> original.copy(ipv6Enabled = !original.ipv6Enabled)
                        "lan" -> original.copy(
                            splitTunnelMode = if (original.splitTunnelMode == DesktopSplitTunnelMode.ALL) {
                                DesktopSplitTunnelMode.BYPASS_LAN
                            } else {
                                DesktopSplitTunnelMode.ALL
                            },
                        )
                        else -> original.copy(manualEngineId = "WARP")
                    }
                    if (change == "changed_back") userPreferences = original
                }
                release.countDown()
                assertEquals(
                    DesktopEngineStartOutcome.Failed(
                        true,
                        OPERA_ATTEMPT_CHANGED,
                        reason = DesktopEngineStartOutcome.FailureReason.INPUT_CHANGED,
                    ),
                    attempt.get(5, TimeUnit.SECONDS),
                )
                assertNull(policyRuntime.currentPolicySession)
                assertTrue(operaAttemptInputsByOwner.isEmpty())
                val next = engineSwitch.registerCancellation("OPERA")
                assertNotNull(next)
                next?.let(engineSwitch::releaseCancellation)
            } finally {
                release.countDown()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["failed-urnetwork", "starting-gfvpn"])
    fun `first Opera attempt waits for previous session cleanup`(previous: String) {
        with(desktop) {
            assertTrue(policyRuntime.stopAndClose())
            userPreferences = userPreferences.copy(manualEngineId = "OPERA")
            val previousState = AtomicReference(
                if (previous == "failed-urnetwork") State.FAILED else State.STARTING,
            )
            val cleanupCalls = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            switchSessionsByOwner[if (previous == "failed-urnetwork") "URNETWORK" else "POLICY"] =
                DesktopEngineSwitch.Session(
                    readState = previousState::get,
                    cancelStart = {
                        cleanupCalls.incrementAndGet()
                        previousState.set(State.STOPPED)
                    },
                    stop = {
                        cleanupCalls.incrementAndGet()
                        previousState.set(State.STOPPED)
                    },
                )
            takeoverRouteSnapshot = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                emptySet()
            }
            try {
                val attempt = startDesktopEngineAttempt("OPERA", false)
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertEquals(State.STOPPED, previousState.get())
                assertEquals(1, cleanupCalls.get())
                userPreferences = userPreferences.copy(
                    operaRegion = if (userPreferences.operaRegion == "AS") "EU" else "AS",
                )
                release.countDown()
                assertEquals(
                    DesktopEngineStartOutcome.Failed(
                        true,
                        OPERA_ATTEMPT_CHANGED,
                        reason = DesktopEngineStartOutcome.FailureReason.INPUT_CHANGED,
                    ),
                    attempt.get(5, TimeUnit.SECONDS),
                )
                assertNull(policyRuntime.currentPolicySession)
            } finally {
                release.countDown()
            }
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `changed selection cannot pass an existing handover prompt`(auto: Boolean, automaticHandover: Boolean) {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = if (auto) null else "OPERA")
            val originalGuard = captureOperaAttempt()
            val route = DesktopVpnRouteOwner("tun0", "karing", 7)
            val prompt = DesktopRouteConflictPrompt(
                "OPERA", "tun0", "karing", DesktopVpnHandoverManager.KARING,
                observedRoute = route,
                observedRouteCount = 1,
                remainingAutoPriority = if (auto) listOf("OPERA") else null,
            )
            val owner = checkNotNull(engineSwitch.registerCancellation("OPERA"))
            runBlocking {
                engineSwitch.connect("OPERA", emptyList(), owner) {
                    DesktopEngineStartOutcome.Failed(true, "Conflict", "ROUTE_CONFLICT")
                }
            }
            engineSwitch.releaseCancellation(owner)
            queueDesktopHandoverPrompt(owner, prompt, originalGuard)
            SwingUtilities.invokeAndWait { assertEquals(prompt, handoverPrompt) }
            userPreferences = userPreferences.copy(
                operaRegion = if (userPreferences.operaRegion == "AS") "EU" else "AS",
            )
            takeoverRouteSnapshot = { error("A stale selection must not reach handover") }
            val retry = if (automaticHandover) retryDesktopHandover(prompt) else retryDesktopManualHandover(prompt)
            assertEquals(DesktopEngineStartOutcome.Failed(true, OPERA_ATTEMPT_CHANGED), retry.get(5, TimeUnit.SECONDS))
            assertNull(policyRuntime.currentPolicySession)
            assertFalse(autoConnectPending)
        }
    }

    @Test
    fun `separate attempt owners retain their own Opera selection`() {
        with(desktop) {
            val first = DesktopEngineSwitch.Cancellation("GFVPN")
            val second = DesktopEngineSwitch.Cancellation("FPTN")
            val initial = userPreferences.operaAttemptInputs()
            val later = initial.copy(region = "AS", selection = "FIRST")
            synchronized(operaAttemptLock) {
                operaAttemptInputsByOwner[first] = initial
                operaAttemptInputsByOwner[second] = later
            }
            assertEquals(initial, operaInputsForOwner(first))
            assertEquals(later, operaInputsForOwner(second))
            synchronized(operaAttemptLock) { operaAttemptInputsByOwner.remove(second) }
            assertEquals(initial, operaInputsForOwner(first))
            assertNull(operaInputsForOwner(second))
            synchronized(operaAttemptLock) { operaAttemptInputsByOwner.remove(first) }
        }
    }

    @Test
    fun `queued Opera edit reports busy without mutating settings and succeeds after release`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                userPreferences = userPreferences.copy(languageTag = "ru")
                val before = userPreferences
                val owner = checkNotNull(engineSwitch.registerCancellation("OPERA"))
                operaAttemptInputsByOwner[owner] = userPreferences.operaAttemptInputs()
                try {
                    assertFalse(saveOperaSettings("AS", "FIRST", null))
                    assertEquals(before, userPreferences)
                    assertTrue(operaSaveErrorMessage.value.orEmpty().contains("Дождитесь"))
                } finally {
                    operaAttemptInputsByOwner.remove(owner)
                    engineSwitch.releaseCancellation(owner)
                }
                assertTrue(saveOperaSettings("AS", "FIRST", null))
                assertEquals("AS", userPreferences.operaRegion)
                assertEquals("FIRST", userPreferences.operaSelection)
                assertNull(operaSaveErrorMessage.value)
            }
        }
    }

    @Test
    fun `Opera failure remains owned by Opera until its own retry`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                userPreferences = userPreferences.copy(languageTag = "ru")
                val owner = checkNotNull(engineSwitch.registerCancellation("OPERA"))
                operaAttemptInputsByOwner[owner] = userPreferences.operaAttemptInputs()
                try {
                    assertFalse(saveOperaSettings("AS", "FIRST", null))
                    assertTrue(operaSaveErrorMessage.value.orEmpty().contains("Дождитесь"))
                    assertTrue(saveLocalizedPreferenceChange({ it.copy(languageTag = "ru") }, "desktop_pref_language"))
                    assertTrue(operaSaveErrorMessage.value.orEmpty().contains("Дождитесь"))
                } finally {
                    operaAttemptInputsByOwner.remove(owner)
                    engineSwitch.releaseCancellation(owner)
                }
                assertTrue(saveOperaSettings("AS", "FIRST", null))
                assertNull(operaSaveErrorMessage.value)
            }
        }
    }

    @Test
    fun `stale Opera catalogue cannot replace restored region and address`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                val restored = userPreferences.copy(
                    operaRegion = "AS", operaSelection = "FIRST", operaServerAddress = "new.example,192.0.2.9:443",
                )
                userPreferences = restored
                preferencesStore.save(restored)
                assertFalse(selectOperaServerAddress("EU", "old.example,192.0.2.1:443"))
                assertEquals(restored, userPreferences)
                assertEquals(restored, preferencesStore.load())
                assertTrue(selectOperaServerAddress("AS", "valid.example,192.0.2.2:443"))
                assertEquals("valid.example,192.0.2.2:443", preferencesStore.load().operaServerAddress)
            }
        }
    }
}
