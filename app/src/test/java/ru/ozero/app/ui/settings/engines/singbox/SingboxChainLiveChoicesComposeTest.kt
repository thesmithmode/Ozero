package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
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
class SingboxChainLiveChoicesComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun openChoicesFollowActiveProfileAndUseUpdatedProfileData() {
        val first = profile(11, "First")
        val second = profile(12, "Second")
        val renamed = second.copy(name = "Renamed")
        render(state.value.copy(allProfiles = listOf(first, second)))
        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.onNodeWithTag("singbox_chain_choice_${first.id}").assertExists()

        update { copy(selectedProfileId = first.id, allProfiles = listOf(first, renamed)) }
        compose.onNodeWithTag("singbox_chain_choice_${first.id}").assertDoesNotExist()
        compose.onNodeWithTag("singbox_chain_choice_${renamed.id}").assertIsEnabled().performClick()
        verify(exactly = 0) { model.onChainProfileAdd(first) }
        verify(exactly = 1) { model.onChainProfileAdd(renamed) }
        verify(exactly = 0) { model.onChainProfileAdd(second) }
    }

    @Test
    fun openChoicesFollowChainMembershipChanges() {
        val first = profile(11, "First")
        val second = profile(12, "Second")
        render(state.value.copy(allProfiles = listOf(first, second), chainProfileIds = listOf(first.id)))
        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.onNodeWithTag("singbox_chain_choice_${first.id}").assertDoesNotExist()
        compose.onNodeWithTag("singbox_chain_choice_${second.id}").assertExists()

        update { copy(chainProfileIds = listOf(second.id)) }
        compose.onNodeWithTag("singbox_chain_choice_${second.id}").assertDoesNotExist()
        compose.onNodeWithTag("singbox_chain_choice_${first.id}").assertIsEnabled().performClick()
        verify(exactly = 0) { model.onChainProfileAdd(second) }
        verify(exactly = 1) { model.onChainProfileAdd(first) }
    }
}
