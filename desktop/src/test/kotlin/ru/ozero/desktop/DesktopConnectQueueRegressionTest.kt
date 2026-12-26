package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator.Result
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class DesktopConnectQueueRegressionTest : MainDesktopActionFixture() {
    @Test
    fun `retry is enabled only after a confirmed clean failure`() {
        with(desktop) {
            finishDesktopConnect(Result.Exhausted("offline", true), null, null, emptyList())
            assertTrue(homeFailureCleanupComplete)
            finishDesktopConnect(Result.Exhausted("no candidates"), null, null, emptyList())
            assertFalse(homeFailureCleanupComplete)
            finishDesktopConnect(Result.Blocked("WARP", "cleanup required"), null, null, emptyList())
            assertFalse(homeFailureCleanupComplete)
            finishDesktopConnect(Result.Exhausted("offline", true), IOException("unknown"), null, emptyList())
            assertFalse(homeFailureCleanupComplete)
        }
    }

    @Test
    fun `completed and cancelled attempts resume the latest selection without starting an unconfigured engine`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "MASQUE", warpTransportId = "MASQUE")
            for (result in listOf(Result.Cancelled, Result.Connected("SINGBOX"))) {
                homeSwitchQueued = true
                homeSwitchSelection = DesktopHomeSwitchSelection("MASQUE", "SINGBOX")
                autoConnectPending = true
                profileError = null
                finishDesktopConnect(result, null, "SINGBOX", listOf("SINGBOX"))
                assertFalse(homeSwitchQueued)
                assertFalse(autoConnectPending)
                assertNull(homeSwitchSelection)
                assertEquals(manualEngineSetupMessage("MASQUE"), profileError)
            }
        }
    }

    @Test
    fun `failed or missing results never resume a queued selection`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "MASQUE", warpTransportId = "MASQUE")
            val outcomes = listOf(
                Result.Exhausted("offline") to null,
                Result.Blocked("SINGBOX", "blocked") to null,
                Result.AlreadyRunning to null,
                null to null,
                Result.Cancelled to IOException("offline"),
                Result.Connected("SINGBOX") to IOException("offline"),
            )
            for ((result, failure) in outcomes) {
                homeSwitchQueued = true
                homeSwitchSelection = DesktopHomeSwitchSelection("MASQUE", "SINGBOX")
                autoConnectPending = true
                finishDesktopConnect(result, failure, "SINGBOX", listOf("SINGBOX"))
                assertFalse(homeSwitchQueued)
                assertFalse(autoConnectPending)
                assertNull(homeSwitchSelection)
                assertEquals(
                    autoConnectFeedback(result, failure, "SINGBOX", listOf("SINGBOX"), false, desktopEngineSupported),
                    profileError,
                )
            }
        }
    }

    @Test
    fun `missing selection and shutdown discard queued switches`() {
        with(desktop) {
            homeSwitchQueued = true
            homeSwitchSelection = null
            finishDesktopConnect(Result.Cancelled, null, null, emptyList())
            assertFalse(homeSwitchQueued)
            assertNull(profileError)
            autoConnectCoordinator.close()
            homeSwitchQueued = true
            homeSwitchSelection = DesktopHomeSwitchSelection("OPERA", "SINGBOX")
            finishDesktopConnect(Result.Connected("SINGBOX"), null, null, emptyList())
            assertFalse(homeSwitchQueued)
            assertNull(homeSwitchSelection)
            assertNull(profileError)
        }
    }

    @Test
    fun `an unqueued completion clears stale selection and preserves failure feedback`() {
        with(desktop) {
            homeSwitchQueued = false
            homeSwitchSelection = DesktopHomeSwitchSelection("OPERA", "SINGBOX")
            autoConnectPending = true
            finishDesktopConnect(null, IOException("offline"), null, emptyList())
            assertFalse(autoConnectPending)
            assertNull(homeSwitchSelection)
            assertTrue(checkNotNull(profileError).contains("безопасный результат"))
        }
    }

    @Test
    fun `duplicate WARP attempts preserve the existing cancellation owner`() {
        with(desktop) {
            val owner = AtomicBoolean(false)
            warpFirstConnectCancellation.set(owner)
            try {
                assertEquals(
                    DesktopEngineStartOutcome.Rejected,
                    startDesktopEngineAttempt("WARP", false).get(5, TimeUnit.SECONDS),
                )
                assertSame(owner, warpFirstConnectCancellation.get())
                assertFalse(owner.get())
            } finally {
                warpFirstConnectCancellation.set(null)
            }
        }
    }

    @Test
    fun `unreadable WARP catalog cannot be treated as first use or overwritten by a normal profile update`() {
        val file = DesktopPaths.current.warpProfiles()
        Files.createDirectories(file.parent)
        Files.writeString(file, "{incomplete catalog")
        with(desktop) {
            assertFalse(warpProfileStoreAvailable)
            // Even when the runtime is offline, the corrupt catalog is reported before any runtime or network work.
            for (handover in listOf(false, true)) {
                assertEquals(
                    DesktopEngineStartOutcome.Failed(true, WARP_CATALOG_RECOVERY),
                    startDesktopEngineAttempt("WARP", handover).get(5, TimeUnit.SECONDS),
                )
                assertNull(warpFirstConnectCancellation.get())
            }
            assertFalse(saveWarpProfiles(listOf(localWarpSlot("Replacement"))))
            assertTrue(warpProfiles.isEmpty())
            assertEquals(WARP_CATALOG_RECOVERY, warpProfileError)
            assertEquals("{incomplete catalog", Files.readString(file))
        }
    }

    @Test
    fun `invalid routing releases WARP attempt ownership before runtime access`() {
        val file = DesktopPaths.current.routingPolicy()
        Files.createDirectories(file.parent)
        Files.writeString(file, "{broken")
        with(desktop) {
            assertFalse(routingEditor.valid)
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, "Исправьте ошибки правил маршрутизации перед подключением."),
                startDesktopEngineAttempt("WARP", false).get(5, TimeUnit.SECONDS),
            )
            assertNull(warpFirstConnectCancellation.get())
            assertEquals("{broken", Files.readString(file))
        }
    }

    @Test
    fun `automatic and manual WARP attempts stop at unavailable runtime or active registration`() {
        with(desktop) {
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = false)
            for (consent in listOf(false, true)) {
                assertEquals(
                    DesktopEngineStartOutcome.Failed(true, warpRuntimeSupport.connectionUnavailableReason),
                    startDesktopEngineAttempt("WARP", consent).get(5, TimeUnit.SECONDS),
                )
                assertNull(warpFirstConnectCancellation.get())
            }
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            val registration = Job()
            warpRegistrationJob = registration
            try {
                for (consent in listOf(false, true)) {
                    assertEquals(
                        DesktopEngineStartOutcome.Failed(true, "Регистрация WARP уже выполняется."),
                        startDesktopEngineAttempt("WARP", consent).get(5, TimeUnit.SECONDS),
                    )
                    assertSame(registration, warpRegistrationJob)
                    assertNull(warpFirstConnectCancellation.get())
                }
            } finally {
                registration.cancel()
                warpRegistrationJob = null
            }
        }
    }
}
