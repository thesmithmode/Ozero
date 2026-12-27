package ru.ozero.app.ui

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.UrnetworkLocationGroupState
import ru.ozero.app.ui.settings.engines.UrnetworkLocationRowState
import ru.ozero.app.ui.settings.engines.urnetworkLocationGroups
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun UrnetworkLocationsComparisonFixture(
    selected: MutableState<String>,
    names: List<String> = listOf("Germany", "Japan"),
) {
    OzeroTheme {
        Surface {
            LazyColumn(Modifier.size(360.dp, 240.dp).testTag("urnetwork_locations_viewport")) {
                urnetworkLocationGroups(
                    listOf(
                        UrnetworkLocationGroupState(
                            null,
                            names.map { name ->
                                UrnetworkLocationRowState(
                                    key = name,
                                    name = name,
                                    flag = if (name == "Germany") "🇩🇪" else "🇯🇵",
                                    providerCount = 5,
                                    selected = selected.value == name,
                                    testTag = "urnetwork_fixture_$name",
                                )
                            },
                        ),
                    ),
                ) { selected.value = it }
            }
        }
    }
}
