package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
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
class SingboxConfirmationSelectionComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun deleteConfirmationKeepsItsTargetWhenSelectionAndGroupOrderChange() {
        val other = group.copy(id = 9, name = "Other")
        render(state.value.copy(groups = listOf(group, other), autoGroupId = group.id))
        compose.onNodeWithTag("singbox_delete_group_${group.id}").performClick()

        update { copy(groups = listOf(other, group), autoGroupId = other.id, selectedProfileId = 42) }
        text(R.string.singbox_group_delete).performClick()

        verify(exactly = 1) { model.onDeleteGroup(group) }
        verify(exactly = 0) { model.onDeleteGroup(other) }
        verify(exactly = 1) { model.onDeleteGroup(any()) }
    }

    @Test
    fun cancellingDeleteAfterSelectionChangesDoesNotDeleteEitherGroup() {
        val other = group.copy(id = 9, name = "Other")
        render(state.value.copy(groups = listOf(group, other), autoGroupId = group.id))
        compose.onNodeWithTag("singbox_delete_group_${group.id}").performClick()

        update { copy(autoGroupId = other.id, selectedProfileId = 42) }
        text(R.string.singbox_cancel).performClick()

        text(R.string.singbox_group_delete_confirm_title).assertDoesNotExist()
        verify(exactly = 0) { model.onDeleteGroup(any()) }
    }

    @Test
    fun countrySaveKeepsItsTargetWhenSelectionAndGroupOrderChange() {
        val other = group.copy(id = 9, name = "Other")
        render(
            state.value.copy(
                groups = listOf(group, other), autoGroupId = group.id,
                excludedCountriesByGroup = mapOf(group.id to setOf("DE"), other.id to setOf("FR")),
            ),
        )
        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().performClick()

        update { copy(groups = listOf(other, group), autoGroupId = other.id, selectedProfileId = 42) }
        text(R.string.singbox_save_button).performClick()

        verify(exactly = 1) { model.onSetExcludedCountries(group.id, emptySet()) }
        verify(exactly = 0) { model.onSetExcludedCountries(other.id, any()) }
        verify(exactly = 1) { model.onSetExcludedCountries(any(), any()) }
    }
}
