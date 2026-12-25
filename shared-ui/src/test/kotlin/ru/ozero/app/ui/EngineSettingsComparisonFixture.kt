package ru.ozero.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.GfVpnModeSelector
import ru.ozero.app.ui.settings.engines.UrnetworkLocationRow
import ru.ozero.app.ui.settings.engines.UrnetworkLocationSearch
import ru.ozero.app.ui.settings.engines.UrnetworkModeLabels
import ru.ozero.app.ui.settings.engines.UrnetworkModeSection
import ru.ozero.app.ui.theme.OzeroTheme

/** Identical data and width for Android and Desktop screenshot artifacts. */
@Composable
internal fun EngineSettingsComparisonFixture(
    gfMode: MutableState<String>,
    urMode: MutableState<String>,
    fixedIp: MutableState<Boolean>,
    allowDirect: MutableState<Boolean>,
    regionSelected: MutableState<Boolean>,
) {
    val query = remember { mutableStateOf("") }
    OzeroTheme {
        Surface {
            Column(
                Modifier.size(360.dp, 620.dp).testTag("engine_settings_360")
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                GfVpnModeSelector(
                    selection = gfMode.value,
                    modes = listOf(
                        "auto" to "Auto", "performance" to "Fast", "reliability" to "Reliable",
                        "whitelist-ru" to "Whitelist (Russia)",
                    ),
                    enabled = true,
                    onSelect = { gfMode.value = it },
                    testTagPrefix = "gf-mode-",
                )
                UrnetworkModeSection(
                    selected = urMode.value,
                    fixedIp = fixedIp.value,
                    allowDirect = allowDirect.value,
                    labels = UrnetworkModeLabels(
                        "Mode", listOf("auto" to "Auto", "quality" to "Quality", "speed" to "Speed"),
                        "Choose a mode", "Fixed IP size", "Enhanced anonymization",
                    ),
                    onSelect = { urMode.value = it },
                    onToggleFixedIp = { fixedIp.value = it },
                    onToggleAllowDirect = { allowDirect.value = it },
                    modeTestTagPrefix = "ur-mode-",
                    switchTagsOnControl = true,
                )
                UrnetworkLocationSearch(
                    query = query.value, hint = "Search locations", onQueryChange = { query.value = it },
                    modifier = Modifier.testTag("ur-search"),
                )
                UrnetworkLocationRow(
                    name = "Germany", flag = "🇩🇪", providerCount = 7,
                    selected = regionSelected.value, onClick = { regionSelected.value = true },
                    modifier = Modifier.fillMaxWidth().testTag("ur-region"),
                )
            }
        }
    }
}
