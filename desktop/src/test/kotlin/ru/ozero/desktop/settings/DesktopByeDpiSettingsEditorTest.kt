package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelectable
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopByeDpiSettingsEditorTest {
    @Test
    fun `hosts filter labels form accessible selectable options`() = runComposeUiTest {
        var saved: DesktopByeDpiSettings? = null
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 600.dp)) {
                    DesktopByeDpiSettingsEditor(
                        settings = DesktopByeDpiSettings(),
                        error = null,
                        enabled = true,
                        onSave = { saved = it },
                    )
                }
            }
        }

        val disabledOption = onNode(hasText("Выключен") and isSelectable())
        val blacklistOption = onNode(hasText("Исключить указанные домены") and isSelectable())
        disabledOption.assertIsSelectable().assertIsSelected()
        blacklistOption.performClick().assertIsSelected()
        disabledOption.assertIsNotSelected()

        onNode(hasText("Сохранить параметры")).performClick()
        assertEquals(DesktopByeDpiHostsMode.BLACKLIST, saved?.hostsMode)
    }
}
