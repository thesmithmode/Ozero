package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.warpProfileAction

internal fun localWarpSlot(name: String): DesktopWarpProfileSlot {
    val parsed = DesktopWarpProfile.parse(
        """
        [Interface]
        PrivateKey = ${Base64.getEncoder().encodeToString(ByteArray(32) { 1 })}
        Address = 10.64.0.2/32
        DNS = 1.1.1.1
        MTU = 1280
        Jc = 5
        Jmin = 100
        Jmax = 200

        [Peer]
        PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        AllowedIPs = 0.0.0.0/0
        Endpoint = 198.51.100.11:2408
        PersistentKeepalive = 25
        """.trimIndent(),
    )
    return DesktopWarpProfileSlot(name = name, profile = (parsed as DesktopWarpProfileResult.Parsed).profile)
}

@OptIn(ExperimentalTestApi::class)
internal class MainWarpSessionLifecycleTest : MainOrchestrationFixture() {
    @Test
    fun `failed startup creates no history and retry closes one verified session before a runtime failure`() {
        val slot = localWarpSlot("Local")
        var outcome: () -> DesktopWarpConnection.StartupOutcome = {
            DesktopWarpConnection.StartupOutcome.Failed(IOException("synthetic startup failure"))
        }
        val connection = DesktopWarpConnection(startupOutcomeProvider = { _, _ -> outcome() })
        val traffic = DesktopTrafficStatsStore()
        val exits = CompletableFuture<Int>()
        val closes = AtomicInteger()
        val fixture = DesktopAppTestFixture(
            home,
            trafficStatsStore = traffic,
            warpConnection = connection,
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): Nothing = error("Import must be blocked while connected")
                override fun requestPassword(confirm: Boolean): Nothing = error("No password expected")
            },
        )
        app(SettingsDestination.Backup, fixture) {
            fun connect() = connection.connect(slot.profile, slot.name).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete, connect())
            awaitState { fixture.logStore.readRecent().any { "WARP" in it && "ERROR" in it } }
            assertTrue(traffic.load().isEmpty())

            outcome = {
                DesktopWarpConnection.StartupOutcome.Started(AutoCloseable { closes.incrementAndGet() })
            }
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, connect())
            assertTrue(connection.markVerified())
            awaitState { traffic.load().singleOrNull()?.status == DesktopSessionStatus.RUNNING }
            awaitState { fixture.logStore.readRecent().any { "WARP" in it && "VERIFIED" in it } }
            settle()
            confirmBackupImport()
            awaitMessage("Перед восстановлением завершите все операции VPN и подписок.")
            runOnIdle { fixture.navigationState.openTab(DesktopTab.Home) }
            settle()
            click(onNodeWithContentDescription("Отключить VPN"))
            awaitState { traffic.load().singleOrNull()?.status == DesktopSessionStatus.DISCONNECTED }
            val first = traffic.load().single()
            assertEquals("WARP", first.engineId)
            assertTrue(checkNotNull(first.endedAt) >= first.startedAt)
            assertEquals(1, closes.get())

            outcome = {
                DesktopWarpConnection.StartupOutcome.Started(AutoCloseable { closes.incrementAndGet() }, onExit = exits)
            }
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, connect())
            awaitState { traffic.load().size == 2 }
            exits.complete(19)
            awaitState { traffic.load().any { it.status == DesktopSessionStatus.FAILED } }
            assertTrue(connection.snapshot().sessionPresent)
            connection.disconnect()
            awaitState { connection.snapshot().state == DesktopWarpConnection.State.STOPPED }
            assertFalse(connection.snapshot().sessionPresent)
            assertEquals(2, closes.get())
            val second = traffic.load().single { it.id != first.id }
            assertEquals("WARP", second.engineId)
            assertEquals(DesktopSessionStatus.FAILED, second.status)
            assertTrue(checkNotNull(second.endedAt) >= second.startedAt)
            assertTrue(first in traffic.load())
        }
        assertEquals(2, DesktopTrafficStatsStore().load().size)
        assertEquals(2, closes.get())
    }

    @Test
    fun `import retries after storage failure and rename preserves selected profile identity`() {
        val store = DesktopWarpProfileStore()
        val original = localWarpSlot("Ozero-1")
        store.save(listOf(original))
        val file = home.resolve(".conf").toFile().apply { writeText(original.profile.render()) }
        app(SettingsDestination.Warp) { fixture ->
            fixture.warpProfileFile = file
            blockWrites(DesktopPaths.current.warpProfiles()) {
                click("Импорт из файла .conf")
                awaitMessage("Не удалось сохранить профиль WARP на устройстве.")
            }
            assertEquals(original.id, store.load().single().id)
            click("Импорт из файла .conf")
            awaitState { store.load().size == 2 }
            val copy = store.load().single { it.id != original.id }
            assertEquals("Ozero-2", copy.name)
            assertEquals("warp-profile-${copy.id}", DesktopPreferencesStore().load().selectedServerId)
            click(onAllNodesWithText("Ozero-1").filterToOne(isSelectable()))
            assertEquals("warp-profile-${original.id}", DesktopPreferencesStore().load().selectedServerId)
            click(onAllNodesWithText("Ozero-2").filterToOne(isSelectable()))
            assertEquals("warp-profile-${copy.id}", DesktopPreferencesStore().load().selectedServerId)
            click(warpProfileAction("Ozero-2", edit = true))
            onNode(hasSetTextAction() and hasText("Ozero-2")).performTextReplacement("  Secondary  ")
            settle()
            click("Сохранить")
            val renamed = store.load()
            assertEquals(listOf("Ozero-1", "Secondary"), renamed.map { it.name })
            assertEquals(listOf(original.id, copy.id), renamed.map { it.id })
            assertNotEquals(original.id, copy.id)
            assertEquals("warp-profile-${copy.id}", DesktopPreferencesStore().load().selectedServerId)
        }
    }

    @Test
    fun `profile limit rejects import without changing selection or persisted order`() {
        val original = localWarpSlot("Ozero-1")
        val slots = (1..50).map { DesktopWarpProfileSlot(name = "Ozero-$it", profile = original.profile) }
        val store = DesktopWarpProfileStore()
        store.save(slots)
        val file = home.resolve("limit.conf").toFile().apply { writeText(original.profile.render()) }
        app(SettingsDestination.Warp) { fixture ->
            fixture.warpProfileFile = file
            click("Импорт из файла .conf")
            awaitMessage("Достигнут лимит сохранённых WARP-профилей.")
            assertEquals(slots.map { it.id }, store.load().map { it.id })
            assertEquals(null, DesktopPreferencesStore().load().selectedServerId)
        }
    }
}
