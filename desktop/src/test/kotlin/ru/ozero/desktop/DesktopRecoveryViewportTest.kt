package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class DesktopRecoveryViewportTest {
    @Test
    fun `compact recovery window keeps the exit action reachable without unlocking it while busy`() = runComposeUiTest {
        val height = mutableStateOf(500.dp)
        val busy = mutableStateOf(true)
        var exits = 0
        setContent {
            Box(Modifier.size(320.dp, height.value)) {
                DesktopBackupRecoveryRequiredScreen(busy.value, onExit = { exits++ })
            }
        }
        val exit = onNodeWithText("Закрыть Ozero")
        exit.assertIsDisplayed().assertIsNotEnabled()
        runOnIdle { height.value = 240.dp }
        onNodeWithTag("backup_recovery_required").performMouseInput {
            moveTo(center)
            scroll(100f)
        }
        waitForIdle()
        exit.assertIsDisplayed().assertIsNotEnabled().performTouchInput { click() }
        runOnIdle {
            assertEquals(0, exits)
            busy.value = false
        }
        exit.assertIsDisplayed().performTouchInput { click() }
        runOnIdle { assertEquals(1, exits) }
    }
}
