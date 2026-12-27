package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
internal class MainSubscriptionEditorContentTest : MainAppContentFixture() {
    @Test
    fun `a vanished hop blocks connection until the user explicitly changes the route`() {
        val group = cachedSource("Active")
        val missing = cachedSource("Expired")
        val missingId = missing.profiles.first().id
        content(SettingsDestination.Singbox, configure = {
            subscriptionGroups = listOf(group)
            selectSubscriptionProfile(group.profiles.first())
            userPreferences = userPreferences.copy(singboxChainProfileIds = listOf(missingId))
            preferencesStore.save(userPreferences)
        }) { state ->
            scrollLazy("chain")
            val remove = onNodeWithTag("desktop-singbox-chain-${missingId}-remove")
            onNodeWithText("Недоступный узел 1").assertExists()
            remove.assertIsEnabled()
            assertEquals(listOf(missingId), state.preferencesStore.load().singboxChainProfileIds)
            assertEquals(true, state.resolveConfiguredSingbox().isFailure)
            runOnIdle { state.refreshingSubscriptionId = group.id }
            settle()
            remove.assertIsNotEnabled()
            runOnIdle {
                state.refreshingSubscriptionId = null
                state.subscriptionGroups = listOf(group, missing)
                state.changeSingboxChainMember(missingId, add = false, missingOnly = true)
            }
            settle()
            onNodeWithText("Недоступный узел 1").assertDoesNotExist()
            remove.assertExists()
            assertEquals(listOf(missingId), state.preferencesStore.load().singboxChainProfileIds)
            runOnIdle { state.subscriptionGroups = listOf(group) }
            settle()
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
            openSingboxMore("Состояние")
            onNodeWithText("Достигнут лимит: 8 узлов.").assertDoesNotExist()
            closeSingboxDialog()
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
            onNodeWithTag("singbox_add_group_confirm").assertIsNotEnabled()
            click("Отмена")
            assertEquals(listOf(original), state.subscriptionStore.load())
            assertNull(state.subscriptionError)
        }
    }
}
