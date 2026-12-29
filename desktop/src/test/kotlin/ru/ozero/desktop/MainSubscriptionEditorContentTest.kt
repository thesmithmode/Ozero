package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings

@OptIn(ExperimentalTestApi::class)
internal class MainSubscriptionEditorContentTest : MainAppContentFixture() {
    @Test
    fun `visible subscription error changes language without closing dialog`() {
        val group = cachedSource("Office")
        content(SettingsDestination.Singbox, configure = {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(group)
            subscriptionStore.save(subscriptionGroups)
        }) { state ->
            click(groupAction(group, "Изменить"))
            runOnIdle { state.editSubscription("missing", "Office", group.url) }
            settle()
            onNodeWithText("Источник больше не доступен.").assertExists()
            runOnIdle { state.userPreferences = state.userPreferences.copy(languageTag = "en") }
            settle()
            onNodeWithText(DesktopStrings.get("desktop_action_subscription_source_unavailable", "en")).assertExists()
            onNodeWithText("Источник больше не доступен.").assertDoesNotExist()
        }
    }

    @Test
    fun `a vanished hop blocks connection until the user explicitly changes the route`() {
        val group = cachedSource("Active")
        val missing = cachedSource("Expired", 1)
        val missingId = missing.profiles.first().id
        val name = missing.profiles.first().name
        val expired = missing.copy(profiles = emptyList(), unavailableChainNames = mapOf(missingId to name))
        content(SettingsDestination.Singbox, configure = {
            subscriptionGroups = listOf(group, missing)
            selectSubscriptionProfile(group.profiles.first())
            changeSingboxChainMember(missingId, true)
            subscriptionStore.save(listOf(group, expired))
            subscriptionGroups = subscriptionStore.load()
        }) { state ->
            scrollLazy("chain")
            val remove = onNodeWithTag("desktop-singbox-chain-$missingId-remove")
            onNodeWithText(name).assertExists()
            onNodeWithText(missingId).assertDoesNotExist()
            onNodeWithText("Недоступный узел 1").assertDoesNotExist()
            remove.assertIsEnabled()
            assertEquals(listOf(missingId), state.preferencesStore.load().singboxChainProfileIds)
            assertEquals(true, state.resolveConfiguredSingbox().isFailure)
            runOnIdle { state.refreshingSubscriptionId = group.id }
            settle()
            remove.assertIsNotEnabled()
            runOnIdle {
                state.refreshingSubscriptionId = null
                state.subscriptionGroups = listOf(group, missing)
                state.changeSingboxChainMember(missingId, add = false, missingSnapshot = listOf(missingId))
            }
            settle()
            onNodeWithText("Недоступный узел 1").assertDoesNotExist()
            remove.assertIsEnabled()
            assertEquals(listOf(missingId), state.preferencesStore.load().singboxChainProfileIds)
            runOnIdle {
                state.subscriptionGroups = listOf(group, expired)
                state.changeSingboxChainMember(group.profiles.last().id, true)
                state.changeSingboxChainMember(missingId, add = false, missingSnapshot = listOf(missingId))
            }
            settle()
            assertEquals(
                listOf(missingId, group.profiles.last().id),
                state.preferencesStore.load().singboxChainProfileIds,
            )
            onNodeWithTag("desktop-singbox-chain-$missingId-down").assertIsNotEnabled()
            click(onNodeWithTag("desktop-singbox-chain-${group.profiles.last().id}-remove"))
            click(remove)
            remove.assertDoesNotExist()
            assertEquals(emptyList<String>(), state.preferencesStore.load().singboxChainProfileIds)
            assertEquals(group.profiles.first().profileJson, state.resolveConfiguredSingbox().getOrThrow().sourceJson)
        }
    }

    @Test
    fun `visible chain controls reorder and remove the selected hops`() {
        val groups = (0..2).map { cachedSource("Group $it", it) }
        val profiles = groups.flatMap { it.profiles }
        val chain = profiles.drop(1).take(2).map { it.id }
        content(SettingsDestination.Singbox, configure = {
            subscriptionGroups = groups
            selectSubscriptionProfile(profiles.first())
            userPreferences = userPreferences.copy(singboxChainProfileIds = chain)
            preferencesStore.save(userPreferences)
        }) { state ->
            scrollLazy("chain")
            val firstDown = onNodeWithTag("desktop-singbox-chain-${chain.first()}-down")
            firstDown.assertIsEnabled()
            click(firstDown)
            assertEquals(chain.reversed(), state.preferencesStore.load().singboxChainProfileIds)
            click(onNodeWithTag("desktop-singbox-chain-${chain.first()}-remove"))
            assertEquals(listOf(chain.last()), state.preferencesStore.load().singboxChainProfileIds)
        }
    }

