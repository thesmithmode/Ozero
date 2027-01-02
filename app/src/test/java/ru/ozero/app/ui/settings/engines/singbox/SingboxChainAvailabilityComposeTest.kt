package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w720dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxChainAvailabilityComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun activeProfileChangeUpdatesOpenChoicesAndRestoresCandidateWhenSelectionMoves() {
        val first = profile(11, "First")
        val second = profile(12, "Second")
        render(state.value.copy(allProfiles = listOf(first, second)))
        val add = compose.onNodeWithTag("singbox_chain_add")
        add.assertIsEnabled().performClick()
        compose.onNodeWithTag("singbox_chain_choice_${first.id}").assertExists()
        compose.onNodeWithTag("singbox_chain_choice_${second.id}").assertExists()

        update { copy(selectedProfileId = first.id, isAutoSelectMode = false) }
        compose.onNodeWithTag("singbox_chain_choice_${first.id}").assertDoesNotExist()
        compose.onNodeWithTag("singbox_chain_choice_${second.id}").performClick()
        verify(exactly = 0) { model.onChainProfileAdd(first) }
        verify(exactly = 1) { model.onChainProfileAdd(second) }

        update { copy(chainProfileIds = listOf(second.id)) }
        add.assertIsNotEnabled()
        update { copy(selectedProfileId = second.id) }
        add.assertIsEnabled().performClick()
        compose.onNodeWithTag("singbox_chain_choice_${first.id}").performClick()
        verify(exactly = 1) { model.onChainProfileAdd(first) }
        verify(exactly = 1) { model.onChainProfileAdd(second) }
    }
}
