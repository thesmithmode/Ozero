package ru.ozero.desktop

import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpRegistrationTransport
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.DesktopWarpProfileStore

internal val offlineWarpIni = """
    [Interface]
    PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
    Address = 172.16.0.2, 2606:4700:110:8af5:7421:75f0:3c0f:f366
    DNS = 1.1.1.1, 2606:4700:4700::1111
    MTU = 1280

    [Peer]
    PublicKey = ${DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY}
    AllowedIPs = 0.0.0.0/0, ::/0
    Endpoint = engage.cloudflareclient.com:4500
    PersistentKeepalive = 25
""".trimIndent()

internal fun DesktopWarpAutoConfig.useOfflineTransport(response: suspend () -> Result<String>) {
    val offline = DesktopWarpRegistrationTransport { _, _, _ -> response() }
    val field = DesktopWarpAutoConfig::class.java.getDeclaredField("transport")
    field.isAccessible = true
    field.set(this, offline)
    check(field.get(this) === offline)
}

@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainIsolatedRegistrationTest : MainOrchestrationFixture() {
    private val store get() = DesktopWarpProfileStore()
    private val preferences get() = DesktopPreferencesStore()

    private fun registration(
        response: suspend () -> Result<String>,
        homeConnection: DesktopWarpConnection? = null,
        scenario: ComposeUiTest.() -> Unit,
    ) {
        DesktopAppTestFixture(home, warpConnection = homeConnection ?: DesktopWarpConnection()).use { fixture ->
            if (homeConnection == null) fixture.navigationState.openHomeDestination(SettingsDestination.Warp)
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content(warpRuntimeSupport = windowsWarpSupport(serviceAvailable = homeConnection != null))
                }
                settle()
                runOnIdle { data.rememberedAppState().warpAutoConfig.useOfflineTransport(response) }
                scenario()
            }
        }
    }

    @Test
    fun firstConnectCancellationAndRegistrationFailureDoNotStartAnEgressSession() {
        val starts = AtomicInteger()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                starts.incrementAndGet()
                DesktopWarpConnection.StartupOutcome.Failed(IOException("offline"))
            },
            egressStartupOutcomeProvider = { _, _ ->
                starts.incrementAndGet()
                DesktopWarpConnection.StartupOutcome.Failed(IOException("offline"))
            },
        )
        preferences.save(DesktopUserPreferences(manualEngineId = "WARP", engineAutoPriority = listOf("WARP")))
        val pending = AtomicInteger()
        var cancel = true
        registration({
            if (cancel) {
                pending.incrementAndGet()
                try {
                    awaitCancellation()
                } finally {
                    pending.decrementAndGet()
                }
            }
            Result.failure(IOException("offline"))
        }, connection) {
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState { pending.get() > 0 }
            click(onNodeWithContentDescription("Отменить подключение"))
            awaitState {
                pending.get() == 0 &&
                    onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1
            }
            cancel = false
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState { DesktopLogStore().readRecent().any { "Profile registration failed" in it } }
            assertEquals(0, starts.get())
            assertTrue(store.load().isEmpty())
            assertNull(preferences.load().selectedServerId)
        }
    }

    @Test
    fun firstConnectPersistsBeforeEgressAndReusesSelectionAfterEgressFailure() {
        val starts = AtomicInteger()
        val requests = AtomicInteger()
        val consents = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val standaloneStarts = AtomicInteger()
        val egressStarts = AtomicInteger()
        fun failStart(profile: DesktopWarpProfile): DesktopWarpConnection.StartupOutcome {
            val slot = store.load().single()
            check(slot.profile.runtimeConfig() == profile.runtimeConfig())
            check(preferences.load().selectedServerId == "warp-profile-${slot.id}")
            starts.incrementAndGet()
            return DesktopWarpConnection.StartupOutcome.Failed(IOException("offline"))
        }
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { profile, _ ->
                standaloneStarts.incrementAndGet()
                failStart(profile)
            },
            standaloneConsentObserver = { consent -> consents += consent },
            egressStartupOutcomeProvider = { profile, consent ->
                egressStarts.incrementAndGet()
                consents += consent
                failStart(profile)
            },
        )
        preferences.save(DesktopUserPreferences(manualEngineId = "WARP", engineAutoPriority = listOf("WARP")))
        registration({
            requests.incrementAndGet()
            Result.success(offlineWarpIni)
        }, connection) {
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState { starts.get() == 1 }
            val first = requests.get()
            assertTrue(first > 0)
            awaitState { onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1 }
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState { starts.get() == 2 }
            // Neither attempt observed an exact active foreign route. Reusing a
            // saved registration must not automatically authorize VPN handover.
            assertEquals(listOf(false, false), consents.toList())
            val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
            assertEquals(if (windows) 2 else 0, standaloneStarts.get())
            assertEquals(if (windows) 0 else 2, egressStarts.get())
            assertEquals(first, requests.get())
            assertEquals(1, store.load().size)
        }
    }

    @Test
    fun failedRegistrationCanRetryAndSelectTheSavedProfile() {
        var fail = true
        registration({ if (fail) Result.failure(IOException("offline")) else Result.success(offlineWarpIni) }) {
            click("Сгенерировать")
            awaitMessage("Не удалось получить WARP-конфигурацию. Источники недоступны или вернули неверный профиль.")
            assertTrue(store.load().isEmpty())
            assertNull(preferences.load().selectedServerId)
            fail = false
            click("Сгенерировать")
            awaitState { preferences.load().selectedServerId != null }
            val slot = store.load().single()
            assertEquals("warp-profile-${slot.id}", preferences.load().selectedServerId)
            assertEquals("engage.cloudflareclient.com:4500", slot.profile.config.peerEndpoint)
            onNodeWithTag("warp_generate_button").assertIsNotEnabled()
        }
    }

    @Test
    fun cancellingRegistrationDisposesPendingMirrorsWithoutChangingSelection() {
        val active = AtomicInteger()
        registration({
            active.incrementAndGet()
            try {
                awaitCancellation()
            } finally {
                active.decrementAndGet()
            }
        }) {
            click("Сгенерировать")
            awaitState { active.get() > 0 }
            click("Отменить генерацию")
            awaitState { active.get() == 0 }
            onNodeWithTag("warp_generate_button").assertIsEnabled()
            assertTrue(store.load().isEmpty())
            assertNull(preferences.load().selectedServerId)
        }
    }

    @Test
    fun generatedProfileSurvivesASelectionWriteFailureAndIsReusedOnRetry() {
        registration({ Result.success(offlineWarpIni) }) {
            blockWrites(DesktopPaths.current.preferences()) {
                click("Сгенерировать")
                awaitMessage(
                    "Не удалось получить WARP-конфигурацию. Источники недоступны или вернули неверный профиль.",
                )
                assertEquals(1, store.load().size)
            }
        }
        val slot = store.load().single()
        assertNull(preferences.load().selectedServerId)
        registration({ Result.success(offlineWarpIni) }) {
            click("Сгенерировать")
            awaitState { preferences.load().selectedServerId == "warp-profile-${slot.id}" }
            assertEquals(slot.id, store.load().single().id)
        }
    }

    @Test
    fun registrationDoesNotReplaceAnySlotWhenTheProfileLimitIsReached() {
        val existing = localWarpSlot("Original")
        val full = List(50) { DesktopWarpProfileSlot(name = "Local-$it", profile = existing.profile) }
        store.save(full)
        registration({ Result.success(offlineWarpIni) }) {
            click("Сгенерировать")
            awaitMessage("Достигнут лимит сохранённых WARP-профилей.")
            // The warning is displayed before its asynchronous diagnostic write has finished.
            // Wait for the actual record before JUnit starts deleting this isolated Windows home.
            awaitState { DesktopLogStore().readRecent().any { "Profile registration failed" in it } }
            assertEquals(full.map { it.id }, store.load().map { it.id })
            assertNull(preferences.load().selectedServerId)
        }
    }
}

internal fun CompositionData.rememberedAppState(): DesktopAppState =
    rememberedObjects().filterIsInstance<DesktopAppState>().distinct().single()

private fun CompositionData.rememberedObjects(): Sequence<Any?> = sequence {
    for (group in compositionGroups) {
        yieldAll(group.data)
        yieldAll(group.rememberedObjects())
    }
}
