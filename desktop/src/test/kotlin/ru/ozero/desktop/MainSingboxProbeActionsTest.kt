package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult
import ru.ozero.desktop.engines.singbox.DesktopSingboxProcess
import ru.ozero.desktop.engines.singbox.DesktopSingboxServerProbe
import ru.ozero.desktop.engines.singbox.DesktopXhttpProbeOwner
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.singboxfmt.V2RayFmt

internal class MainSingboxProbeActionsTest : MainDesktopActionFixture() {
    @Test
    fun `late xhttp cleanup releases the scan reservation automatically`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val group = autoSubscription("node.example")
        val profile = DesktopSubscriptionProfile.importedXhttp(group.id, "node", bean)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val controller = DesktopSingboxServerProbe(createXhttp = { _, _ ->
            DesktopXhttpProbeOwner({
                entered.countDown()
                while (release.count != 0L) {
                    try {
                        release.await()
                    } catch (_: InterruptedException) { }
                }
                ProxyEngineSession("127.0.0.1", 12345, socksCredentials = SocksCredentials("u", "p")) { }
            }, { closed.countDown() })
        })
        try {
            with(desktop) {
                SwingUtilities.invokeAndWait {
                    ui = DesktopAppUiOverrides(singboxServerProbe = controller)
                    subscriptionGroups = listOf(group.copy(profiles = listOf(profile)))
                    userPreferences = userPreferences.copy(singboxProbeTimeoutSeconds = 1)
                    startSingboxServerProbe()
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                awaitUi { !singboxProbeRunning && singboxProbeCleanupPending }
                SwingUtilities.invokeAndWait {
                    assertNotNull(singboxProbeReservation)
                    assertNull(engineSwitch.reserveIdleProbe())
                }
                release.countDown()
                assertTrue(closed.await(5, TimeUnit.SECONDS))
                awaitUi { !singboxProbeCleanupPending && singboxProbeReservation == null }
                SwingUtilities.invokeAndWait { checkNotNull(engineSwitch.reserveIdleProbe()).close() }
            }
        } finally {
            release.countDown()
            controller.stopAndClose()
        }
    }

    @Test
    fun `unavailable or busy catalog never reserves a scan or extracts a runtime`() {
        val group = autoSubscription("valid.example")
        val extractions = AtomicInteger()
        with(desktop) {
            SwingUtilities.invokeAndWait {
                ui = DesktopAppUiOverrides(
                    singboxServerProbe = DesktopSingboxServerProbe(extract = {
                        extractions.incrementAndGet()
                        error("Unexpected extraction")
                    })
                )
                startSingboxServerProbe()
                subscriptionGroups = listOf(group)
                startSingboxServerProbe("missing-group")
                refreshingSubscriptionId = group.id
                startSingboxServerProbe()
                refreshingSubscriptionId = null
                subscriptionStoreAvailable = false
                startSingboxServerProbe()
                subscriptionStoreAvailable = true
                desktopBackupBusy = true
                startSingboxServerProbe()
                desktopBackupBusy = false
                desktopBackupRestoring = true
                startSingboxServerProbe()
                desktopBackupRestoring = false
                desktopBackupRecoveryRequired = true
                startSingboxServerProbe()
                desktopBackupRecoveryRequired = false
                val connect = checkNotNull(engineSwitch.registerCancellation("warp"))
                try {
                    startSingboxServerProbe()
                } finally {
                    engineSwitch.releaseCancellation(connect)
                }
                assertFalse(singboxProbeRunning)
                assertNull(singboxProbeReservation)
                assertEquals(0L, singboxProbeGeneration)
                assertEquals(0, extractions.get())
                checkNotNull(engineSwitch.reserveIdleProbe()).close()
            }
        }
    }

