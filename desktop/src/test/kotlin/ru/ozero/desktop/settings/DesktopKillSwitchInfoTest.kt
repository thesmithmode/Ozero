package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class DesktopKillSwitchInfoTest {
    @Test
    fun `Linux explains TUN routing without a switch`() = checkInfo(
        osName = "Linux",
        platformDetail = "В Linux таблица маршрутов TUN содержит блокирующий маршрут по умолчанию.",
    )

    @Test
    fun `Windows explains WFP protection without a switch`() = checkInfo(
        osName = "Windows 11",
        platformDetail = "В Windows сетевые фильтры защищают маршруты полного туннеля и режима обхода локальной сети.",
    )

    @Test
    fun `other systems show no TUN protection claim`() = checkInfo(osName = "Mac OS X", platformDetail = null)

    private fun checkInfo(osName: String, platformDetail: String?) = runComposeUiTest {
        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 520.dp, height = 180.dp)) {
                    DesktopKillSwitchInfo(osName)
                }
            }
        }

        onNodeWithText("Kill switch").assertExists()
        onNodeWithText("Отдельного переключателя нет.").assertExists()
        onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)).assertDoesNotExist()
        if (platformDetail != null) {
            onNodeWithText(platformDetail).assertExists()
        } else {
            onNodeWithText("TUN", substring = true).assertDoesNotExist()
        }
    }
}
