package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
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
class SingboxProfileMenuLiveUpdateComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun openMenuUsesCurrentPinStateAndLatestProfileAfterRefresh() {
        val original = profile(11, "Berlin")
        val refreshed = original.copy(name = "Berlin refreshed")
        render(
            state.value.copy(
                expandedGroupId = group.id,
                groupProfiles = mapOf(group.id to listOf(original)),
                allProfiles = listOf(original),
            ),
        )
        compose.onNodeWithTag("singbox-profile-menu-${original.id}").performClick()
        text(R.string.saved_strategy_pin).assertExists()
        update {
            copy(
                groupProfiles = mapOf(group.id to listOf(refreshed)),
                allProfiles = listOf(refreshed),
                pinnedProfileId = refreshed.id,
                pinnedProfile = refreshed,
            )
        }
        text(R.string.saved_strategy_unpin).performClick()
        verify(exactly = 1) { model.onUnpinProfile(refreshed.id) }
        verify(exactly = 0) { model.onPinProfile(any()) }

        update { copy(pinnedProfileId = null, pinnedProfile = null) }
        compose.onNodeWithTag("singbox-profile-menu-${refreshed.id}").performClick()
        text(R.string.saved_strategy_pin).performClick()
        verify(exactly = 1) { model.onPinProfile(refreshed) }
        verify(exactly = 0) { model.onPinProfile(original) }
    }
}
