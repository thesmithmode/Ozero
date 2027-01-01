package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.UrnetworkProvideNetworkSection
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class UrnetworkProvideNetworkLayoutTest {
    @Test
    fun `unequal length cost options have one outline and both remain selectable`() = runComposeUiTest {
        val unmetered = DesktopStrings.get("ur_unmetered_network", "en")
        val any = DesktopStrings.get("ur_any_network", "en")
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                var selected by remember { mutableStateOf("unmetered") }
                Column(Modifier.width(296.dp)) {
                    UrnetworkProvideNetworkSection(
                        "Share bandwidth", "Provide on network", null,
                        listOf("unmetered" to unmetered, "any" to any), selected, { selected = it },
                    )
                }
            }
        }
        for (label in listOf(unmetered, any)) {
            onNodeWithText(label).performClick().assertIsSelected()
            val left = onNodeWithText(unmetered).getUnclippedBoundsInRoot()
            val right = onNodeWithText(any).getUnclippedBoundsInRoot()
            assertEquals(left.top, right.top)
            assertEquals(left.bottom, right.bottom)
        }
    }
}