    @Test
    fun `group scan preserves other valid results and clears them when address family changes`() {
        val valid = autoSubscription("valid.example", order = 0)
        val invalidGroup = autoSubscription("invalid.example", order = 1)
        val original = invalidGroup.profiles.single()
        val malformed = JSONObject(original.profileJson).apply {
            getJSONArray("outbounds").getJSONObject(0).put("detour", "external")
        }
        val invalid = original.copy(profileJson = malformed.toString())
        val existingId = valid.profiles.single().id
        val existingResult = DesktopServerProbeResult(latencyMs = 42)
        with(desktop) {
            SwingUtilities.invokeAndWait {
                ui =
                    DesktopAppUiOverrides(
                        singboxServerProbe = DesktopSingboxServerProbe(extract = {
                            error("Unsupported node must not extract")
                        })
                    )
                subscriptionGroups = listOf(valid, invalidGroup.copy(profiles = listOf(invalid)))
                singboxProbeIpv6 = userPreferences.ipv6Enabled
                singboxProbeResults = mapOf(existingId to existingResult, "removed" to existingResult)
                startSingboxServerProbe(invalidGroup.id)
                assertEquals(setOf(invalid.id), singboxProbePendingIds)
                assertEquals(1, singboxProbeTotal)
            }
            awaitUi { !singboxProbeRunning && singboxProbeReservation == null }
            SwingUtilities.invokeAndWait {
                assertEquals(existingResult, singboxProbeResults[existingId])
                assertTrue(singboxProbeResults.getValue(invalid.id).unsupported)
                assertFalse("removed" in singboxProbeResults)
                assertTrue(singboxProbePendingIds.isEmpty())
                userPreferences = userPreferences.copy(ipv6Enabled = !userPreferences.ipv6Enabled)
                startSingboxServerProbe(invalidGroup.id)
                assertTrue(singboxProbeResults.isEmpty())
            }
            awaitUi { !singboxProbeRunning && singboxProbeReservation == null }
            SwingUtilities.invokeAndWait {
                assertEquals(setOf(invalid.id), singboxProbeResults.keys)
                assertFalse(singboxProbeCleanupPending)
                checkNotNull(engineSwitch.reserveIdleProbe()).close()
            }
        }
    }

    @Test
    fun `cancelled scope before scan entry releases exact reservation without starting a runtime`() {
        val extractions = AtomicInteger()
        with(desktop) {
            SwingUtilities.invokeAndWait {
                ui = DesktopAppUiOverrides(
                    singboxServerProbe = DesktopSingboxServerProbe(extract = {
                        extractions.incrementAndGet()
                        error("Cancelled job entered")
                    })
                )
                subscriptionGroups = listOf(autoSubscription("valid.example"))
                coroutineScope.cancel()
                coroutineScope = CoroutineScope(SupervisorJob().apply { cancel() } + Dispatchers.Main)
                startSingboxServerProbe()
            }
            awaitUi { !singboxProbeRunning && singboxProbeReservation == null }
            SwingUtilities.invokeAndWait {
                assertEquals(0, extractions.get())
                assertTrue(singboxProbePendingIds.isEmpty())
                assertFalse(singboxProbeCleanupPending)
                checkNotNull(engineSwitch.reserveIdleProbe()).close()
            }
        }
    }

