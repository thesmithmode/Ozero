package ru.ozero.desktop

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.MAX_SINGBOX_CHAIN_PROFILES
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

internal class MainDesktopActionRecoveryCoverageTest : MainDesktopActionFixture() {
    @Test
    fun `chain edits reject stale rows and preserve the selected primary`() {
        val group = cachedSource("Chain")
        val (primary, wrapper) = group.profiles
        with(desktop) {
            subscriptionGroups = listOf(group)
            changeSingboxChainMember(wrapper.id, true)
            assertFalse(Files.exists(DesktopPaths.current.preferences()))

            selectSubscriptionProfile(primary)
            val selected = userPreferences
            changeSingboxChainMember(primary.id, true)
            changeSingboxChainMember("removed", true)
            changeSingboxChainMember(wrapper.id, false, missingSnapshot = emptyList())
            assertEquals(selected, userPreferences)

            changeSingboxChainMember(wrapper.id, true)
            assertEquals(listOf(wrapper.id), preferencesStore.load().singboxChainProfileIds)
            changeSingboxChainMember(wrapper.id, true)
            changeSingboxChainMember(wrapper.id, false, missingSnapshot = listOf(wrapper.id))
            assertEquals(listOf(wrapper.id), userPreferences.singboxChainProfileIds)

            subscriptionGroups = emptyList()
            changeSingboxChainMember(wrapper.id, false)
            assertEquals(listOf(wrapper.id), preferencesStore.load().singboxChainProfileIds)
            changeSingboxChainMember(wrapper.id, false, missingSnapshot = listOf("earlier", wrapper.id))
            assertEquals(listOf(wrapper.id), preferencesStore.load().singboxChainProfileIds)
            subscriptionStoreAvailable = false
            changeSingboxChainMember(wrapper.id, false, missingSnapshot = listOf(wrapper.id))
            subscriptionStoreAvailable = true
            refreshingSubscriptionId = group.id
            changeSingboxChainMember(wrapper.id, false, missingSnapshot = listOf(wrapper.id))
            refreshingSubscriptionId = null
            assertEquals(listOf(wrapper.id), preferencesStore.load().singboxChainProfileIds)
            changeSingboxChainMember(wrapper.id, false, missingSnapshot = listOf(wrapper.id))
            assertTrue(preferencesStore.load().singboxChainProfileIds.isEmpty())
            assertEquals(selected.selectedServerId, userPreferences.selectedServerId)
        }
    }

