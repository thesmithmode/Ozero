package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
class SingboxConfirmationRecoveryMatrixComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun deletionAfterGroupReturnsUsesTheCurrentObject() {
        render()
        compose.onNodeWithTag("singbox_delete_group_${group.id}").performClick()
        val confirm = compose.onNode(
            hasText(app.getString(R.string.singbox_group_delete)) and hasAnyAncestor(isDialog()),
        )
        update { copy(groups = emptyList()) }
        confirm.assertIsNotEnabled()
        verify(exactly = 0) { model.onDeleteGroup(any()) }
        val restored = group.copy(name = "Restored subscription")
        update { copy(groups = listOf(restored)) }
        compose.onNodeWithText(app.getString(R.string.singbox_group_delete_confirm_message, restored.name))
            .assertExists()
        confirm.assertIsEnabled().performClick()
        verify(exactly = 1) { model.onDeleteGroup(restored) }
        verify(exactly = 0) { model.onDeleteGroup(group) }
    }

    @Test
    fun dismissedInsecureRetryCanBeRequestedAgainAndConfirmed() {
        render(state.value.copy(pendingInsecureRefreshGroupId = group.id))
        text(R.string.singbox_cancel).performClick()
        verify(exactly = 1) { model.onConfirmInsecureRefresh(false) }
        verify(exactly = 0) { model.onConfirmInsecureRefresh(true) }
        update { copy(pendingInsecureRefreshGroupId = null) }
        text(R.string.singbox_insecure_retry_message).assertDoesNotExist()
        update { copy(pendingInsecureRefreshGroupId = group.id) }
        text(R.string.singbox_insecure_retry_confirm).performClick()
        verify(exactly = 1) { model.onConfirmInsecureRefresh(true) }
    }

    @Test
    fun cancelledSubscriptionFormDoesNotConfirmBeforeItIsReopened() {
        render(
            state.value.copy(showAddGroupDialog = true, addGroupName = "Example", addGroupUrl = group.subscriptionUrl),
        )
        text(R.string.singbox_cancel).performClick()
        verify(exactly = 1) { model.onAddGroupDialog(false) }
        verify(exactly = 0) { model.onAddGroupConfirm() }
        update { copy(showAddGroupDialog = false) }
        compose.onNodeWithTag("singbox_add_group_confirm").assertDoesNotExist()
        update { copy(showAddGroupDialog = true) }
        compose.onNodeWithTag("singbox_add_group_confirm").assertIsEnabled().performClick()
        verify(exactly = 1) { model.onAddGroupConfirm() }
    }
}
