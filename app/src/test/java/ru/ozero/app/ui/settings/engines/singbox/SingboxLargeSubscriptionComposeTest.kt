package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.unit.Density
import io.mockk.every
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxLargeSubscriptionComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun largeSubscriptionRowsKeepTheirSelectionAndScrollAnchorAcrossRefreshAndGroupChanges() {
        val profiles = (1L..256L).map { id -> profile(id, "Route-$id") }
        val target = profiles[179]
        val other = group.copy(id = 9, name = "Empty group", subscriptionUrl = "")
        render(
            state.value.copy(
                groups = listOf(group, other),
                expandedGroupId = group.id, allProfiles = profiles,
                groupProfiles = mapOf(group.id to profiles),
            ),
        )

        val list = compose.onNode(hasScrollToIndexAction())
        val row = compose.onNodeWithText(target.name)
        val targetKey = "profile:${group.id}:${target.id}"
        list.performScrollToKey("subscription:${group.id}")
        list.performScrollToKey(targetKey)
        row.assertIsDisplayed().performClick()
        verify(exactly = 1) { model.onProfileSelect(target) }
        update { copy(selectedProfileId = target.id) }
        row.assertIsDisplayed().assertIsSelected()

        val added = profile(257, "New route")
        val refreshed = listOf(added) + profiles
        update { copy(allProfiles = refreshed, groupProfiles = mapOf(group.id to refreshed)) }
        row.assertIsDisplayed().assertIsSelected()

        list.performScrollToKey("subscription:${group.id}")
        compose.onNodeWithText(group.name, useUnmergedTree = true).performClick()
        verify(exactly = 1) { model.onGroupExpand(group.id) }
        update { copy(expandedGroupId = null) }
        row.assertDoesNotExist()

        list.performScrollToKey("subscription:${other.id}")
        compose.onNodeWithText(other.name, useUnmergedTree = true).performClick()
        verify(exactly = 1) { model.onGroupExpand(other.id) }
        update { copy(expandedGroupId = other.id) }
        list.performScrollToKey("subscription:${other.id}")
        text(R.string.singbox_no_profiles_hint).assertIsDisplayed()

        list.performScrollToKey("subscription:${group.id}")
        compose.onNodeWithText(group.name, useUnmergedTree = true).performClick()
        verify(exactly = 2) { model.onGroupExpand(group.id) }
        update { copy(expandedGroupId = group.id) }
        list.performScrollToKey(targetKey)
        row.assertIsDisplayed().assertIsSelected()
        verify(exactly = 1) { model.onProfileSelect(any()) }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun largeTextKeepsPinnedRowReachableThroughEmptyRefreshFailureAndCancellation() {
        val profiles = (1L..48L).map { id -> profile(id, "Route-$id") }
        val target = profiles[19]
        val other = group.copy(id = 9, name = "Other")
        state.value = state.value.copy(groups = listOf(group, other), expandedGroupId = group.id)
        every { model.state } returns state
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                OzeroTheme {
                    SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chainModel)
                }
            }
        }

        val list = compose.onNode(hasScrollToIndexAction())
        val groupKey = "subscription:${group.id}"
        val targetKey = "profile:${group.id}:${target.id}"
        val row = compose.onNodeWithText(target.name)
        val menu = compose.onNodeWithTag("singbox-profile-menu-${target.id}")
        val cancel = compose.onNodeWithTag("singbox-group-cancel-${group.id}")
        val empty = text(R.string.singbox_no_profiles_hint)
        list.performScrollToKey(groupKey)
        empty.assertIsDisplayed()
        update { copy(isRefreshing = setOf(group.id)) }
        empty.assertDoesNotExist()
        cancel.assertIsDisplayed().performClick()
        verify(exactly = 1) { model.onCancel(refresh = true) }
        update { copy(isRefreshing = emptySet()) }
        empty.assertIsDisplayed()

        update { copy(allProfiles = profiles, groupProfiles = mapOf(group.id to profiles)) }
        list.performScrollToKey(targetKey)
        row.assertIsDisplayed().performClick()
        verify(exactly = 1) { model.onProfileSelect(target) }
        update { copy(selectedProfileId = target.id) }
        menu.assertIsDisplayed().performClick()
        text(R.string.saved_strategy_pin).assertIsDisplayed().performClick()
        verify(exactly = 1) { model.onPinProfile(target) }
        update { copy(pinnedProfileId = target.id, pinnedProfile = target) }

        update {
            copy(
                groups = listOf(group.copy(lastRefreshErrorCode = SubscriptionRefreshErrorCode.NETWORK), other),
                isRefreshing = setOf(group.id), isPinging = setOf(group.id),
            )
        }
        row.assertIsDisplayed().assertIsSelected()
        list.performScrollToKey(groupKey)
        val network = app.getString(R.string.singbox_refresh_error_network)
        compose.onNodeWithText(app.getString(R.string.singbox_refresh_error, network)).assertIsDisplayed()
        cancel.assertIsDisplayed().performClick()
        verify(exactly = 2) { model.onCancel(refresh = true) }
        verify(exactly = 0) { model.onCancel(ping = true) }
        update { copy(isRefreshing = emptySet()) }
        cancel.assertIsDisplayed().performClick()
        verify(exactly = 1) { model.onCancel(ping = true) }
        update { copy(isPinging = emptySet()) }

        list.performScrollToKey(targetKey)
        row.assertIsDisplayed().assertIsSelected()
        menu.assertIsDisplayed().performClick()
        text(R.string.saved_strategy_unpin).assertIsDisplayed().performClick()
        verify(exactly = 1) { model.onUnpinProfile(target.id) }
        verify(exactly = 1) { model.onProfileSelect(any()) }
    }
}
