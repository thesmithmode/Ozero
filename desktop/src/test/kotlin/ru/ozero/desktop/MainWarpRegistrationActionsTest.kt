package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover

internal class MainWarpRegistrationActionsTest : MainDesktopActionFixture() {
    private val starts = AtomicInteger()
    private val standaloneStarts = AtomicInteger()
    private val egressStarts = AtomicInteger()

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `registered profile preserves existing catalog entries`(crlf: Boolean) = runBlocking {
        val original = localWarpSlot("Existing")
        val text = original.profile.render().let { if (crlf) it.replace("\n", "\r\n") else it }
        val parsed = DesktopWarpProfile.parse(text) as DesktopWarpProfileResult.Parsed
        val existing = original.copy(profile = parsed.profile)
        val generated = DesktopWarpProfile.parse(
            existing.profile.render().replace("198.51.100.11:2408", "198.51.100.12:2408"),
        ) as DesktopWarpProfileResult.Parsed
        desktop.warpProfiles = listOf(existing)
        desktop.warpProfileStore.save(listOf(existing))
        val saved = desktop.warpProfileStore.load().single()

        val added = desktop.persistRegisteredWarpProfile(generated.profile)

        assertEquals(listOf(existing.id, added.id), desktop.warpProfiles.map { it.id })
        assertEquals(listOf(existing.id, added.id), desktop.warpProfileStore.load().map { it.id })
        val retained = desktop.warpProfileStore.load().first()
        assertEquals(existing.name, retained.name)
        assertTrue(existing.profile.config == retained.profile.config)
        assertTrue(saved.profile.render() == retained.profile.render())
    }

    @Test
    fun `cancellation after the catalog write publishes the profile without changing the selection`() {
        val generated = localWarpSlot("Generated").profile
        val state = desktop
        val selectedBefore = state.userPreferences.selectedServerId
        lateinit var registration: Job
        SwingUtilities.invokeAndWait {
            // Keep the UI continuation queued until the background write has completed.
            registration = state.coroutineScope.async(start = CoroutineStart.UNDISPATCHED) {
                state.persistRegisteredWarpProfile(generated)
            }
            runBlocking {
                withTimeout(10_000) {
                    while (state.warpProfileStore.load().isEmpty()) delay(10)
                }
            }
            registration.cancel()
        }
        runBlocking { withTimeout(10_000) { registration.join() } }
        assertTrue(registration.isCancelled)
        assertEquals(state.warpProfileStore.load().single().id, state.warpProfiles.single().id)
        assertEquals(selectedBefore, state.userPreferences.selectedServerId)
    }

    @Test
    fun `attempt cancellation before registration publication prevents work`() = runBlocking {
        val ran = AtomicBoolean(false)
        val registration = async(start = CoroutineStart.LAZY) { ran.set(true) }
        val published = AtomicReference<Job?>(null)
        publishWarpRegistration(registration, AtomicBoolean(false), published) { true }
        registration.join()
        assertTrue(registration.isCancelled)
        assertFalse(ran.get())
    }

    @Test
    fun `cancellation on either side of registration publication prevents registration`() = runBlocking {
        for (cancelBeforePublication in listOf(true, false)) {
            val cancelled = AtomicBoolean(false)
            val ran = AtomicBoolean(false)
            val registration = async(start = CoroutineStart.LAZY) { ran.set(true) }
            desktop.warpFirstConnectCancellation.set(cancelled)
            try {
                if (cancelBeforePublication) assertTrue(desktop.cancelWarpConnect())
                publishWarpRegistration(registration, cancelled, desktop.warpFirstConnectRegistration)
                if (!cancelBeforePublication) assertTrue(desktop.cancelWarpConnect())
                registration.join()
                assertTrue(registration.isCancelled)
                assertFalse(ran.get())
            } finally {
                desktop.warpFirstConnectRegistration.compareAndSet(registration, null)
                desktop.warpFirstConnectCancellation.compareAndSet(cancelled, null)
            }
        }
    }

