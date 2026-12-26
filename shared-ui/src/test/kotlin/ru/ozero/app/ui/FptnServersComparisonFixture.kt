package ru.ozero.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.FptnServerChoice
import ru.ozero.app.ui.settings.engines.FptnServerChoices
import ru.ozero.app.ui.settings.engines.FptnServersCard
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun FptnServersComparisonFixture(
    selected: MutableState<String>,
    names: List<String> = listOf("North", "South"),
) {
    OzeroTheme {
        Surface {
            Column(Modifier.size(360.dp, 500.dp).testTag("fptn_servers_viewport")) {
                FptnServersCard(true, "Your VPN servers", selected.value, onOpen = {})
                FptnServerChoices(
                    autoLabel = "Automatic",
                    autoSelected = selected.value == "Automatic",
                    onAutoSelect = { selected.value = "Automatic" },
                    servers = names.map { name ->
                        FptnServerChoice(
                            key = name,
                            label = name,
                            flag = "",
                            selected = selected.value == name,
                            tag = "fptn_fixture_$name",
                            onSelect = { selected.value = name },
                        )
                    },
                )
            }
        }
    }
}