    @Test
    fun `cancellation retains connection admission until extracted runtime is actually closed`() {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runtime = Files.createDirectory(home.resolve("probe-runtime"))
        val executable = Files.createFile(runtime.resolve("sing-box"))
        val controller = DesktopSingboxServerProbe(extract = {
            entered.countDown()
            var cancelled = false
            while (release.count != 0L) {
                try {
                    check(release.await(5, TimeUnit.SECONDS))
                } catch (_: InterruptedException) {
                    cancelled = true
                    interrupted.countDown()
                }
            }
            if (cancelled) Thread.currentThread().interrupt()
            BundledSingboxRuntime(executable, runtime)
        })
        try {
            with(desktop) {
                SwingUtilities.invokeAndWait {
                    ui = DesktopAppUiOverrides(singboxServerProbe = controller)
                    subscriptionGroups = listOf(autoSubscription("valid.example"))
                    startSingboxServerProbe()
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    val reservation = singboxProbeReservation
                    assertNotNull(reservation)
                    assertTrue(singboxProbeBlocksConnection)
                    startSingboxServerProbe()
                    assertTrue(reservation === singboxProbeReservation)
                    assertNull(engineSwitch.registerCancellation("warp"))
                    stopSingboxServerProbe()
                }
                assertTrue(interrupted.await(5, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait { assertNull(engineSwitch.registerCancellation("warp")) }
                release.countDown()
                awaitUi { !singboxProbeRunning && singboxProbeReservation == null }
                assertFalse(Files.exists(runtime))
                SwingUtilities.invokeAndWait {
                    assertFalse(singboxProbeBlocksConnection)
                    assertTrue(singboxProbePendingIds.isEmpty())
                    checkNotNull(engineSwitch.reserveIdleProbe()).close()
                }
            }
        } finally {
            release.countDown()
            assertTrue(controller.stopAndClose())
        }
    }

    @Test
    fun `retry after an unentered cleanup coroutine preserves the live owner and remains usable`() {
        val runtime = Files.createDirectory(home.resolve("retained-probe-runtime"))
        val executable = Files.createFile(runtime.resolve("sing-box"))
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            assertTrue(executable.toFile().setExecutable(true))
        }
        val blocker = RetainedValidationProcess()
        val controller = DesktopSingboxServerProbe(
            extract = { BundledSingboxRuntime(executable, runtime) },
            createProcess = {
                DesktopSingboxProcess(executable, processStarter = { blocker })
            },
            probe = { _, _, _, _ -> error("Failed validation must not probe") },
        )
        try {
            with(desktop) {
                SwingUtilities.invokeAndWait {
                    ui = DesktopAppUiOverrides(singboxServerProbe = controller)
                    subscriptionGroups = listOf(autoSubscription("valid.example"))
                    startSingboxServerProbe()
                }
                awaitUi { !singboxProbeRunning && singboxProbeCleanupPending }
                SwingUtilities.invokeAndWait {
                    userPreferences = userPreferences.copy(languageTag = "ru")
                    assertEquals("Не удалось остановить тестовый sing-box. Повторите остановку.", singboxProbeError)
                    userPreferences = userPreferences.copy(languageTag = "en")
                    assertEquals("Could not stop the test sing-box. Try stopping it again.", singboxProbeError)
                    val owner = singboxProbeReservation
                    assertNotNull(owner)
                    assertTrue(blocker.isAlive)
                    assertNull(engineSwitch.registerCancellation("warp"))
                    coroutineScope.cancel()
                    coroutineScope = CoroutineScope(SupervisorJob().apply { cancel() } + Dispatchers.Main)
                    stopSingboxServerProbe()
                    assertTrue(owner === singboxProbeReservation)
                }
                awaitUi { !singboxProbeRunning && singboxProbeCleanupPending }
                SwingUtilities.invokeAndWait {
                    assertTrue(blocker.isAlive)
                    assertTrue(Files.exists(runtime))
                    assertNull(engineSwitch.registerCancellation("warp"))
                    coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
                    blocker.allowStop.set(true)
                    stopSingboxServerProbe()
                }
                awaitUi { !singboxProbeRunning && singboxProbeReservation == null }
                SwingUtilities.invokeAndWait {
                    assertFalse(singboxProbeBlocksConnection)
                    assertFalse(blocker.isAlive)
                    assertFalse(Files.exists(runtime))
                    assertNull(singboxProbeError)
                    checkNotNull(engineSwitch.reserveIdleProbe()).close()
                }
            }
        } finally {
            blocker.allowStop.set(true)
            assertTrue(controller.stopAndClose())
        }
    }

    @Test
    fun `idle callback clears cleanup failure when retained process stops`() = assertIdleCleanup(null)

    @Test
    fun `idle callback preserves a newer error while cleaning up`() = assertIdleCleanup("new failure")

    private fun assertIdleCleanup(newError: String?) = withRetainedProbe { runtime, blocker, controller ->
        with(desktop) {
            awaitUi { !singboxProbeRunning && singboxProbeCleanupPending }
            SwingUtilities.invokeAndWait {
                assertNotNull(singboxProbeError)
                if (newError != null) singboxProbeError = newError
                blocker.allowStop.set(true)
                assertTrue(controller.retryCleanup())
            }
            awaitUi { !singboxProbeRunning && singboxProbeReservation == null }
            SwingUtilities.invokeAndWait {
                assertEquals(newError, singboxProbeError)
                assertFalse(singboxProbeBlocksConnection)
                assertFalse(Files.exists(runtime))
            }
        }
    }

    @Test
    fun `cleanup before first finish clears only the stop failure`() {
        val cleanedBeforeFinish = AtomicBoolean()
        withRetainedProbe(onStarted = { blocker, controller ->
            checkNotNull(desktop.singboxProbeJob).invokeOnCompletion {
                val beforeFinish = !desktop.singboxProbeCleanupPending && desktop.singboxProbeError != null
                blocker.allowStop.set(true)
                cleanedBeforeFinish.set(beforeFinish && controller.retryCleanup())
            }
        }) { runtime, _, _ ->
            with(desktop) {
                awaitUi { !singboxProbeRunning && singboxProbeReservation == null }
                SwingUtilities.invokeAndWait {
                    assertTrue(cleanedBeforeFinish.get())
                    assertNull(singboxProbeError)
                    assertFalse(singboxProbeBlocksConnection)
                    assertFalse(Files.exists(runtime))
                }
            }
        }
    }

    private fun withRetainedProbe(
        onStarted: (RetainedValidationProcess, DesktopSingboxServerProbe) -> Unit = { _, _ -> },
        run: (java.nio.file.Path, RetainedValidationProcess, DesktopSingboxServerProbe) -> Unit,
    ) {
        val runtime = Files.createDirectory(home.resolve("idle-cleanup-runtime"))
        val executable = Files.createFile(runtime.resolve("sing-box"))
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            assertTrue(executable.toFile().setExecutable(true))
        }
        val blocker = RetainedValidationProcess()
        val controller = DesktopSingboxServerProbe(
            extract = { BundledSingboxRuntime(executable, runtime) },
            createProcess = { DesktopSingboxProcess(executable, processStarter = { blocker }) },
        )
        try {
            with(desktop) {
                SwingUtilities.invokeAndWait {
                    ui = DesktopAppUiOverrides(singboxServerProbe = controller)
                    subscriptionGroups = listOf(autoSubscription("valid.example"))
                    startSingboxServerProbe()
                    onStarted(blocker, controller)
                }
            }
            run(runtime, blocker, controller)
        } finally {
            blocker.allowStop.set(true)
            assertTrue(controller.stopAndClose())
        }
    }