    @Test
    fun `chain edits honor capacity busy state and failed persistence`() {
        val group = cachedSource("Chain")
        val (primary, wrapper) = group.profiles
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(group)
            selectSubscriptionProfile(primary)
            val selected = userPreferences
            val full = List(MAX_SINGBOX_CHAIN_PROFILES) { it.toString().padStart(64, '0') }
            userPreferences = selected.copy(singboxChainProfileIds = full)
            changeSingboxChainMember(wrapper.id, true)
            assertEquals("В цепочке может быть не более $MAX_SINGBOX_CHAIN_PROFILES узлов.", profileSaveError)
            assertEquals(full, userPreferences.singboxChainProfileIds)
            userPreferences = selected

            refreshingSubscriptionId = group.id
            changeSingboxChainMember(wrapper.id, true)
            refreshingSubscriptionId = null
            desktopBackupRestoring = true
            changeSingboxChainMember(wrapper.id, true)
            desktopBackupRestoring = false
            subscriptionStoreAvailable = false
            changeSingboxChainMember(wrapper.id, true)
            subscriptionStoreAvailable = true
            assertEquals(selected, userPreferences)

            blockWrites(DesktopPaths.current.preferences()) { changeSingboxChainMember(wrapper.id, true) }
            assertEquals("Не удалось сохранить цепочку sing-box.", profileSaveError)
            assertEquals(selected, userPreferences)
            assertEquals(selected, preferencesStore.load())
            changeSingboxChainMember(wrapper.id, true)
            assertNull(profileSaveError)
            assertEquals(listOf(wrapper.id), preferencesStore.load().singboxChainProfileIds)
        }
    }

    @Test
    fun `invalid subscription input and unavailable catalog leave stored sources intact`() {
        val group = cachedSource("Source")
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(group)
            subscriptionStore.save(subscriptionGroups)
            assertFalse(addSubscription("Bad", "file:///tmp/list"))
            assertEquals("Введите полный URL подписки, начинающийся с http:// или https://.", subscriptionError)
            subscriptionError = null
            subscriptionStoreAvailable = false
            assertFalse(addSubscription("New", "https://example.org/list"))
            subscriptionStoreAvailable = true
            refreshingSubscriptionId = group.id
            assertFalse(addSubscription("New", "https://example.org/list"))
            refreshingSubscriptionId = null
            desktopBackupRestoring = true
            assertFalse(addSubscription("New", "https://example.org/list"))
            desktopBackupRestoring = false
            assertEquals(listOf(group), subscriptionStore.load())
            assertEquals(listOf(group), subscriptionGroups)
            assertNull(subscriptionError)
        }
    }

    @Test
    fun `backup password is cleared if VPN starts while the dialog is open`() {
        val password = "secret".toCharArray()
        var dialogs = 0
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File {
                    assertFalse(save)
                    dialogs++
                    return home.resolve("unused.ozb").toFile()
                }

                override fun requestPassword(confirm: Boolean): CharArray {
                    assertFalse(confirm)
                    desktopBackupBusy = true
                    return password
                }
            }
            importDesktopBackupCategories(setOf(BackupCategory.CORE))
            assertEquals(1, dialogs)
            assertEquals("Перед восстановлением завершите все операции VPN и подписок.", desktopBackupMessage)
            assertTrue(password.all { it == '\u0000' })
            assertFalse(desktopBackupRestoring)
            desktopBackupBusy = false
        }
    }

    @Test
    fun `unreadable preferences prevent a core export from replacing an existing backup`() {
        val preferences = DesktopPaths.current.preferences()
        Files.createDirectories(preferences.parent)
        Files.writeString(preferences, "languageTag=\\uZZZZ\n")
        val destination = home.resolve("existing.backup")
        Files.writeString(destination, "previous backup")
        val password = "secret".toCharArray()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File {
                    assertTrue(save)
                    return destination.toFile()
                }

                override fun requestPassword(confirm: Boolean): CharArray {
                    assertTrue(confirm)
                    return password
                }
            }
            exportDesktopBackup(setOf(BackupCategory.CORE))
        }
        awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
        assertEquals(
            "Не удалось прочитать настройки приложения, поэтому резервная копия не создана.",
            desktop.desktopBackupMessage,
        )
        assertEquals("previous backup", Files.readString(destination))
        assertTrue(password.all { it == '\u0000' })
    }

    @Test
    fun `stale takeover cannot prepare or clear the current connection state`() {
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val stale = PolicySession(policy, "fptn", "1.1.1.1")
        with(desktop) {
            fptnConnectionError = "previous error"
            var prepared = false
            disconnectPolicyForTakeover(stale) {
                prepared = true
                true
            }
            assertFalse(prepared)
            assertEquals("previous error", fptnConnectionError)
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `unknown and incomplete engines fail without acquiring a session`() {
        with(desktop) {
            for ((engine, message) in listOf(
                "UNKNOWN" to "Для этого движка на ПК ещё не подключён runtime.",
                "SINGBOX" to "Импортируйте профиль sing-box в настройках движка.",
                "MASQUE" to "Зарегистрируйте MASQUE-профиль перед подключением.",
            )) {
                val result = startIdleDesktopEngineAttempt(engine, false, null, null).get(5, TimeUnit.SECONDS)
                assertEquals(DesktopEngineStartOutcome.Failed(true, message), result)
                assertNull(policyRuntime.currentPolicySession)
                assertNull(activeEngineId)
            }
        }
    }

    @Test
    fun `cancelled URnetwork attempts release their ownership`() {
        with(desktop) {
            userPreferences = userPreferences.copy(urNetworkTermsAccepted = false)
            val cancelled = DesktopEngineSwitch.Cancellation("URNETWORK").apply { cancel() }
            assertEquals(
                DesktopEngineStartOutcome.Cancelled,
                startIdleDesktopEngineAttempt("URNETWORK", false, null, cancelled).get(5, TimeUnit.SECONDS),
            )
            assertNull(policyRuntime.currentPolicySession)
            assertNull(activeEngineId)
        }
    }

    @Test
    fun `failed connection completion clears pending and drops a queued switch`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            autoConnectPending = true
            homeSwitchQueued = true
            homeSwitchSelection = DesktopHomeSwitchSelection("WARP", "SINGBOX")
            finishDesktopConnect(null, IOException("lost result"), "WARP")
            assertFalse(autoConnectPending)
            assertFalse(homeSwitchQueued)
            assertNull(homeSwitchSelection)
            assertFalse(homeFailureCleanupComplete)
            assertTrue(checkNotNull(profileError).contains("Очистите текущий сеанс"))
        }
    }
}

