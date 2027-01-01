package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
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
class SingboxProfileRemovalLiveComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun removingProfileClosesItsPinMenuAndRestoredProfileUsesCurrentData() {
        val original = profile(11, "Berlin")
        val restored = original.copy(name = "Berlin restored")
        render(
            state.value.copy(
                expandedGroupId = group.id,
                groupProfiles = mapOf(group.id to listOf(original)),
                allProfiles = listOf(original),
            ),
        )
        compose.onNodeWithTag("singbox-profile-menu-${original.id}").performClick()
        text(R.string.saved_strategy_pin).assertExists()
        update { copy(groupProfiles = emptyMap(), allProfiles = emptyList()) }
        text(R.string.saved_strategy_pin).assertDoesNotExist()
        verify(exactly = 0) { model.onPinProfile(any()) }

        update { copy(groupProfiles = mapOf(group.id to listOf(restored)), allProfiles = listOf(restored)) }
        compose.onNodeWithTag("singbox-profile-menu-${restored.id}").performClick()
        text(R.string.saved_strategy_pin).performClick()
        verify(exactly = 1) { model.onPinProfile(restored) }
        verify(exactly = 0) { model.onPinProfile(original) }
    }

    @Test
    fun removedRowCannotBeSelectedAndRestoredRowSelectsUpdatedProfile() {
        val original = profile(12, "Old server")
        val restored = original.copy(name = "Updated server")
        render(
            state.value.copy(
                expandedGroupId = group.id,
                groupProfiles = mapOf(group.id to listOf(original)),
                allProfiles = listOf(original),
            ),
        )
        compose.onNodeWithText(original.name).assertExists()
        update { copy(groupProfiles = emptyMap(), allProfiles = emptyList()) }
        compose.onNodeWithText(original.name).assertDoesNotExist()
        verify(exactly = 0) { model.onProfileSelect(any()) }

        update { copy(groupProfiles = mapOf(group.id to listOf(restored)), allProfiles = listOf(restored)) }
        compose.onNodeWithText(restored.name).performClick()
        verify(exactly = 1) { model.onProfileSelect(restored) }
        verify(exactly = 0) { model.onProfileSelect(original) }
    }
}
