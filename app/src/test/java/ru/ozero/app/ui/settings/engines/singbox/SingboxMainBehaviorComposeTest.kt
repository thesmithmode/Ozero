package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxMainBehaviorComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val first = SubscriptionGroup(id = 8, name = "First group", subscriptionUrl = "https://example.org/sub")
    private val second = SubscriptionGroup(id = 9, name = "Second group", subscriptionUrl = "")
    private val profile = ProxyProfile(1, first.id, "Primary", byteArrayOf(), 0)
    private val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
    private val chainModel = mockk<ByeDpiChainViewModel>(relaxed = true)
    private val chainState = MutableStateFlow(ByeDpiChainState())
    private val state = MutableStateFlow(
        SingboxSettingsUiState(
            groups = listOf(first, second), allProfiles = listOf(profile),
            groupProfiles = mapOf(first.id to listOf(profile)), expandedGroupId = first.id,
        ),
    )

    private fun showScreen() {
        every { model.state } returns state
        every { chainModel.state } returns chainState
        compose.setContent {
            OzeroTheme { SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chainModel) }
        }
    }

    @Test
    fun lostPinCannotMarkAReplacementWithTheSameIdAsSelected() {
        state.value = state.value.copy(
            selectedProfileId = profile.id, pinnedProfileId = profile.id, pinnedProfile = profile,
        )
        showScreen()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("profile:8:1")
        val row = compose.onNode(hasText("Primary") and hasClickAction())
        row.assertIsSelected()

        state.value = state.value.copy(pinnedProfile = null)
        row.assertIsNotSelected()
        verify(exactly = 0) { model.onProfileSelect(any()) }

        state.value = state.value.copy(pinnedProfile = profile)
        row.assertIsSelected()
        state.value = state.value.copy(pinnedProfileId = null, pinnedProfile = null)
        row.assertIsSelected()
        state.value = state.value.copy(selectedProfileId = null)
        row.assertIsNotSelected()
        row.performClick()
        verify(exactly = 1) { model.onProfileSelect(profile) }
    }

    @Test
    fun selectingProfileAndGroupAutoTargetsTheirOwnActions() {
        showScreen()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("subscription:8")
        compose.onNode(hasText("Primary") and hasClickAction()).performClick()
        verify(exactly = 1) { model.onProfileSelect(profile) }
        verify(exactly = 0) { model.onSelectAutoGroup(any()) }
        compose.onNodeWithTag("singbox-group-auto-8").performClick()
        verify(exactly = 1) { model.onSelectAutoGroup(first.id) }
        state.value = state.value.copy(isAutoSelectMode = true, autoGroupId = first.id)
        compose.onNodeWithTag("singbox-group-auto-8").assertIsSelected()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("subscription:9")
        compose.onNodeWithTag("singbox-group-auto-9").performClick()
        verify(exactly = 1) { model.onSelectAutoGroup(second.id) }
        verify(exactly = 1) { model.onProfileSelect(any()) }
    }

    @Test
    fun deletionRequiresConfirmationAndCannotDeleteAGroupRemovedWhileDialogIsOpen() {
        showScreen()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("subscription:8")
        compose.onNodeWithTag("singbox_delete_group_8").performClick()
        compose.onNodeWithText("Cancel").performClick()
        verify(exactly = 0) { model.onDeleteGroup(any()) }
        compose.onNodeWithTag("singbox_delete_group_8").performClick()
        state.value = state.value.copy(groups = listOf(second))
        compose.onNodeWithText("Delete").assertIsNotEnabled()
        verify(exactly = 0) { model.onDeleteGroup(any()) }
    }

    @Test
    fun refreshingAndPingingExposeTheirOwnCancellationActions() {
        state.value = state.value.copy(isRefreshing = setOf(first.id), isPinging = setOf(second.id))
        showScreen()
        compose.onNodeWithTag("singbox_cancel_refresh_button").performClick()
        verify(exactly = 1) { model.onCancel(refresh = true) }
        compose.onNodeWithTag("singbox_cancel_ping_button").performClick()
        verify(exactly = 1) { model.onCancel(ping = true) }
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("subscription:8")
        compose.onNodeWithTag("singbox-group-cancel-8").performClick()
        verify(exactly = 2) { model.onCancel(refresh = true) }
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("subscription:9")
        compose.onNodeWithTag("singbox-group-cancel-9").performClick()
        verify(exactly = 2) { model.onCancel(ping = true) }
    }

    @Test
    fun byeDpiChainCanBeDisabledWhenUnavailableButCannotBeEditedWhileBusy() {
        chainState.value = ByeDpiChainState(available = true, idle = true)
        showScreen()
        val toggle = compose.onNodeWithTag("singbox_bye_dpi_chain")
        toggle.assertIsOff().performClick()
        verify(exactly = 1) { chainModel.setEnabled(true) }

        compose.runOnIdle { chainState.value = ByeDpiChainState(enabled = true, idle = true) }
        toggle.assertIsOn().performClick()
        verify(exactly = 1) { chainModel.setEnabled(false) }

        compose.runOnIdle { chainState.value = ByeDpiChainState(enabled = true, available = true, idle = false) }
        toggle.assertIsOn().assertIsNotEnabled()
        verify(exactly = 1) { chainModel.setEnabled(true) }
        verify(exactly = 1) { chainModel.setEnabled(false) }
        compose.runOnIdle { chainState.value = ByeDpiChainState(idle = true) }
        toggle.assertDoesNotExist()
    }
}
