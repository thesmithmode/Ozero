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
    fun `Linux explains TUN kill switch applies only during active full tunnel`() = checkRow(
        osName = "Linux",
        platformDetail =
        "Защита действует во время активного полнотуннельного подключения: маршрут TUN блокирует обход VPN " +
            "при сбое. Без активного подключения системный трафик не блокируется; настройка отдельно не отключается.",
    )

    @Test
    fun `Windows explains WFP kill switch applies only during guarded tunnel modes`() = checkRow(
        osName = "Windows 11",
        platformDetail =
        "Защита действует во время активного полнотуннельного подключения или режима обхода локальной сети: " +
            "сетевые фильтры блокируют обход VPN при сбое. Без активного подключения трафик не блокируется; " +
            "настройка отдельно не отключается.",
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
            onNodeWithText("Защита действует", substring = true).assertDoesNotExist()
        }
    }
}
