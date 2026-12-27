package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MasqueDefaultsComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun defaultAndProvidedHeaderAndTitleRemainUsable() {
        val model = mockk<MasqueSettingsViewModel>(relaxed = true)
        every { model.state } returns MutableStateFlow(MasqueSettingsUiState(loaded = true))
        val mode = mutableIntStateOf(0)
        var backs = 0
        val app = ApplicationProvider.getApplicationContext<Application>()
        rule.setContent {
            OzeroTheme {
                when (mode.intValue) {
                    0 -> MasqueSettingsScreen(onBack = { backs++ }, viewModel = model)
                    1 -> MasqueSettingsScreen(
                        onBack = { backs++ },
                        viewModel = model,
                        transport = transportFixture(WarpMasqueChoice.MASQUE),
                    )
                    2 -> MasqueSettingsScreen(
                        onBack = { backs++ },
                        viewModel = model,
                        titleRes = R.string.settings_warp_title,
                    )
                    else -> MasqueSettingsScreen(
                        onBack = { backs++ },
                        viewModel = model,
                        transport = transportFixture(WarpMasqueChoice.MASQUE),
                        titleRes = R.string.settings_warp_title,
                    )
                }
            }
        }
        repeat(4) { index ->
            rule.runOnIdle { mode.intValue = index }
            val title = if (index < 2) R.string.masque_title else R.string.settings_warp_title
            rule.onNodeWithTag("masque_title").assertIsDisplayed().assertTextEquals(app.getString(title))
            if (index == 1 || index == 3) {
                rule.onNodeWithTag("warp_transport_apply").assertIsDisplayed()
            } else {
                rule.onNodeWithTag("warp_transport_apply").assertDoesNotExist()
            }
            rule.onNodeWithContentDescription(app.getString(R.string.settings_back)).performClick()
        }
        assertEquals(4, backs)
    }
}
