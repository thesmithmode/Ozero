package ru.ozero.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.util.Locale
import ru.ozero.app.ui.settings.engines.GfVpnCountryCard
import ru.ozero.app.ui.settings.engines.GfVpnCountryDropdown
import ru.ozero.app.ui.settings.engines.gfVpnCountryItems
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun GfVpnCountryComparisonFixture(selection: MutableState<String>) {
    val countries = gfVpnCountryItems(
        listOf("DE" to listOf("DE1" to "DE1"), "RU" to listOf("RU1" to "RU1", "RU2" to "RU2")),
        Locale.forLanguageTag("ru"),
    )
    OzeroTheme {
        Surface {
            Column(
                Modifier.size(360.dp, 250.dp).testTag("gfvpn_country_360").padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                countries.forEach { country ->
                    val selected = selection.value == country.code ||
                        country.choices.any { it.first == selection.value }
                    GfVpnCountryCard(
                        item = country,
                        selected = selected,
                        enabled = true,
                        label = "${country.flag} ${country.name} — серверов: ${country.choices.size}",
                        onSelect = { selection.value = it },
                    )
                    if (selected) {
                        GfVpnCountryDropdown(
                            item = country,
                            selection = selection.value,
                            enabled = true,
                            serverLabel = "Сервер",
                            anyLabel = "Любой сервер группы",
                            onSelect = { selection.value = it },
                        )
                    }
                }
            }
        }
    }
}
