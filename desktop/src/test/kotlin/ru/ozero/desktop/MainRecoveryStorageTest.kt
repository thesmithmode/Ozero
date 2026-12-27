package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class MainRecoveryStorageTest : MainOrchestrationFixture() {
    private var outcome: () -> DesktopWarpConnection.StartupOutcome = {
        DesktopWarpConnection.StartupOutcome.Started(AutoCloseable { closes.incrementAndGet() })
    }
    private val warp = DesktopWarpConnection(startupOutcomeProvider = { _, _ -> outcome() })
    private val slot = localWarpSlot("Recovery")
    private val closes = AtomicInteger()

    private fun connect() {
        assertEquals(
            DesktopWarpConnection.StartupAttemptResult.Active,
            warp.connect(slot.profile, slot.name).get(5, TimeUnit.SECONDS),
        )
    }

    private fun ComposeUiTest.waitForLog(text: String) {
        awaitState { onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `an imported link survives a failed save and persists only its selection fingerprint`() {
        val store = DesktopPreferencesStore()
        val before = DesktopUserPreferences(manualEngineId = "SINGBOX")
        store.save(before)
        val address = "fresh.example"
        val id = "00000000-0000-4000-8000-000000000000"
        val link = "vless://$id@$address:443?encryption=none&security=tls&sni=$address#Offline"
        app(SettingsDestination.Singbox) {
            locateSingbox(hasSetTextAction() and hasText("Ссылки серверов")).performTextReplacement(link)
            settle()
            click(singboxText("Разобрать ссылки"))
            click(singboxText("Выбрать"))
            blockWrites(DesktopPaths.current.preferences()) {
                click(singboxText("Сохранить выбранный профиль"))
                singboxText("Не удалось сохранить выбор профиля в настройках ПК.").assertExists()
            }
            assertEquals(before, store.load())
            singboxText("Сохранить выбранный профиль").assertIsEnabled()
            click(singboxText("Сохранить выбранный профиль"))
            singboxText("Выбор сохранён").assertIsNotEnabled()
            val selected = checkNotNull(store.load().selectedServerId)
            assertTrue(selected.matches(Regex("sb-[a-f0-9]{48}")))
            val savedProfile = checkNotNull(DesktopSingboxProfileStore().load())
            assertTrue(address in savedProfile.sourceJson)
            assertEquals(savedProfile.desktopSelectionId(), selected)
            assertEquals(before.copy(lastEngineId = "singbox", selectedServerId = selected), store.load())
            val contents = Files.readString(DesktopPaths.current.preferences())
            assertFalse(address in contents || id in contents)
        }
        app(SettingsDestination.Singbox) {
            locateSingbox(hasTestTag("desktop-singbox-profile-actions")).performClick()
            onNodeWithText("Экспортировать JSON-профиль").assertIsEnabled()
            val savedProfile = checkNotNull(DesktopSingboxProfileStore().load())
            assertTrue(address in savedProfile.sourceJson)
            assertEquals(savedProfile.desktopSelectionId(), store.load().selectedServerId)
            singboxText("Выбор сохранён").assertIsNotEnabled()
        }
    }

    @Test
    fun `read and write failures in diagnostics recover on reconnect without losing earlier entries`() {
        val log = DesktopLogStore(home.resolve("logs/events.log"))
        val fixture = DesktopAppTestFixture(home, logStore = log, warpConnection = warp)
        app(SettingsDestination.Logs, fixture) {
            waitForLog("Desktop запущен")
            val writeError = "Не удалось сохранить журнал на этом устройстве."
            val readError = "Не удалось прочитать журнал на этом устройстве."
            blockWrites(log.location()) {
                click("Обновить")
                awaitMessage(readError)
                val successfulStartup = outcome
                outcome = {
                    DesktopWarpConnection.StartupOutcome.Failed(IOException("Unavailable local interface"))
                }
                assertEquals(
                    DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                    warp.connect(slot.profile, slot.name).get(5, TimeUnit.SECONDS),
                )
                awaitMessage(writeError)
                click("Обновить")
                awaitMessage(readError)
                outcome = successfulStartup
                connect()
                awaitMessage(writeError)
            }
            click("Обновить")
            awaitState { onAllNodesWithText(writeError).fetchSemanticsNodes().isEmpty() }
            waitForLog("Desktop запущен")
            assertTrue(warp.markVerified())
            awaitState { log.readRecent().any { "WARP" in it && "VERIFIED" in it } }
            warp.disconnect()
            awaitState { log.readRecent().any { "WARP" in it && "STOPPED" in it } }
            onNodeWithText(readError).assertDoesNotExist()
            assertEquals(1, closes.get())
        }
    }

    @Test
    fun `WARP history retries a failed finish after a failed start and a clean reconnect`() {
        val store = DesktopTrafficStatsStore()
        val path = DesktopPaths.current.trafficHistory()
        val fixture = DesktopAppTestFixture(home, trafficStatsStore = store, warpConnection = warp)
        app(SettingsDestination.TrafficStats, fixture) {
            blockWrites(path) {
                connect()
                awaitMessage("Не удалось сохранить WARP-сессию в истории статистики.")
                assertTrue(store.load().isEmpty())
                warp.disconnect()
                awaitState { fixture.logStore.readRecent().any { "WARP" in it && "STOPPED" in it } }
            }
            connect()
            awaitState { store.load().singleOrNull()?.status == DesktopSessionStatus.RUNNING }
            val session = store.load().single()
            blockWrites(path) {
                warp.disconnect()
                awaitMessage("Не удалось завершить WARP-сессию в истории статистики.")
                assertEquals(session, store.load().single())
            }
            awaitState { store.load().single().status == DesktopSessionStatus.DISCONNECTED }
            assertEquals(session.id, store.load().single().id)
            assertEquals(store.load(), DesktopTrafficStatsStore().load())
            assertEquals(2, closes.get())
        }
    }

    @Test
    fun `failed history deletion and clear roll back both memory and disk until explicit retry`() {
        val store = DesktopTrafficStatsStore()
        val now = System.currentTimeMillis()
        val id = store.startSession("WARP", now - 60_000)
        store.finishSession(id, now - 1_000)
        val before = store.load()
        app(SettingsDestination.TrafficStats, DesktopAppTestFixture(home, trafficStatsStore = store)) {
            val list = onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
            val delete = "desktop-traffic-session-delete-$id"
            list.performScrollToNode(hasText("История сессий", substring = true))
            click(onNodeWithText("История сессий", substring = true))
            blockWrites(DesktopPaths.current.trafficHistory()) {
                list.performScrollToNode(hasTestTag(delete))
                click(onNodeWithTag(delete))
                list.performScrollToIndex(0)
                awaitMessage("Не удалось удалить сессию из истории статистики.")
                assertEquals(before, store.load())
                list.performScrollToNode(hasText("Очистить"))
                click("Очистить")
                click(onAllNodesWithText("Очистить")[1])
                list.performScrollToIndex(0)
                awaitMessage("Не удалось очистить историю статистики.")
                assertEquals(before, store.load())
            }
            assertEquals(before, DesktopTrafficStatsStore().load())
            list.performScrollToNode(hasTestTag(delete))
            click(onNodeWithTag(delete))
            awaitState { store.load().isEmpty() }
            assertTrue(DesktopTrafficStatsStore().load().isEmpty())
        }
    }
}