    @Test
    fun `eight hops cannot crash from a ninth click and removing a member reopens capacity`() {
        val groups = (0..4).map { cachedSource("Group $it", it) }
        val profiles = groups.flatMap { it.profiles }
        val chain = profiles.drop(1).take(8).map { it.id }
        content(SettingsDestination.Singbox, configure = {
            subscriptionGroups = groups
            selectSubscriptionProfile(profiles.first())
            userPreferences = userPreferences.copy(singboxChainProfileIds = chain)
            preferencesStore.save(userPreferences)
        }) { state ->
            openSingboxMore("Состояние")
            onNodeWithText("Достигнут лимит: 8 узлов.").assertExists()
            closeSingboxDialog()
            profileAction(groups.last(), profiles.last(), "Добавить в цепочку").assertIsNotEnabled()
            runOnIdle { state.changeSingboxChainMember(profiles.last().id, add = true) }
            assertEquals(chain, state.preferencesStore.load().singboxChainProfileIds)
            assertEquals("В цепочке может быть не более 8 узлов.", state.profileSaveError)
            click(profileAction(groups.first(), profiles[1], "Узел 1"))
            click(onNodeWithTag("singbox_advanced_settings_button"))
            onNodeWithTag("singbox_advanced_more_button").assertDoesNotExist()
            onNodeWithText("Достигнут лимит: 8 узлов.").assertDoesNotExist()
            click(onNodeWithTag("singbox_advanced_back"))
            click(profileAction(groups.last(), profiles.last(), "Добавить в цепочку"))
            assertEquals(chain.drop(1) + profiles.last().id, state.preferencesStore.load().singboxChainProfileIds)
        }
    }

    @Test
    fun `a pending removal cannot delete a replacement source with the same name`() {
        val original = cachedSource("Office")
        val replacement = cachedSource("Office").copy(url = "https://replacement.example/list")
        content(SettingsDestination.Singbox, configure = {
            subscriptionGroups = listOf(original)
            subscriptionStore.save(subscriptionGroups)
        }) { state ->
            click(groupAction(original, "Удалить"))
            val confirm = onNodeWithText("Удалить")
            confirm.assertIsEnabled()
            runOnIdle { state.refreshingSubscriptionId = original.id }
            settle()
            confirm.assertIsNotEnabled()
            runOnIdle {
                state.subscriptionStore.save(listOf(replacement))
                state.subscriptionGroups = listOf(replacement)
                state.refreshingSubscriptionId = null
            }
            settle()
            onNodeWithText("Источник больше не доступен.").assertExists()
            confirm.assertIsNotEnabled()
            click("Отмена")
            groupAction(replacement, "Удалить").assertIsEnabled()
            assertEquals(listOf(replacement), state.subscriptionStore.load())
        }
    }

    @Test
    fun `discarding a subscription edit survives a busy transition without changing the saved source`() {
        val original = cachedSource("Office").copy(allowInsecureTls = true, lastRefreshErrorCode = "tls_certificate")
        content(SettingsDestination.Singbox, configure = {
            subscriptionGroups = listOf(original)
            subscriptionStore.save(subscriptionGroups)
        }) { state ->
            openGroupDetails(original)
            onNodeWithText("Не проверять сертификат TLS").assertExists()
            onNodeWithText("Повторить без проверки сертификата").assertDoesNotExist()
            click("Отмена")
            click(groupAction(original, "Изменить"))
            onNode(hasSetTextAction() and hasText("Office")).assertIsDisplayed()
            val cancel = onNodeWithText("Отмена")
            cancel.assertIsEnabled()
            runOnIdle { state.refreshingSubscriptionId = original.id }
            settle()
            cancel.assertIsNotEnabled()
            singboxText("Сохранить подписку").assertIsNotEnabled()
            runOnIdle { state.refreshingSubscriptionId = null }
            settle()
            click(cancel)
            cancel.assertDoesNotExist()
            openSingboxAdd("Добавить подписку")
            onNodeWithTag("singbox_add_group_confirm").assertIsEnabled()
            click(onNodeWithTag("singbox_add_group_confirm"))
            onNodeWithText("Укажите URL подписки").assertIsDisplayed()
            assertEquals(listOf(original), state.subscriptionStore.load())
            runOnIdle { state.refreshingSubscriptionId = original.id }
            settle()
            onNodeWithTag("singbox_add_group_confirm").assertIsNotEnabled()
            runOnIdle { state.refreshingSubscriptionId = null }
            settle()
            onNodeWithTag("singbox_add_group_url").performTextReplacement("https://example.org/sub")
            settle()
            onNodeWithText("Укажите URL подписки").assertDoesNotExist()
            onNodeWithTag("singbox_add_group_confirm").assertIsEnabled()
            click("Отмена")
            assertEquals(listOf(original), state.subscriptionStore.load())
            assertNull(state.subscriptionError)
        }
    }
}
