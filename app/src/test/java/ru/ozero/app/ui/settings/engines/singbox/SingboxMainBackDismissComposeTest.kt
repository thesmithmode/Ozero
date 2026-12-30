package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w720dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxMainBackDismissComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun backDiscardsCountryDraftAndReopeningRestoresSavedSelection() {
        render(state.value.copy(excludedCountriesByGroup = mapOf(group.id to setOf("DE"))))
        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().performClick().assertIsOff()

        pressBack()
        compose.onNodeWithTag("singbox-country-DE").assertDoesNotExist()
        verify(exactly = 0) { model.onSetExcludedCountries(any(), any()) }

        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn()
    }

    @Test
    fun backClosesChainChoicesWithoutAddingAndCanReopenThem() {
        val candidate = profile(11, "Candidate")
        render(state.value.copy(allProfiles = listOf(candidate)))
        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.onNodeWithTag("singbox_chain_choice_${candidate.id}").assertExists()

        pressBack()
        compose.onNodeWithTag("singbox_chain_choice_${candidate.id}").assertDoesNotExist()
        verify(exactly = 0) { model.onChainProfileAdd(any()) }

        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.onNodeWithTag("singbox_chain_choice_${candidate.id}").performClick()
        verify(exactly = 1) { model.onChainProfileAdd(candidate) }
    }
}