    override fun createWarpConnection() = DesktopWarpConnection(
        startupOutcomeProvider = { _, _ ->
            standaloneStarts.incrementAndGet()
            starts.incrementAndGet()
            DesktopWarpConnection.StartupOutcome.Failed(IOException("Offline"))
        },
        egressStartupOutcomeProvider = { _, _ ->
            egressStarts.incrementAndGet()
            starts.incrementAndGet()
            DesktopWarpConnection.StartupOutcome.Failed(IOException("Offline"))
        },
    )

    private fun configure(response: suspend () -> Result<String>) {
        with(desktop) {
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            warpAutoConfig.useOfflineTransport(response)
            val group = cachedSource("Fallback")
            val selected = group.profiles.first()
            profile = SingboxDesktopProfile.parse(selected.profileJson)
            subscriptionGroups = listOf(group)
            userPreferences = userPreferences.copy(
                manualEngineId = null,
                engineAutoPriority = listOf("WARP", "SINGBOX"),
                lastEngineId = "singbox",
                selectedServerId = "sb-${selected.id}",
                singboxSelectionId = "sb-${selected.id}",
                singboxChainProfileIds = listOf("missing-wrapper"),
            )
        }
    }

    private fun assertStartupPath(expected: Int) {
        val standalone = desktop.isWindowsStandaloneWarpAttempt("WARP")
        assertEquals(if (standalone) expected else 0, standaloneStarts.get())
        assertEquals(if (standalone) 0 else expected, egressStarts.get())
    }

    private fun assertReleased() {
        with(desktop) {
            assertFalse(warpRegistrationInProgress)
            assertNull(warpRegistrationProgress)
            assertNull(warpRegistrationJob)
            assertNull(warpFirstConnectCancellation.get())
            assertNull(policyRuntime.currentPolicySession)
            assertEquals(0, starts.get())
        }
    }

    @Test
    fun `replacement during first registration does not inherit handover consent`() {
        val original = DesktopVpnRouteOwner("Karing", "Karing", 7)
        val replacement = DesktopVpnRouteOwner("Karing", "Karing", 8)
        val owner = AtomicReference(setOf(original))
        val snapshots = AtomicInteger()
        val dispatches = AtomicInteger()
        configure {
            owner.set(setOf(replacement))
            Result.success(offlineWarpIni)
        }
        with(desktop) {
            takeoverRouteSnapshot = {
                snapshots.incrementAndGet()
                owner.get()
            }
            karingHandover = KaringHandover(
                linuxPreflight = null,
                snapshot = { owner.get() },
                send = {
                    dispatches.incrementAndGet()
                    true
                },
                windows = { true },
                windowsOwnerVerified = { true },
                pause = {},
            )
            val result = startDesktopEngineAttempt("WARP", true).get(10, TimeUnit.SECONDS)
            assertTrue(result is DesktopEngineStartOutcome.Failed)
            assertEquals(2, snapshots.get())
            assertEquals(0, dispatches.get())
            assertEquals(1, starts.get())
            assertStartupPath(1)
        }
    }

    @Test
    fun `immediate cancellation before the UI dispatches registration releases the slot`() {
        val requests = AtomicInteger()
        configure {
            requests.incrementAndGet()
            Result.failure(IOException("offline"))
        }
        SwingUtilities.invokeAndWait {
            desktop.generateWarpProfile()
            val registration = checkNotNull(desktop.warpRegistrationJob)
            desktop.generateWarpProfile()
            assertTrue(desktop.warpRegistrationJob === registration)
            desktop.cancelWarpProfileGeneration()
        }
        SwingUtilities.invokeAndWait { }
        SwingUtilities.invokeAndWait {
            assertReleased()
            assertEquals(0, requests.get())
            desktop.warpCooldownRemainingMs = 1000L
            desktop.generateWarpProfile()
            assertNull(desktop.warpRegistrationJob)
            desktop.cancelWarpProfileGeneration()
        }
    }

