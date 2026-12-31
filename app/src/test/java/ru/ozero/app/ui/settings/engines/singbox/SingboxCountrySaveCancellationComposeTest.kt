package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w720dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxCountrySaveCancellationComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun cancelledCountrySaveKeepsDraftAndAllowsRetry() {
        render(state.value.copy(excludedCountriesByGroup = mapOf(group.id to setOf("DE"))))
        val cancelled = CompletableDeferred<Boolean>().apply { cancel() }
        every { model.onSetExcludedCountries(group.id, emptySet()) } returns cancelled
        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().performClick().assertIsOff()
        text(R.string.singbox_save_button).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("singbox-country-DE").assertIsOff()
        text(R.string.singbox_save_button).assertIsEnabled()
        every { model.onSetExcludedCountries(group.id, emptySet()) } returns CompletableDeferred(true)
        text(R.string.singbox_save_button).performClick()
        verify(exactly = 2) { model.onSetExcludedCountries(group.id, emptySet()) }
        compose.onNodeWithTag("singbox-country-DE").assertDoesNotExist()
    }
}
