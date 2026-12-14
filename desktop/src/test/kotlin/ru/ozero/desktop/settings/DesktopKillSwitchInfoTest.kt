package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class DesktopKillSwitchInfoTest {
    @Test
    fun `Linux shows the Android Killswitch switch fixed on because TUN routing blocks leaks`() = checkRow(
        osName = "Linux",
        platformDetail = "В ПК-версии всегда включён: в Linux таблица маршрутов TUN содержит блокирующий маршрут " +
            "по умолчанию, поэтому выключить его отдельно нельзя.",
    )

    @Test
    fun `Windows shows the Android Killswitch switch fixed on because WFP filters block leaks`() = checkRow(
        osName = "Windows 11",
        platformDetail = "В ПК-версии всегда включён: в Windows сетевые фильтры защищают маршруты полного туннеля " +
            "и режима обхода локальной сети, поэтому выключить его отдельно нельзя.",
    )

    @Test
    fun `other systems show the switch off without a TUN protection claim`() =
        checkRow(osName = "Mac OS X", platformDetail = null)

    private fun checkRow(osName: String, platformDetail: String?) = runComposeUiTest {
        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 520.dp, height = 220.dp)) {
                    DesktopKillSwitchRow(osName)
                }
            }
        }

        onNodeWithText("Killswitch").assertExists()
        onNodeWithText("Только в TUN: блокировать весь трафик при падении тоннеля до восстановления").assertExists()
        val switch = onNodeWithTag(DESKTOP_KILLSWITCH_TAG).assertIsNotEnabled()
        if (platformDetail != null) {
            switch.assertIsOn()
            onNodeWithText(platformDetail).assertExists()
        } else {
            switch.assertIsOff()
            onNodeWithText("всегда включён", substring = true).assertDoesNotExist()
        }
    }
}
