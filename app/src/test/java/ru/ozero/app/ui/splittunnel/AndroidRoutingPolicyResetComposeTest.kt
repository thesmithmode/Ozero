package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routingui.RoutingConfig

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingPolicyResetComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun loadingAndInvalidPolicyExposeResetOnlyWhenEditable() {
        val state = mutableStateOf(AndroidRoutingPolicyState(loaded = false))
        var resets = 0
        val editable = mutableStateOf(false)
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state.value,
                    apps = emptyList(),
                    editable = editable.value,
                    onBack = {},
                    onChange = { error("Unexpected policy change") },
                    onReset = { resets++ },
                )
            }
        }
        compose.onNodeWithText("Загрузка правил…").assertIsDisplayed()
        compose.runOnIdle { state.value = AndroidRoutingPolicyState(loaded = true, error = "Ошибка") }
        compose.onNodeWithText("Ошибка").assertIsDisplayed()
        compose.onNodeWithText("Сбросить сохранённые правила").assertIsNotEnabled()
        compose.runOnIdle { editable.value = true }
        compose.onNodeWithText("Сбросить сохранённые правила").performClick()
        compose.runOnIdle { assertEquals(1, resets) }
    }

    @Test
    fun failedResetCanBeRetriedAndRestoresPolicy() {
        val state = mutableStateOf(AndroidRoutingPolicyState(loaded = true, error = "Ошибка чтения"))
        var resets = 0
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state.value,
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { error("Unexpected policy change") },
                    onReset = {
                        resets++
                        state.value = state.value.copy(saving = true, error = null)
                    },
                )
            }
        }
        val reset = compose.onNodeWithText("Сбросить сохранённые правила")
        reset.performClick()
        reset.assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(saving = false, error = "Ошибка сброса") }
        compose.onNodeWithText("Ошибка сброса").assertIsDisplayed()
        reset.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(2, resets)
            state.value = AndroidRoutingPolicyState(config = RoutingConfig(), loaded = true)
        }
        reset.assertDoesNotExist()
        compose.onNodeWithText("Ошибка сброса").assertDoesNotExist()
        compose.onNodeWithTag("android_routing_add").performScrollTo().assertIsEnabled()
    }

}
