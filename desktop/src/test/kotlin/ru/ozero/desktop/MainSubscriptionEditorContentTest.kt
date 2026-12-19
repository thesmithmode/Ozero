package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX

@OptIn(ExperimentalTestApi::class)
internal class MainSubscriptionEditorContentTest : MainAppContentFixture() {
    @Test
    fun `a pending removal cannot delete a replacement source with the same name`() {
        val original = cachedSource("Office")
        val replacement = cachedSource("Office").copy(url = "https://replacement.example/list")
        content(SettingsDestination.Singbox, configure = {
            subscriptionGroups = listOf(original)
            subscriptionStore.save(subscriptionGroups)
        }) { state ->
            click(onNodeWithTag("$DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX${original.id}"))
            val confirm = onAllNodesWithText("Удалить")[1]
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
            onNodeWithTag("$DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX${replacement.id}").assertIsEnabled()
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
            onNodeWithText("Повторить без проверки сертификата").assertDoesNotExist()
            onNodeWithText("Не проверять сертификат TLS").assertExists()
            click("Изменить")
            val cancel = onNodeWithText("Отменить изменение")
            cancel.assertIsEnabled()
            runOnIdle { state.refreshingSubscriptionId = original.id }
            settle()
            cancel.assertIsNotEnabled()
            onNodeWithText("Сохранить подписку").assertIsNotEnabled()
            runOnIdle { state.refreshingSubscriptionId = null }
            settle()
            click(cancel)
            cancel.assertDoesNotExist()
            onNodeWithText("Добавить подписку").assertIsNotEnabled()
            assertEquals(listOf(original), state.subscriptionStore.load())
            assertNull(state.subscriptionError)
        }
    }
}
