package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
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
class SingboxMainTransitionsComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun backDismissesBulkProbeWithoutRunningItAndAllowsReopening() {
        render()
        compose.onNodeWithTag("singbox_ping_all_button").performClick()
        text(R.string.singbox_probe_all_privacy_message).assertExists()
        pressBack()
        text(R.string.singbox_probe_all_privacy_message).assertDoesNotExist()
        verify(exactly = 0) { model.onPing() }

        compose.onNodeWithTag("singbox_ping_all_button").performClick()
        compose.onNode(
            hasText(app.getString(R.string.singbox_probe_all_privacy_confirm)) and hasAnyAncestor(isDialog()),
        ).performClick()
        text(R.string.singbox_probe_all_privacy_message).assertDoesNotExist()
        verify(exactly = 1) { model.onPing() }
    }

    @Test
    fun openBulkConfirmationFollowsAvailabilityOfTheOriginalAction() {
        render()
        compose.onNodeWithTag("singbox_ping_all_button").performClick()
        val confirm = compose.onNode(
            hasText(app.getString(R.string.singbox_probe_all_privacy_confirm)) and hasAnyAncestor(isDialog()),
        )
        confirm.assertIsEnabled()

        update { copy(groups = emptyList()) }
        confirm.assertIsNotEnabled()
        verify(exactly = 0) { model.onPing() }

        update { copy(groups = listOf(group), isPinging = setOf(group.id)) }
        confirm.assertIsNotEnabled()
        verify(exactly = 0) { model.onPing() }

        update { copy(isPinging = emptySet()) }
        confirm.assertIsEnabled().performClick()
        text(R.string.singbox_probe_all_privacy_message).assertDoesNotExist()
        verify(exactly = 1) { model.onPing() }
    }

    @Test
    fun cancellingBulkProbeWhileGroupsDisappearDoesNotProbeRestoredGroups() {
        render()
        val ping = compose.onNodeWithTag("singbox_ping_all_button")
        ping.performClick()
        update { copy(groups = emptyList()) }
        text(R.string.singbox_cancel).performClick()
        text(R.string.singbox_probe_all_privacy_message).assertDoesNotExist()
        ping.assertIsNotEnabled()

        update { copy(groups = listOf(group)) }
        ping.assertIsEnabled().performClick()
        text(R.string.singbox_probe_all_privacy_message).assertExists()
        verify(exactly = 0) { model.onPing() }
        verify(exactly = 0) { model.onPing(group.id) }
        verify(exactly = 0) { model.onRefresh() }
    }

    @Test
    fun bulkActionsFollowTheAvailabilityOfGroupsAndRefreshSources() {
        val local = group.copy(subscriptionUrl = "")
        render(state.value.copy(groups = emptyList()))
        val ping = compose.onNodeWithTag("singbox_ping_all_button")
        val refresh = compose.onNodeWithTag("singbox_refresh_all_button")
        ping.assertIsNotEnabled()
        refresh.assertIsNotEnabled()

        update { copy(groups = listOf(local)) }
        ping.assertIsEnabled()
        refresh.assertIsNotEnabled()
        update { copy(groups = listOf(group)) }
        refresh.assertIsEnabled().performClick()
        verify(exactly = 1) { model.onRefresh() }
        verify(exactly = 0) { model.onPing() }
    }

    @Test
    fun cancelChainChoiceKeepsCandidatesAvailableAndDoesNotAddOne() {
        val candidate = profile(11, "Candidate")
        render(state.value.copy(allProfiles = listOf(candidate)))
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("chain")
        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.onNodeWithTag("singbox_chain_choice_${candidate.id}").assertExists()
        text(R.string.singbox_cancel).performClick()
        compose.onNodeWithTag("singbox_chain_choice_${candidate.id}").assertDoesNotExist()
        verify(exactly = 0) { model.onChainProfileAdd(any()) }

        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.onNodeWithTag("singbox_chain_choice_${candidate.id}").performClick()
        compose.onNodeWithTag("singbox_chain_choice_${candidate.id}").assertDoesNotExist()
        verify(exactly = 1) { model.onChainProfileAdd(candidate) }
    }
}
