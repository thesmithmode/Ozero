package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopHomeManualSelectionPersistenceTest : MainDesktopActionFixture() {
    @Test
    fun `delayed save does not publish or start the selected engine until it commits`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX", autoConnect = false)
            preferencesStore.save(userPreferences)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "singbox")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val switched = AtomicBoolean()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val selection = executor.submit<Boolean> {
                    selectManualEngine(
                        "OPERA",
                        saveSelection = { target ->
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            savePreferenceChange(userPreferences.copy(manualEngineId = target), "save failed")
                        },
                        startSwitch = {
                            assertEquals("OPERA", DesktopPreferencesStore().load().manualEngineId)
                            assertEquals("OPERA", homeSwitchSelection?.engineId)
                            switched.set(true)
                        },
                    )
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertEquals("SINGBOX", userPreferences.manualEngineId)
                assertEquals("SINGBOX", DesktopPreferencesStore().load().manualEngineId)
                assertNull(homeSwitchSelection)
                release.countDown()
                assertTrue(selection.get(5, TimeUnit.SECONDS))
                assertEquals("OPERA", userPreferences.manualEngineId)
                assertTrue(switched.get())
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `unchanged choice avoids a write while changed choice must be saved before switching`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX", autoConnect = false)
            preferencesStore.save(userPreferences)
            val original = userPreferences
            val pending = DesktopHomeSwitchSelection("SINGBOX", "WARP")
            homeSwitchSelection = pending
            blockWrites(DesktopPaths.current.preferences()) {
                assertTrue(selectManualEngine("SINGBOX") { error("Unchanged choice started a switch") })
                assertEquals(original, userPreferences)
                assertEquals(pending, homeSwitchSelection)
                assertFalse(selectManualEngine("BYEDPI") { error("Failed save started a switch") })
                assertEquals(original, userPreferences)
                assertEquals(pending, homeSwitchSelection)
                val failure = profileSaveError
                assertNotNull(failure)
                assertTrue(selectManualEngine("SINGBOX") { error("Unchanged choice started a switch") })
                assertEquals(failure, profileSaveError)
            }
            assertEquals(original, DesktopPreferencesStore().load())
            desktopBackupRestoring = true
            assertFalse(selectManualEngine("SINGBOX") { error("Blocked selection started a switch") })
            assertEquals(pending, homeSwitchSelection)
            desktopBackupRestoring = false
            assertTrue(selectManualEngine("BYEDPI") { error("Stopped session started a switch") })
            assertEquals("BYEDPI", userPreferences.manualEngineId)
            assertEquals(userPreferences, DesktopPreferencesStore().load())
        }
    }

    @Test
    fun `visually unchanged warp choice saves a different canonical transport`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "WARP", warpTransportId = "MASQUE")
            preferencesStore.save(userPreferences)
            val original = userPreferences
            blockWrites(DesktopPaths.current.preferences()) {
                assertFalse(selectManualEngine("WARP") { error("Failed save started a switch") })
                assertEquals(original, userPreferences)
            }
            assertTrue(selectManualEngine("WARP") { error("Stopped session started a switch") })
            assertEquals("MASQUE", userPreferences.manualEngineId)
            assertEquals(userPreferences, DesktopPreferencesStore().load())
        }
    }
}