    @Test
    fun `a late completion cannot release a replacement registration or overwrite its progress`() {
        configure { Result.failure(IOException("offline")) }
        val replacement = Job()
        try {
            SwingUtilities.invokeAndWait {
                desktop.generateWarpProfile()
                desktop.cancelWarpProfileGeneration()
                desktop.warpRegistrationJob = replacement
                desktop.updateWarpRegistration("2/4")
            }
            SwingUtilities.invokeAndWait { }
            SwingUtilities.invokeAndWait {
                assertTrue(desktop.warpRegistrationJob === replacement)
                assertTrue(desktop.warpRegistrationInProgress)
                assertEquals(2, desktop.warpRegistrationCurrent)
                assertEquals(4, desktop.warpRegistrationTotal)
                desktop.updateWarpRegistration("unavailable")
                assertEquals(0, desktop.warpRegistrationCurrent)
                assertEquals(0, desktop.warpRegistrationTotal)
                desktop.finishWarpRegistration()
                assertReleased()
            }
        } finally {
            replacement.cancel()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `only automatic mode tries the next engine after the last mirror fails`(manual: Boolean) {
        val attempts = AtomicInteger()
        configure {
            attempts.incrementAndGet()
            Result.failure(IOException("Offline"))
        }
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            if (manual) userPreferences = userPreferences.copy(manualEngineId = "WARP")
            val generation = desktopIpMetadataRequestGeneration.get()
            connectDesktopEngine()
            awaitUi { !autoConnectPending }
            val failure = if (manual) {
                "Не удалось получить WARP-конфигурацию. Источники недоступны или вернули неверный профиль."
            } else {
                "Обновите подписку: один из узлов цепочки больше недоступен."
            }
            assertEquals("Не удалось подключиться: $failure", profileError)
            assertEquals(generation + (if (manual) 1 else 2), desktopIpMetadataRequestGeneration.get())
            assertEquals(DesktopWarpAutoConfig.DEFAULT_MIRRORS.size, attempts.get())
            assertEquals(attempts.get(), warpRegistrationCurrent)
            assertEquals(attempts.get(), warpRegistrationTotal)
            assertEquals(0L, warpCooldownRemainingMs)
            assertTrue(warpProfileStore.load().isEmpty())
            assertReleased()
        }
    }

    @Test
    fun `a successful first WARP connection remains valid after its own registration`() {
        with(desktop) {
            val selection = autoHistory.selection(listOf("network"), listOf("WARP"))
            val result = autoConnectCoordinator.connect(
                priority = selection.candidates,
                eligible = { true },
                allowFallback = false,
                selectionCurrent = selection::isCurrent,
                start = {
                    runBlocking {
                        persistRegisteredWarpProfile(localWarpSlot("First").profile, selection::isCurrent)
                    }
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
            )
            assertEquals(DesktopAutoConnectCoordinator.Result.Connected("WARP"), result.get(10, TimeUnit.SECONDS))
            assertEquals(warpProfileStore.load().single().id, savedWarpProfileId)
            saveWarpProfileSelection(null)
            assertFalse(selection.isCurrent())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `changing engine or priority and back still invalidates an in-flight selection`(manual: Boolean) {
        with(desktop) {
            val original = userPreferences.copy(manualEngineId = null, engineAutoPriority = listOf("WARP", "SINGBOX"))
            userPreferences = original
            val selection = autoHistory.selection(listOf("network"), original.engineAutoPriority)
            userPreferences = if (manual) {
                original.copy(manualEngineId = "WARP")
            } else {
                original.copy(engineAutoPriority = original.engineAutoPriority.reversed())
            }
            userPreferences = original
            assertFalse(selection.isCurrent())
        }
    }

    @Test
    fun `first connect publishes the WARP profile without cancelling fallback after a clean failure`() {
        configure { Result.success(offlineWarpIni) }
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val selection = autoHistory.selection(listOf("network"), userPreferences.engineAutoPriority)
            val generation = desktopIpMetadataRequestGeneration.get()
            connectDesktopEngine()
            awaitUi { !autoConnectPending }
            assertEquals(warpProfileStore.load().single().id, savedWarpProfileId)
            assertEquals(1, starts.get())
            assertTrue(selection.isCurrent())
            assertEquals(generation + 2, desktopIpMetadataRequestGeneration.get())
            assertEquals(
                "Не удалось подключиться: Обновите подписку: один из узлов цепочки больше недоступен.",
                profileError,
            )
            warpProfiles = emptyList()
            assertFalse(selection.isCurrent())
        }
    }

    @Test
    fun `a different engine selected during WARP registration prevents a stale save and startup`() {
        val response = CompletableDeferred<Result<String>>()
        configure { response.await() }
        with(desktop) {
            val generation = desktopIpMetadataRequestGeneration.get()
            val changed = userPreferences.copy(manualEngineId = "SINGBOX")
            try {
                connectDesktopEngine()
                awaitUi { warpRegistrationJob?.isActive == true }
                SwingUtilities.invokeAndWait { userPreferences = changed }
                response.complete(Result.success(offlineWarpIni))
                awaitUi { !autoConnectPending }
                assertEquals(changed, userPreferences)
                assertTrue(warpProfileStore.load().isEmpty())
                assertEquals(generation + 1, desktopIpMetadataRequestGeneration.get())
                assertReleased()
            } finally {
                response.cancel()
            }
        }
    }

    @Test
    fun `a user generated WARP profile still invalidates a prior selection`() = runBlocking {
        val selection = desktop.autoHistory.selection(listOf("network"), listOf("WARP"))
        desktop.persistRegisteredWarpProfile(localWarpSlot("Manual").profile)
        assertFalse(selection.isCurrent())
    }

    @Test
    fun `cancelling after partial progress releases the mirrors and never falls back`() {
        val attempts = AtomicInteger()
        val pending = AtomicInteger()
        val gate = CompletableDeferred<Result<String>>()
        configure {
            if (attempts.incrementAndGet() == 1) {
                Result.failure(IOException("Offline"))
            } else {
                pending.incrementAndGet()
                try {
                    gate.await()
                } finally {
                    pending.decrementAndGet()
                }
            }
        }
        with(desktop) {
            val generation = desktopIpMetadataRequestGeneration.get()
            try {
                connectDesktopEngine()
                awaitUi { warpRegistrationCurrent == 1 && pending.get() > 0 }
                assertEquals("1/${DesktopWarpAutoConfig.DEFAULT_MIRRORS.size}", warpRegistrationProgress)
                assertTrue(autoConnectCoordinator.cancel())
                awaitUi { !autoConnectPending }
                assertNull(profileError)
                assertEquals(generation + 1, desktopIpMetadataRequestGeneration.get())
                assertEquals(0, pending.get())
                assertTrue(warpProfiles.isEmpty())
                assertReleased()
            } finally {
                gate.cancel()
            }
        }
    }

    @Test
    fun `retry after cancelling registration starts only the newly saved profile`() {
        val retry = AtomicBoolean(false)
        val pending = AtomicInteger()
        val requests = AtomicInteger()
        configure {
            requests.incrementAndGet()
            if (retry.get()) {
                Result.success(offlineWarpIni)
            } else {
                pending.incrementAndGet()
                try {
                    awaitCancellation()
                } finally {
                    pending.decrementAndGet()
                }
            }
        }
        with(desktop) {
            val first = startDesktopEngine("WARP")
            try {
                awaitUi { pending.get() > 0 }
                assertTrue(cancelWarpConnect())
                assertEquals(DesktopEngineStartOutcome.Cancelled, first.get(10, TimeUnit.SECONDS))
                assertEquals(0, pending.get())
                assertEquals(0, starts.get())
                assertTrue(warpProfiles.isEmpty())
                assertFalse(cancelWarpConnect())

                retry.set(true)
                val second = startDesktopEngine("WARP").get(10, TimeUnit.SECONDS)
                assertTrue(second is DesktopEngineStartOutcome.Failed)
                assertTrue((second as DesktopEngineStartOutcome.Failed).cleanupComplete)
                assertEquals(1, starts.get())
                assertEquals(1, warpProfiles.size)
                assertNull(warpFirstConnectCancellation.get())
                assertFalse(warpRegistrationInProgress)

                val registrationRequests = requests.get()
                val third = startDesktopEngine("WARP").get(10, TimeUnit.SECONDS)
                assertTrue(third is DesktopEngineStartOutcome.Failed)
                assertTrue((third as DesktopEngineStartOutcome.Failed).cleanupComplete)
                assertEquals(2, starts.get())
                assertStartupPath(2)
                assertEquals(registrationRequests, requests.get())
                assertEquals(1, warpProfiles.size)
            } finally {
                cancelWarpConnect()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a late cancellation or removed selection invalidates the registered attempt`(remove: Boolean) {
        val response = CompletableDeferred<Result<String>>()
        configure { response.await() }
        with(desktop) {
            val previous = Job().also { it.complete() }
            warpRegistrationJob = previous
            val result = startDesktopEngine("WARP")
            try {
                awaitUi { warpRegistrationJob?.isActive == true }
                checkNotNull(warpRegistrationJob).invokeOnCompletion {
                    if (remove) {
                        warpProfiles = emptyList()
                    } else {
                        check(cancelWarpConnect())
                    }
                }
                response.complete(Result.success(offlineWarpIni))
                assertEquals(DesktopEngineStartOutcome.Cancelled, result.get(10, TimeUnit.SECONDS))
                assertEquals(!remove, warpProfiles.isNotEmpty())
                assertTrue(warpCooldownRemainingMs > 0)
                assertReleased()
            } finally {
                response.cancel()
            }
        }
    }

    @Test
    fun `a failed profile write keeps the mirror cooldown without publishing a usable slot`() {
        val requests = AtomicInteger()
        configure {
            requests.incrementAndGet()
            Result.success(offlineWarpIni)
        }
        with(desktop) {
            val expected = DesktopEngineStartOutcome.Failed(
                true,
                "Не удалось получить WARP-конфигурацию. Источники недоступны или вернули неверный профиль.",
            )
            blockWrites(DesktopPaths.current.warpProfiles()) {
                assertEquals(expected, startDesktopEngine("WARP").get(10, TimeUnit.SECONDS))
            }
            val initial = requests.get()
            assertTrue(initial > 0)
            assertTrue(warpCooldownRemainingMs > 0)
            assertEquals(expected, startDesktopEngine("WARP").get(10, TimeUnit.SECONDS))
            assertEquals(initial, requests.get())
            assertTrue(warpProfiles.isEmpty())
            assertTrue(warpProfileStore.load().isEmpty())
            assertNull(preferredWarpProfileId)
            assertReleased()
        }
    }

    @Test
    fun `a rejected duplicate cannot steal cancellation after registration finishes`() {
        val response = CompletableDeferred<Result<String>>()
        configure { response.await() }
        val accepted = AtomicBoolean()
        with(desktop) {
            val first = startDesktopEngine("WARP")
            try {
                awaitUi { warpRegistrationJob?.isActive == true }
                val duplicate = startDesktopEngine("WARP")
                assertEquals(DesktopEngineStartOutcome.Rejected, duplicate.get(5, TimeUnit.SECONDS))
                checkNotNull(warpRegistrationJob).invokeOnCompletion { accepted.set(cancelWarpConnect()) }
                response.complete(Result.success(offlineWarpIni))
                assertEquals(DesktopEngineStartOutcome.Cancelled, first.get(10, TimeUnit.SECONDS))
                assertTrue(accepted.get())
                assertEquals(1, warpProfiles.size)
                assertReleased()
            } finally {
                response.cancel()
            }
        }
    }

    @Test
    fun `closing the UI before the first connect dispatch leaves no stale cancellation handle`() {
        configure { error("Registration must not start") }
        lateinit var attempt: CompletableFuture<DesktopEngineStartOutcome>
        SwingUtilities.invokeAndWait {
            attempt = desktop.startDesktopEngine("WARP")
            desktop.coroutineScope.cancel()
        }
        awaitUi { attempt.isCompletedExceptionally }
        assertFalse(desktop.cancelWarpConnect())
        assertReleased()
    }
}
