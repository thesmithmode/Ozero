package ru.ozero.app.ui.permission

import android.app.Application
import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationPermissionGuardMatrixTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `permission guard returns granted when Android reports the runtime permission granted`() {
        shadowOf(composeRule.activity.application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        composeRule.setContent { PermissionStateLabel() }

        composeRule.onNodeWithText("Granted").assertIsDisplayed()
    }

    @Test
    fun `permission guard exposes request state when permission has not been granted`() {
        composeRule.setContent { PermissionStateLabel() }

        composeRule.onNode(hasText("NeedsRequest") or hasText("Denied")).assertExists()
    }

    @Test
    @Config(sdk = [29])
    fun `permission guard skips runtime permission flow before Android 13`() {
        composeRule.setContent { PermissionStateLabel() }

        composeRule.onNodeWithText("NotApplicable").assertIsDisplayed()
    }
}

@androidx.compose.runtime.Composable
private fun PermissionStateLabel() {
    val state = rememberNotificationPermissionState()
    Text(state::class.simpleName.orEmpty())
}