internal class DesktopConnectRecoveryHelpersTest {
    @Test
    fun `cancellation signals every starting owner even after one accepts`() {
        val signalled = mutableListOf<String>()
        assertTrue(
            cancelDesktopStarts(
                {
                    signalled += "policy"
                    true
                },
                {
                    signalled += "engine"
                    false
                },
            ),
        )
        assertEquals(listOf("policy", "engine"), signalled)
        assertFalse(cancelDesktopStarts({ false }, { false }))
        assertFalse(cancelDesktopStarts())
    }

    @Test
    fun `lookup publication cancels stale and competing jobs without replacing the owner`() {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        try {
            fun lookup() = DesktopIpMetadataLookup(
                scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }, "SINGBOX",
            )
            val published = AtomicReference<DesktopIpMetadataLookup?>()
            val stale = lookup()
            assertFalse(publishDesktopIpLookup(stale, published, { false }))
            assertTrue(stale.job.isCancelled)
            val owner = lookup()
            assertTrue(publishDesktopIpLookup(owner, published, { true }))
            val competing = lookup()
            assertFalse(publishDesktopIpLookup(competing, published, { true }))
            assertTrue(competing.job.isCancelled)
            assertSame(owner, published.get())
            owner.job.cancel()
            assertNull(published.get())

            val changed = lookup()
            var current = true
            assertFalse(publishDesktopIpLookup(changed, published, { current }) { current = false })
            assertTrue(changed.job.isCancelled)
            assertNull(published.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `connection errors distinguish wrapped cancellation from unknown failures`() {
        val wrappedCancellation = CompletionException(ExecutionException(CancellationException()))
        assertNull(engineStartError(null, wrappedCancellation, "fallback"))
        assertEquals(
            "cancelled",
            engineStartError(DesktopEngineStartOutcome.Cancelled, null, "fallback", cancelled = "cancelled"),
        )
        assertEquals(
            "rejected",
            engineStartError(DesktopEngineStartOutcome.Rejected, null, "fallback", rejected = "rejected"),
        )
        assertEquals("io", engineStartError(null, IOException("io"), "fallback"))
        assertEquals("exception", engineStartError(null, Exception(), "fallback", exceptionFallback = "exception"))
        assertEquals("fallback", engineStartError(null, null, "fallback"))
    }

    @Test
    fun `local selection fingerprints reject incomplete uppercase and non hex ids`() {
        assertTrue("a".repeat(48).isLocalSingboxFingerprint())
        for (invalid in listOf("a".repeat(47), "a".repeat(49), "A".repeat(48), "g".repeat(48), "")) {
            assertFalse(invalid.isLocalSingboxFingerprint())
        }
    }
}
