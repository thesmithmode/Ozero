package ru.ozero.desktop.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class DesktopKillSwitchInfoTest {
    @Test
    fun `Linux explains TUN routing without a switch`() = checkInfo(
        osName = "Linux",
        platformDetail = "В Linux правила маршрутизации TUN сохраняются при сбое туннеля.",
    )

    @Test
    fun `Windows explains WFP protection without a switch`() = checkInfo(
        osName = "Windows 11",
        platformDetail = "В Windows фильтры блокируют прямой выход трафика TUN при потере маршрута.",
    )

    @Test
    fun `other systems show no TUN protection claim`() = checkInfo(osName = "Mac OS X", platformDetail = null)

    private fun checkInfo(osName: String, platformDetail: String?) = runComposeUiTest {
        setContent { MaterialTheme { DesktopKillSwitchInfo(osName) } }

        onNodeWithText("Kill switch").assertIsDisplayed()
        onNodeWithText("Отдельного переключателя нет.").assertIsDisplayed()
        onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)).assertDoesNotExist()
        if (platformDetail != null) {
            onNodeWithText(platformDetail).assertIsDisplayed()
        } else {
            onNodeWithText("TUN", substring = true).assertDoesNotExist()
        }
    }
}
