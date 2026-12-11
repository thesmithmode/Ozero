package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import ru.ozero.enginewarp.DnsPresets

@OptIn(ExperimentalTestApi::class)
class DesktopDnsSettingsScreenMatrixTest {
    @Test
    fun `every DNS preset is selectable and updates the saved summary`() = runComposeUiTest {
        var selectedPresetId by mutableStateOf(DnsPresets.ALL.first().id)
        val selectedPresets = mutableListOf<String>()
        val error = "Не удалось сохранить DNS-сервер."
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(620.dp, 760.dp)) {
                    DesktopDnsSettingsScreen(
                        settings = DesktopDnsSettings(
                            selectedPresetId = selectedPresetId,
                            onPresetSelected = { id ->
                                selectedPresets += id
                                selectedPresetId = id
                            },
                        ),
                        preferencesError = error,
                    )
                }
            }
        }

        DnsPresets.ALL.forEach { preset ->
            onNodeWithText(error).assertIsDisplayed()
            onNodeWithText("DNS-сервер").performClick()

            DnsPresets.ALL.forEach { option ->
                val optionNode = onNodeWithTag("desktop-dns-preset-${option.id}").performScrollTo()
                if (option.id == preset.id) {
                    optionNode.assertIsSelected()
                } else {
                    optionNode.assertIsNotSelected()
                }
            }

            onNodeWithTag("desktop-dns-preset-${preset.id}").performScrollTo().performClick()
            waitForIdle()
            assertEquals(preset.id, selectedPresets.last())
            onNodeWithText("${preset.name} · ${preset.servers.first { '.' in it }}").assertIsDisplayed()
        }

        assertEquals(DnsPresets.ALL.map { it.id }, selectedPresets)
    }

    @Test
    fun `settings route entry shows the matching primary IPv4 and forwards navigation`() = runComposeUiTest {
        var presetId by mutableStateOf(DnsPresets.ALL.first().id)
        var opened = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(620.dp, 160.dp)) {
                    DesktopDnsSettingsEntry(selectedPresetId = presetId, onOpen = { opened++ })
                }
            }
        }

        DnsPresets.ALL.forEachIndexed { index, preset ->
            runOnIdle { presetId = preset.id }
            waitForIdle()
            onNodeWithText("DNS для TUN").assertIsDisplayed().performClick()
            onNodeWithText("${preset.name} · ${preset.servers.first { '.' in it }}")
                .assertIsDisplayed()
            assertEquals(index + 1, opened)
        }
    }
}
