package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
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
class SingboxSubscriptionTransitionsComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun changingExpandedGroupKeepsTheSelectedServerUntilAnotherIsChosen() {
        val other = group.copy(id = 9, name = "Other")
        val selected = profile(1, "Selected")
        val candidate = profile(2, "Candidate").copy(groupId = other.id)
        render(
            state.value.copy(
                groups = listOf(group, other), allProfiles = listOf(selected, candidate),
                groupProfiles = mapOf(group.id to listOf(selected), other.id to listOf(candidate)),
                expandedGroupId = group.id, selectedProfileId = selected.id,
            ),
        )
        compose.onNodeWithText(other.name).performClick()
        verify(exactly = 1) { model.onGroupExpand(other.id) }
        verify(exactly = 0) { model.onProfileSelect(any()) }
        update { copy(expandedGroupId = other.id) }
        compose.onNodeWithText(app.getString(R.string.singbox_current_server, selected.name)).assertIsDisplayed()
        compose.onNodeWithText(candidate.name).performClick()
        verify(exactly = 1) { model.onProfileSelect(candidate) }
    }

    @Test
    fun refreshingOneSubscriptionDoesNotBlockSelectionInAnother() {
        val other = group.copy(id = 9, name = "Other")
        val candidate = profile(2, "Candidate").copy(groupId = other.id)
        render(
            state.value.copy(
                groups = listOf(group, other), allProfiles = listOf(candidate),
                groupProfiles = mapOf(other.id to listOf(candidate)), expandedGroupId = other.id,
                isRefreshing = setOf(group.id),
            ),
        )
        compose.onNodeWithText(candidate.name).performClick()
        verify(exactly = 1) { model.onProfileSelect(candidate) }
        compose.onNodeWithTag("singbox-group-cancel-${group.id}").performClick()
        verify(exactly = 1) { model.onCancel(refresh = true) }
        verify(exactly = 0) { model.onCancel(ping = true) }
    }

    @Test
    fun deleteConfirmationUsesTheUpdatedSubscription() {
        render()
        compose.onNodeWithTag("singbox_delete_group_${group.id}").performClick()
        val oldMessage = app.getString(R.string.singbox_group_delete_confirm_message, group.name)
        compose.onNodeWithText(oldMessage).assertExists()
        val renamed = group.copy(name = "Renamed")
        update { copy(groups = listOf(renamed)) }
        val newMessage = app.getString(R.string.singbox_group_delete_confirm_message, renamed.name)
        compose.onNodeWithText(oldMessage).assertDoesNotExist()
        compose.onNodeWithText(newMessage).assertExists()
        compose.onNode(
            hasText(app.getString(R.string.singbox_group_delete)) and hasAnyAncestor(isDialog()),
        ).performClick()
        verify(exactly = 1) { model.onDeleteGroup(renamed) }
        verify(exactly = 0) { model.onDeleteGroup(group) }
    }
}
