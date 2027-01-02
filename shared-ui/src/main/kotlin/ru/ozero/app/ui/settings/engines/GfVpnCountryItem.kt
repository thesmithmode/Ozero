package ru.ozero.app.ui.settings.engines

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import java.util.Locale
import ru.ozero.app.ui.settings.SettingsDropdown
import ru.ozero.app.ui.settings.SettingsOptionCard
import ru.ozero.app.ui.theme.LocalCountryFlagFont

internal data class GfVpnCountryItem(
    val code: String,
    val iso: String,
    val flag: String,
    val name: String,
    val choices: List<Pair<String, String>>,
)

private const val REGIONAL_INDICATOR_A = 0x1F1E6

/** Preserve the source's keys and labels; only the country presentation is shared. */
internal fun gfVpnCountryItems(
    countries: List<Pair<String, List<Pair<String, String>>>>,
    locale: Locale = Locale.getDefault(Locale.Category.DISPLAY),
): List<GfVpnCountryItem> = countries.map { (code, choices) ->
    val iso = code.take(2)
    val flag = iso.map { String(Character.toChars(REGIONAL_INDICATOR_A + it.code - 'A'.code)) }
        .joinToString("")
    GfVpnCountryItem(code, iso, flag, Locale("", iso).getDisplayCountry(locale), choices)
}.sortedWith(
    compareByDescending<GfVpnCountryItem> { it.iso == "RU" }
        .thenByDescending { it.choices.size }
        .thenBy { it.name },
)

@Composable
internal fun GfVpnCountryCard(
    item: GfVpnCountryItem,
    selected: Boolean,
    enabled: Boolean,
    label: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val font = LocalCountryFlagFont.current
    val start = label.indexOf(item.flag)
    val text = if (font == null || item.flag.isEmpty() || start < 0) {
        AnnotatedString(label)
    } else {
        AnnotatedString.Builder(label).apply {
            addStyle(SpanStyle(fontFamily = font), start, start + item.flag.length)
        }.toAnnotatedString()
    }
    SettingsOptionCard(text, selected, enabled, { onSelect(item.code) }, modifier)
}

@Composable
internal fun GfVpnCountryDropdown(
    item: GfVpnCountryItem,
    selection: String,
    enabled: Boolean,
    serverLabel: String,
    anyLabel: String,
    onSelect: (String) -> Unit,
    choiceModifier: (String) -> Modifier = { Modifier },
) {
    SettingsDropdown(
        label = serverLabel,
        selected = selection,
        choices = listOf(item.code to anyLabel) + item.choices,
        enabled = enabled,
        onSelect = onSelect,
        choiceModifier = choiceModifier,
    )
}

internal data class GfVpnCountrySelectionState(
    val country: GfVpnCountryItem,
    val label: @Composable () -> String,
    val selected: Boolean,
    val selection: String,
    val enabled: Boolean,
    val serverLabel: @Composable () -> String,
    val anyLabel: @Composable () -> String,
    val dropdownLimit: Int = Int.MAX_VALUE,
)

internal data class GfVpnCountrySelectionActions(
    val onSelectCountry: (String) -> Unit,
    val onSelectServer: (String) -> Unit,
    val countryModifier: (String) -> Modifier = { Modifier },
    val choiceModifier: (String) -> Modifier = { Modifier },
)

internal fun androidx.compose.foundation.lazy.LazyListScope.gfVpnCountrySelectionItems(
    state: GfVpnCountrySelectionState,
    actions: GfVpnCountrySelectionActions,
) {
    val country = state.country
    item("country:${country.code}") {
        GfVpnCountryCard(
            item = country,
            selected = state.selected,
            enabled = state.enabled,
            label = state.label(),
            onSelect = actions.onSelectCountry,
            modifier = actions.countryModifier(country.code),
        )
    }
    if (!state.selected) return
    if (country.choices.size <= state.dropdownLimit) {
        item("country-menu:${country.code}") {
            GfVpnCountryDropdown(
                item = country,
                selection = state.selection,
                enabled = state.enabled,
                serverLabel = state.serverLabel(),
                anyLabel = state.anyLabel(),
                onSelect = actions.onSelectServer,
                choiceModifier = actions.choiceModifier,
            )
        }
    } else {
        item("country-menu:${country.code}") {
            Text(state.serverLabel(), style = MaterialTheme.typography.titleSmall)
        }
        items(country.choices.size, key = { index -> "node:" + country.choices[index].first }) { index ->
            val (key, label) = country.choices[index]
            SettingsOptionCard(
                label = label,
                selected = state.selection == key,
                enabled = state.enabled,
                onClick = { actions.onSelectServer(key) },
                modifier = actions.choiceModifier(key),
            )
        }
    }
}
