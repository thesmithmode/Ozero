package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

internal fun cachedSource(name: String, order: Int = 0): DesktopSubscriptionGroup {
    val id = DesktopSubscriptionStore.newGroupId()
    val profiles = listOf("Zulu", "Alpha").mapIndexed { index, label ->
        val json = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
             "outbounds":[{"type":"socks","server":"node$index.example","server_port":443}]}
        """.trimIndent()
        DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(id, json), "$name $label", json)
    }
    return DesktopSubscriptionGroup(
        id = id,
        name = name,
        url = "https://source.example/list/$order",
        autoUpdate = false,
        lastUpdated = System.currentTimeMillis(),
        userOrder = order,
        serverCount = profiles.size,
        profiles = profiles,
    )
}

@OptIn(ExperimentalTestApi::class)
internal class MainSubscriptionOrchestrationTest : MainOrchestrationFixture() {
    @Test
    fun `selecting a chain member promotes it to primary and removing its source clears both roles`() {
        val group = cachedSource("Primary")
        val store = DesktopSubscriptionStore()
        store.save(listOf(group))
        val preferences = DesktopPreferencesStore()
        val (first, second) = group.profiles
        val initial = DesktopUserPreferences(manualEngineId = "SINGBOX")
        preferences.save(initial)
        app(SettingsDestination.Singbox) {
            blockWrites(DesktopPaths.current.preferences()) {
                click(onAllNodesWithText("Выбрать")[0])
                onNodeWithText("Не удалось сохранить выбор профиля в настройках ПК.").assertExists()
            }
            assertEquals(initial, preferences.load())
            click(onAllNodesWithText("Выбрать")[0])
            assertEquals("sb-${first.id}", preferences.load().selectedServerId)
            onNodeWithText("Выбран").assertIsNotEnabled()
            blockWrites(DesktopPaths.current.preferences()) {
                click(onAllNodesWithText("Добавить в цепочку")[1])
                onNodeWithText("Не удалось сохранить цепочку sing-box.").assertExists()
            }
            assertTrue(preferences.load().singboxChainProfileIds.isEmpty())
            click(onAllNodesWithText("Добавить в цепочку")[1])
            assertEquals(listOf(second.id), preferences.load().singboxChainProfileIds)
            click("Узел 1")
            assertTrue(preferences.load().singboxChainProfileIds.isEmpty())
            click(onAllNodesWithText("Добавить в цепочку")[1])
            click("Выбрать")
            val promoted = preferences.load()
            assertEquals("singbox", promoted.lastEngineId)
            assertEquals("sb-${second.id}", promoted.selectedServerId)
            assertTrue(promoted.singboxChainProfileIds.isEmpty())
            click(onAllNodesWithText("Добавить в цепочку")[0])
            assertEquals(listOf(first.id), preferences.load().singboxChainProfileIds)
        }
        app(SettingsDestination.Singbox) {
            onNodeWithText("Узел 1").assertExists()
            onNodeWithText("Выбран").assertIsNotEnabled()
            blockWrites(DesktopPaths.current.subscriptions()) {
                removeSource(group.id)
                onNodeWithText("Не удалось удалить подписку.").assertExists()
            }
            assertEquals(listOf(group), store.load())
            removeSource(group.id)
            assertTrue(store.load().isEmpty())
            assertNull(preferences.load().selectedServerId)
            assertTrue(preferences.load().singboxChainProfileIds.isEmpty())
            assertEquals("SINGBOX", preferences.load().manualEngineId)
        }
    }

    @Test
    fun `Auto radio commits the mode and restores it without a fake selected profile`() {
        val group = autoSubscription("first.example", "second.example")
        DesktopSubscriptionStore().save(listOf(group))
        val preferences = DesktopPreferencesStore()
        app(SettingsDestination.Singbox) {
            val auto = onNodeWithTag("singbox_auto_mode_item")
            auto.assertIsNotSelected()
            click(auto)
            auto.assertIsSelected()
            assertTrue(preferences.load().singboxAutoSelect)
            onNodeWithText("Доступные серверы: 2").assertExists()
            onNodeWithText("Выбран").assertDoesNotExist()
        }
        app(SettingsDestination.Singbox) {
            onNodeWithTag("singbox_auto_mode_item").assertIsSelected()
            onNodeWithText("Доступные серверы: 2").assertExists()
            click(onAllNodesWithText("Выбрать")[0])
            onNodeWithTag("singbox_auto_mode_item").assertIsNotSelected()
            assertFalse(preferences.load().singboxAutoSelect)
        }
    }

    @Test
    fun `cached groups reorder in both directions and a local rename preserves profile metadata`() {
        val store = DesktopSubscriptionStore()
        val initial = listOf(cachedSource("North"), cachedSource("South", 1))
        store.save(initial)
        app(SettingsDestination.Singbox) {
            onAllNodesWithText("↑")[0].assertIsNotEnabled()
            onAllNodesWithText("↓")[1].assertIsNotEnabled()
            blockWrites(DesktopPaths.current.subscriptions()) {
                click(onAllNodesWithText("↓")[0])
                onNodeWithText("Не удалось изменить порядок подписок.").assertExists()
            }
            assertEquals(initial, store.load())
            click(onAllNodesWithText("↓")[0])
            assertEquals(listOf(initial[1].copy(userOrder = 0), initial[0].copy(userOrder = 1)), store.load())
            click(onAllNodesWithText("↑")[1])
            assertEquals(initial, store.load())

            blockWrites(DesktopPaths.current.subscriptions()) {
                renameFirst("Blocked")
                onNodeWithText("Не удалось сохранить подписку. Проверьте название и URL.").assertExists()
            }
            assertEquals(initial, store.load())
            onNode(hasSetTextAction() and hasText("Blocked")).performTextReplacement("  Renamed  ")
            settle()
            click("Сохранить подписку")
            assertEquals(listOf(initial.first().copy(name = "Renamed"), initial.last()), store.load())
        }
    }

    private fun ComposeUiTest.switchFor(label: String) = onNode(
        isToggleable() and SemanticsMatcher("switch in the row labelled '$label'") { toggle ->
            val top = toggle.positionInRoot.y
            val bottom = top + toggle.size.height
            val sameRow = SemanticsMatcher("overlaps the switch vertically") { text ->
                text.positionInRoot.y < bottom && text.positionInRoot.y + text.size.height > top
            }
            hasAnySibling(hasText(label) and sameRow).matches(toggle)
        },
    )

    @Test
    fun `sorting and per source switches retry failed writes while retaining the offline cache`() {
        val group = cachedSource("Local").copy(allowInsecureTls = true)
        val store = DesktopSubscriptionStore()
        store.save(listOf(group))
        val preferences = DesktopPreferencesStore()
        preferences.save(DesktopUserPreferences())
        app(SettingsDestination.Singbox) {
            val sort = switchFor("Сортировать серверы по имени")
            blockWrites(DesktopPaths.current.preferences()) {
                click(sort)
                onNodeWithText("Не удалось сохранить порядок серверов sing-box.").assertExists()
            }
            assertFalse(preferences.load().singboxSortByName)
            click(sort)
            assertTrue(preferences.load().singboxSortByName)
            assertTrue(
                onNodeWithText("Local Alpha").fetchSemanticsNode().positionInRoot.y <
                    onNodeWithText("Local Zulu").fetchSemanticsNode().positionInRoot.y,
            )
            click(sort)
            assertFalse(preferences.load().singboxSortByName)

            val tls = switchFor("Не проверять сертификат TLS").assertIsOn()
            blockWrites(DesktopPaths.current.subscriptions()) {
                click(tls)
                onNodeWithText("Не удалось включить проверку TLS.").assertExists()
            }
            assertTrue(store.load().single().allowInsecureTls)
            click(tls)
            assertFalse(store.load().single().allowInsecureTls)
            val auto = switchFor("Обновлять автоматически")
            blockWrites(DesktopPaths.current.subscriptions()) {
                click(auto)
                onNodeWithText("Не удалось сохранить Auto-обновление подписки.").assertExists()
            }
            assertFalse(store.load().single().autoUpdate)
            click(auto)
            assertTrue(store.load().single().autoUpdate)
            click(auto)
            assertEquals(group.copy(allowInsecureTls = false), store.load().single())
        }
    }

    @Test
    fun `invalid subscription URL fails local validation before scheduling any refresh`() {
        val store = DesktopSubscriptionStore()
        app(SettingsDestination.Singbox) {
            onNode(hasSetTextAction() and hasText("Название")).performTextReplacement("Offline")
            settle()
            onNode(hasSetTextAction() and hasText("URL подписки")).performTextReplacement("invalid")
            settle()
            click("Добавить подписку")
            onNodeWithText("Введите полный URL подписки, начинающийся с http:// или https://.").assertExists()
            onNode(hasSetTextAction() and hasText("Offline")).assertExists()
            onNode(hasSetTextAction() and hasText("invalid")).assertExists()
            assertTrue(store.load().isEmpty())
        }
    }

    private fun ComposeUiTest.renameFirst(name: String) {
        click(onAllNodesWithText("Изменить")[0])
        onNode(hasSetTextAction() and hasText("North")).performTextReplacement(name)
        settle()
        click("Сохранить подписку")
    }

    private fun ComposeUiTest.removeSource(id: String) {
        click(onNodeWithTag("$DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX$id"))
        onNodeWithText("Удалить подписку?").assertExists()
        click(onAllNodesWithText("Удалить")[1])
    }
}
