package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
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
class SingboxSubscriptionRecoveryComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun deletionConfirmationTracksTheOriginalGroupAcrossCatalogueUpdates() {
        val other = group.copy(id = 9, name = "Other")
        render(state.value.copy(groups = listOf(group, other)))
        compose.onNodeWithTag("singbox_delete_group_${group.id}").performClick()
        val confirm = compose.onNode(
            hasText(app.getString(R.string.singbox_group_delete)) and hasAnyAncestor(isDialog()),
        )
        update { copy(groups = listOf(other)) }
        confirm.assertIsNotEnabled()
        verify(exactly = 0) { model.onDeleteGroup(any()) }

        val restored = group.copy(name = "Restored")
        update { copy(groups = listOf(other, restored)) }
        confirm.assertIsEnabled().performClick()
        verify(exactly = 1) { model.onDeleteGroup(restored) }
        verify(exactly = 0) { model.onDeleteGroup(other) }
        verify(exactly = 0) { model.onDeleteGroup(group) }
    }
}