    private class RetainedValidationProcess : Process() {
        val allowStop = AtomicBoolean()
        private val alive = AtomicBoolean(true)

        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun isAlive() = alive.get()
        override fun waitFor(timeout: Long, unit: TimeUnit) = !isAlive
        override fun waitFor() = exitValue()
        override fun exitValue(): Int {
            check(!isAlive)
            return 143
        }
        override fun destroy() {
            if (allowStop.get()) alive.set(false)
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }

    @Test
    fun `failed runtime extraction releases connection admission and reports the error`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                ui = DesktopAppUiOverrides(
                    singboxServerProbe = DesktopSingboxServerProbe(extract = {
                        throw IOException("probe extraction failed")
                    }),
                )
                subscriptionGroups = listOf(autoSubscription("valid.example"))
                startSingboxServerProbe()
            }
            awaitUi { !singboxProbeRunning && singboxProbeReservation == null }
            SwingUtilities.invokeAndWait {
                assertEquals("probe extraction failed", singboxProbeError)
                assertFalse(singboxProbeBlocksConnection)
                checkNotNull(engineSwitch.reserveIdleProbe()).close()
            }
        }
    }

    @Test
    fun `probe timeout honors transaction and scan guards and persists the supported bounds`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                val initial = userPreferences.singboxProbeTimeoutSeconds
                saveSingboxProbeTimeout(0)
                saveSingboxProbeTimeout(11)
                saveSingboxProbeTimeout(initial)
                assertEquals(initial, userPreferences.singboxProbeTimeoutSeconds)
                saveSingboxProbeTimeout(1)
                assertEquals(1, preferencesStore.load().singboxProbeTimeoutSeconds)
                desktopBackupBusy = true
                saveSingboxProbeTimeout(10)
                desktopBackupBusy = false
                desktopBackupRestoring = true
                saveSingboxProbeTimeout(10)
                desktopBackupRestoring = false
                desktopBackupRecoveryRequired = true
                saveSingboxProbeTimeout(10)
                desktopBackupRecoveryRequired = false
                subscriptionCatalogCommitting = true
                saveSingboxProbeTimeout(10)
                subscriptionCatalogCommitting = false
                refreshingSubscriptionId = "refreshing"
                saveSingboxProbeTimeout(10)
                refreshingSubscriptionId = null
                singboxProbeRunning = true
                saveSingboxProbeTimeout(10)
                singboxProbeRunning = false
                assertEquals(1, userPreferences.singboxProbeTimeoutSeconds)
                assertEquals(1, preferencesStore.load().singboxProbeTimeoutSeconds)
                saveSingboxProbeTimeout(10)
                assertEquals(10, userPreferences.singboxProbeTimeoutSeconds)
                assertEquals(10, preferencesStore.load().singboxProbeTimeoutSeconds)
            }
        }
    }
}
