package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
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
class SingboxMainStaleDialogsComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun cancelledCountryDraftDoesNotLeakIntoAnotherGroup() {
        val other = group.copy(id = 9, name = "Other")
        render(
            state.value.copy(
                groups = listOf(group, other),
                excludedCountriesByGroup = mapOf(group.id to setOf("DE"), other.id to setOf("FR")),
            ),
        )
        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().performClick().assertIsOff()
        text(R.string.singbox_cancel).performClick()
        verify(exactly = 0) { model.onSetExcludedCountries(any(), any()) }

        compose.onNodeWithTag("singbox-group-menu-${other.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-FR").assertIsOn().performClick().assertIsOff()
        text(R.string.singbox_save_button).performClick()
        verify(exactly = 1) { model.onSetExcludedCountries(other.id, emptySet()) }
        verify(exactly = 0) { model.onSetExcludedCountries(group.id, any()) }

        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn()
    }

    @Test
    fun refreshingProfilesCannotHideAnUnsavedCountryExclusion() {
        val german = profile(11, "🇩🇪 Berlin")
        val french = profile(12, "🇫🇷 Paris")
        render(
            state.value.copy(
                expandedGroupId = group.id,
                allProfiles = listOf(german, french),
                groupProfiles = mapOf(group.id to listOf(german, french)),
            ),
        )
        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        val germany = compose.onNodeWithTag("singbox-country-DE")
        germany.assertIsOff().performClick().assertIsOn()

        update { copy(allProfiles = listOf(french), groupProfiles = mapOf(group.id to listOf(french))) }
        germany.assertIsOn().performClick()
        germany.assertDoesNotExist()
        compose.onNodeWithTag("singbox-country-FR").assertIsOff().performClick().assertIsOn()
        text(R.string.singbox_save_button).performClick()

        verify(exactly = 1) { model.onSetExcludedCountries(group.id, setOf("FR")) }
        verify(exactly = 1) { model.onSetExcludedCountries(any(), any()) }
    }

    @Test
    fun removingGroupWhileCountryDraftIsOpenDoesNotSaveIt() {
        render(state.value.copy(excludedCountriesByGroup = mapOf(group.id to setOf("DE"))))
        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().performClick().assertIsOff()

        update { copy(groups = emptyList()) }
        compose.onNodeWithTag("singbox-country-DE").assertDoesNotExist()
        text(R.string.singbox_save_button).assertDoesNotExist()
        verify(exactly = 0) { model.onSetExcludedCountries(any(), any()) }
    }

    @Test
    fun removedProfileDisappearsFromOpenChainChoices() {
        val removed = profile(11, "Removed")
        val remaining = profile(12, "Remaining")
        render(state.value.copy(allProfiles = listOf(removed, remaining)))
        compose.onNodeWithTag("singbox_chain_add").performClick()
        compose.onNodeWithTag("singbox_chain_choice_${removed.id}").assertExists()

        update { copy(allProfiles = listOf(remaining)) }
        compose.onNodeWithTag("singbox_chain_choice_${removed.id}").assertDoesNotExist()
        compose.onNodeWithTag("singbox_chain_choice_${remaining.id}").performClick()
        verify(exactly = 0) { model.onChainProfileAdd(removed) }
        verify(exactly = 1) { model.onChainProfileAdd(remaining) }
    }

    @Test
    fun removedGroupCanOnlyBeDismissedFromOpenDeleteConfirmation() {
        val remaining = group.copy(id = 9, name = "Remaining")
        render(state.value.copy(groups = listOf(group, remaining)))
        compose.onNodeWithTag("singbox_delete_group_${group.id}").performClick()
        val message = hasText(app.getString(R.string.singbox_group_delete_confirm_message, group.name)) and
            hasAnyAncestor(isDialog())
        compose.onNode(message).assertIsDisplayed()

        update { copy(groups = listOf(remaining)) }
        compose.onNode(message).assertIsDisplayed()
        compose.onNode(
            hasText(app.getString(R.string.singbox_group_delete)) and hasAnyAncestor(isDialog()),
        ).assertIsNotEnabled()
        compose.onNode(
            hasText(app.getString(R.string.singbox_cancel)) and hasAnyAncestor(isDialog()),
        ).performClick()
        compose.onNode(message).assertDoesNotExist()
        verify(exactly = 0) { model.onDeleteGroup(any()) }
    }

    @Test
    fun deleteConfirmationUsesUpdatedGroupNameAndObject() {
        render()
        compose.onNodeWithTag("singbox_delete_group_${group.id}").performClick()
        val renamed = group.copy(name = "Renamed routes")
        update { copy(groups = listOf(renamed)) }

        compose.onNode(
            hasText(app.getString(R.string.singbox_group_delete_confirm_message, renamed.name)) and
                hasAnyAncestor(isDialog()),
        ).assertIsDisplayed()
        compose.onNode(
            hasText(app.getString(R.string.singbox_group_delete)) and hasAnyAncestor(isDialog()),
        ).performClick()
        verify(exactly = 1) { model.onDeleteGroup(renamed) }
        verify(exactly = 0) { model.onDeleteGroup(group) }
    }
}
