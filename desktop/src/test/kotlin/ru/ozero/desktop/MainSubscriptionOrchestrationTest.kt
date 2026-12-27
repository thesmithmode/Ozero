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
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
                click(profileAction(group, first, "Выбрать"))
                singboxText("Не удалось сохранить выбор профиля в настройках ПК.").assertExists()
            }
            assertEquals(initial, preferences.load())
            click(profileAction(group, first, "Выбрать"))
            assertEquals("sb-${first.id}", preferences.load().singboxSelectionId)
            profileAction(group, first, "Выбран").assertIsNotEnabled()
            blockWrites(DesktopPaths.current.preferences()) {
                click(profileAction(group, second, "Добавить в цепочку"))
                singboxText("Не удалось сохранить цепочку sing-box.").assertExists()
            }
            assertTrue(preferences.load().singboxChainProfileIds.isEmpty())
            click(profileAction(group, second, "Добавить в цепочку"))
            assertEquals(listOf(second.id), preferences.load().singboxChainProfileIds)
            click(profileAction(group, second, "Узел 1"))
            assertTrue(preferences.load().singboxChainProfileIds.isEmpty())
            click(profileAction(group, second, "Добавить в цепочку"))
            click(profileAction(group, second, "Выбрать"))
            val promoted = preferences.load()
            assertEquals(initial.lastEngineId, promoted.lastEngineId)
            assertEquals("sb-${second.id}", promoted.singboxSelectionId)
            assertTrue(promoted.singboxChainProfileIds.isEmpty())
            click(profileAction(group, first, "Добавить в цепочку"))
            assertEquals(listOf(first.id), preferences.load().singboxChainProfileIds)
        }
        app(SettingsDestination.Singbox) {
            profileAction(group, first, "Узел 1").assertExists()
            profileAction(group, second, "Выбран").assertIsNotEnabled()
            blockWrites(DesktopPaths.current.subscriptions()) {
                removeSource(group)
                singboxText("Не удалось удалить подписку.").assertExists()
            }
            assertEquals(listOf(group), store.load())
            removeSource(group)
            assertTrue(store.load().isEmpty())
            assertNull(preferences.load().singboxSelectionId)
            assertTrue(preferences.load().singboxChainProfileIds.isEmpty())
            assertEquals("SINGBOX", preferences.load().manualEngineId)
        }
    }

    @Test
    fun `Auto radio commits the mode and restores it without a fake selected profile`() {
        val group = autoSubscription("first.example", "second.example")
        val store = DesktopSubscriptionStore()
        store.save(listOf(group))
        val preferences = DesktopPreferencesStore()
        app(SettingsDestination.Singbox) {
            val auto = locateSingbox(hasTestTag("singbox_auto_mode_item"))
            auto.assertIsNotSelected()
            click(auto)
            auto.assertIsSelected()
            assertTrue(preferences.load().singboxAutoSelect)
            assertEquals(listOf(group), store.load())
            group.profiles.forEach { profileAction(group, it, "Выбрать").assertExists() }
        }
        app(SettingsDestination.Singbox) {
            locateSingbox(hasTestTag("singbox_auto_mode_item")).assertIsSelected()
            assertEquals(listOf(group), store.load())
            group.profiles.forEach { profileAction(group, it, "Выбрать").assertExists() }
            click(profileAction(group, group.profiles.first(), "Выбрать"))
            assertEquals("sb-${group.profiles.first().id}", preferences.load().singboxSelectionId)
            profileAction(group, group.profiles.first(), "Выбран").assertIsNotEnabled()
            locateSingbox(hasTestTag("singbox_auto_mode_item")).assertIsNotSelected()
            assertFalse(preferences.load().singboxAutoSelect)
        }
    }

    @Test
    fun `cached groups reorder in both directions and a local rename preserves profile metadata`() {
        val store = DesktopSubscriptionStore()
        val initial = listOf(cachedSource("North"), cachedSource("South", 1))
        store.save(initial)
        app(SettingsDestination.Singbox) {
            groupAction(initial[0], "↑").assertIsNotEnabled()
            dismissSingboxMenu()
            groupAction(initial[1], "↓").assertIsNotEnabled()
            dismissSingboxMenu()
            blockWrites(DesktopPaths.current.subscriptions()) {
                click(groupAction(initial[0], "↓"))
                singboxText("Не удалось изменить порядок подписок.").assertExists()
            }
            assertEquals(initial, store.load())
            click(groupAction(initial[0], "↓"))
            assertEquals(listOf(initial[1].copy(userOrder = 0), initial[0].copy(userOrder = 1)), store.load())
            click(groupAction(initial[0], "↑"))
            assertEquals(initial, store.load())

            blockWrites(DesktopPaths.current.subscriptions()) {
                renameSource(initial.first(), "Blocked")
                singboxText("Не удалось сохранить подписку. Проверьте название и URL.").assertExists()
            }
            assertEquals(initial, store.load())
            locateSingbox(hasSetTextAction() and hasText("Blocked")).performTextReplacement("  Renamed  ")
            settle()
            click(singboxText("Сохранить подписку"))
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
            click(onNode(hasTestTag("singbox_more_button")))
            click(onNode(hasTestTag("singbox_advanced_settings_button")))
            val sort = onNode(hasTestTag("singbox-sort-name"))
            blockWrites(DesktopPaths.current.preferences()) {
                click(sort)
                click(onNode(hasTestTag("singbox_advanced_back")))
                singboxText("Не удалось сохранить порядок серверов sing-box.").assertExists()
            }
            assertFalse(preferences.load().singboxSortByName)
            click(onNode(hasTestTag("singbox_more_button")))
            click(onNode(hasTestTag("singbox_advanced_settings_button")))
            click(sort)
            click(onNode(hasTestTag("singbox_advanced_back")))
            assertTrue(preferences.load().singboxSortByName)
            scrollLazy("profile:${group.id}:${group.profiles.last().id}")
            assertTrue(
                onNodeWithText("Local Alpha").fetchSemanticsNode().positionInRoot.y <
                    onNodeWithText("Local Zulu").fetchSemanticsNode().positionInRoot.y,
            )
            click(onNode(hasTestTag("singbox_more_button")))
            click(onNode(hasTestTag("singbox_advanced_settings_button")))
            click(onNode(hasTestTag("singbox-sort-latency")))
            click(onNode(hasTestTag("singbox_advanced_back")))
            assertFalse(preferences.load().singboxSortByName)

            openGroupDetails(group)
            val tls = switchFor("Не проверять сертификат TLS").assertIsOn()
            blockWrites(DesktopPaths.current.subscriptions()) {
                click(tls)
                click(onNodeWithText("Отмена"))
                singboxText("Не удалось включить проверку TLS.").assertExists()
            }
            assertTrue(store.load().single().allowInsecureTls)
            openGroupDetails(group)
            click(switchFor("Не проверять сертификат TLS"))
            click(onNodeWithText("Отмена"))
            assertFalse(store.load().single().allowInsecureTls)
            blockWrites(DesktopPaths.current.subscriptions()) {
                click(groupAction(group, "Включить автообновление"))
                singboxText("Не удалось сохранить Auto-обновление подписки.").assertExists()
            }
            assertFalse(store.load().single().autoUpdate)
            click(groupAction(group, "Включить автообновление"))
            assertTrue(store.load().single().autoUpdate)
            click(groupAction(group, "Отключить автообновление"))
            assertEquals(group.copy(allowInsecureTls = false), store.load().single())
        }
    }

    @Test
    fun `invalid subscription URL fails local validation before scheduling any refresh`() {
        val store = DesktopSubscriptionStore()
        app(SettingsDestination.Singbox) {
            openSingboxAdd("Добавить подписку")
            locateSingbox(hasSetTextAction() and hasText("Название")).performTextReplacement("Offline")
            settle()
            locateSingbox(hasSetTextAction() and hasText("URL подписки")).performTextReplacement("invalid")
            settle()
            click(singboxText("Добавить подписку"))
            singboxText("Введите полный URL подписки, начинающийся с http:// или https://.").assertExists()
            locateSingbox(hasSetTextAction() and hasText("Offline")).assertExists()
            locateSingbox(hasSetTextAction() and hasText("invalid")).assertExists()
            assertTrue(store.load().isEmpty())
        }
    }

    private fun ComposeUiTest.renameSource(group: DesktopSubscriptionGroup, name: String) {
        click(groupAction(group, "Изменить"))
        locateSingbox(hasSetTextAction() and hasText(group.name)).performTextReplacement(name)
        settle()
        click(singboxText("Сохранить подписку"))
    }

    private fun ComposeUiTest.removeSource(group: DesktopSubscriptionGroup) {
        click(groupAction(group, "Удалить"))
        onNodeWithText("Удалить подписку?").assertExists()
        click(onNodeWithText("Удалить"))
    }
}
