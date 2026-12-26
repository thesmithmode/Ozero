package ru.ozero.app.ui.settings.engines

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import java.util.Locale
import ru.ozero.app.ui.settings.SettingsDropdown
import ru.ozero.app.ui.settings.SettingsOptionCard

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
    SettingsOptionCard(label, selected, enabled, { onSelect(item.code) }, modifier)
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
