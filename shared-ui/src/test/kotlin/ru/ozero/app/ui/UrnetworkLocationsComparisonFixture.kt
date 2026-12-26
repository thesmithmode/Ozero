package ru.ozero.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.UrnetworkLocationListItem
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun UrnetworkLocationsComparisonFixture(
    selected: MutableState<String>,
    names: List<String> = listOf("Germany", "Japan"),
) {
    OzeroTheme {
        Surface {
            Column(Modifier.size(360.dp, 240.dp).testTag("urnetwork_locations_viewport")) {
                names.forEach { name ->
                    key(name) {
                        UrnetworkLocationListItem(
                            name = name,
                            flag = if (name == "Germany") "🇩🇪" else "🇯🇵",
                            providerCount = 5,
                            selected = selected.value == name,
                            onClick = { selected.value = name },
                            modifier = Modifier.testTag("urnetwork_fixture_$name"),
                        )
                    }
                }
            }
        }
    }
}
