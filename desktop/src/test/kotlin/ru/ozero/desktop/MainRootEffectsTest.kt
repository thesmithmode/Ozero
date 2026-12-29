package ru.ozero.desktop

import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG

@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainRootEffectsTest : MainOrchestrationFixture() {
    @Test
    fun `default navigation survives runtime replacement while app state follows the current connections`() {
        DesktopAppTestFixture(home).use { first ->
            DesktopAppTestFixture(home).use { next ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    val current = mutableStateOf(first)
                    lateinit var data: CompositionData
                    setContent {
                        data = currentComposer.compositionData
                        current.value.Content(useDefaultRoot = true)
                    }
                    settle()
                    onNodeWithTag("power_disc").assertExists()
                    val original = runOnIdle { data.rememberedAppState() }
                    val originalJob = original.coroutineScope.coroutineContext.job
                    assertSame(first.connection, original.connection)
                    assertNotSame(first.navigationState, original.navigationState)
                    runOnIdle { original.navigationState.openHomeDestination(SettingsDestination.Backup) }
                    settle()
                    onNodeWithText("Экспорт / Импорт").assertExists()
                    assertTrue(originalJob.isActive)
                    runOnIdle { current.value = next }
                    settle()
                    val replacement = runOnIdle { data.rememberedAppState() }
                    assertNotSame(original, replacement)
                    assertTrue(originalJob.isCancelled)
                    assertTrue(replacement.coroutineScope.coroutineContext.job.isActive)
                    assertSame(next.connection, replacement.connection)
                    assertSame(next.routingPolicyStore, replacement.routingPolicyStore)
                    assertSame(original.navigationState, replacement.navigationState)
                    onNodeWithText("Экспорт / Импорт").assertExists()
                }
            }
        }
    }

    @Test
    fun `a saved subscription restored from a broken cache can recover on the next catalog update`() {
        val group = cachedSource("Recovered")
        val server = group.profiles.last()
        val invalid = group.copy(profiles = listOf(server.copy(profileJson = "{}")))
        DesktopAppTestFixture(home).use { fixture ->
            fixture.navigationState.openHomeDestination(SettingsDestination.Singbox)
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content()
                }
                settle()
                val state = runOnIdle { data.rememberedAppState() }
                runOnIdle {
                    state.userPreferences = state.userPreferences.copy(
                        lastEngineId = "singbox",
                        selectedServerId = "sb-${server.id}",
                        singboxSelectionId = "sb-${server.id}",
                    )
                    state.subscriptionGroups = listOf(invalid)
                }
                settle()
                onNodeWithText("Сохранённый сервер подписки больше не поддерживается desktop.").assertIsDisplayed()
                assertNull(state.profile)
                runOnIdle { state.subscriptionGroups = listOf(group) }
                awaitState {
                    runOnIdle { state.profile?.sourceJson == server.profileJson && state.subscriptionError == null }
                }
                settle()
                onNodeWithText("Сохранённый сервер подписки больше не поддерживается desktop.").assertDoesNotExist()
                assertNull(state.subscriptionError)
                assertEquals(server.profileJson, state.profile?.sourceJson)
                assertEquals(server.id, state.selectedSubscriptionProfileId)
                onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("profile")
                onNodeWithText("Выбрать другой JSON-профиль").assertIsDisplayed()
            }
        }
    }
}
