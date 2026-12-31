package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.test.espresso.Espresso.pressBack
import io.mockk.every
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxImportAccessibilityComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun addMenuHasAnAccessibleNameAndRemainsAvailableAfterBack() {
        state.value = SingboxSettingsUiState()
        every { model.state } returns state
        every { model.onShowAddMenu(any()) } answers {
            state.value = state.value.copy(showAddMenu = firstArg())
        }
        var backCalls = 0
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                OzeroTheme {
                    SingboxEngineSettingsScreen(
                        onBack = { backCalls++ },
                        viewModel = model,
                        chainViewModel = chainModel,
                    )
                }
            }
        }

        val add = compose.onNodeWithContentDescription(app.getString(R.string.saved_strategy_add_button))
            .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        val choices = listOf(
            R.string.singbox_add_menu_subscription,
            R.string.singbox_add_menu_manual,
            R.string.singbox_add_menu_file,
        )
        add.performClick()
        choices.forEach { text(it).assertIsDisplayed().assertIsEnabled().assertHasClickAction() }
        pressBack()
        choices.forEach { text(it).assertDoesNotExist() }
        assertEquals(0, backCalls)
        add.assertIsDisplayed().performClick()
        choices.forEach { text(it).assertIsDisplayed() }
    }
}
