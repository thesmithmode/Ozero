package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun SingboxInsecureDialog(state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions) {
    if (state.showInsecureConfirmation) {
        SingboxConfirmDialog(
            labels.insecureTitle, labels.insecureMessage, labels.insecureConfirm, labels.cancel,
            onConfirm = { actions.confirmInsecure(true) }, onDismiss = { actions.confirmInsecure(false) },
        )
    }
}

@Composable
internal fun SingboxProbeDialog(
    confirmProbe: Boolean, enabled: Boolean, labels: SingboxMainLabels, actions: SingboxMainActions,
    onDismiss: () -> Unit,
) {
    if (confirmProbe) {
        SingboxConfirmDialog(
            labels.probeTitle, labels.probeMessage, labels.probeConfirm, labels.cancel,
            confirmEnabled = enabled,
            onConfirm = {
                if (enabled) {
                    onDismiss()
                    actions.pingAll()
                }
            },
            onDismiss = onDismiss,
        )
    }
}

@Composable
internal fun SingboxCountryDialog(
    state: SingboxMainState, labels: SingboxMainLabels,
    countryGroup: String?, countryDraft: () -> Set<String>, onDismiss: () -> Unit,
    saving: Boolean, onSave: (String, Set<String>) -> Unit, onDraftChange: (Set<String>) -> Unit,
) {
    countryGroup?.let { id ->
        val group = state.groups.firstOrNull { it.id == id }
        if (group != null) {
            val countries = gfVpnCountryItems(
                (group.countryCodes + group.excludedCountries + countryDraft()).map { it to emptyList() },
            )
            AlertDialog(
                modifier = LocalSingboxDialogPresentation.current.modifier,
                properties = LocalSingboxDialogPresentation.current.properties,
                onDismissRequest = { onDismiss() }, title = { Text(labels.excluded) },
                text = {
                    SingboxCountryList(countries, countryDraft, onDraftChange)
                },
                confirmButton = {
                    TextButton(
                        enabled = group.policyEnabled && !saving,
                        onClick = { onSave(id, countryDraft()) },
                    ) { Text(labels.save) }
                },
                dismissButton = { TextButton(onClick = { onDismiss() }) { Text(labels.cancel) } },
            )
        }
    }
}

@Composable
private fun SingboxCountryList(
    countries: List<GfVpnCountryItem>, countryDraft: () -> Set<String>, onDraftChange: (Set<String>) -> Unit,
) {
    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
        items(countries, key = { it.code }) { country ->
            SingboxCountryRow(country, countryDraft, onDraftChange)
        }
    }
}

@Composable
private fun SingboxCountryRow(
    country: GfVpnCountryItem, countryDraft: () -> Set<String>, onDraftChange: (Set<String>) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("singbox-country-${country.code}")
            .toggleable(
                value = country.code in countryDraft(),
                role = Role.Checkbox,
                onValueChange = { checked ->
                    onDraftChange(
                        if (checked) {
                            countryDraft() + country.code
                        } else {
                            countryDraft() - country.code
                        },
                    )
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = country.code in countryDraft(), onCheckedChange = null)
        Text("${country.flag} ${country.name}")
    }
}

@Composable
internal fun SingboxDeleteGroupDialog(
    state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions,
    deleting: SingboxMainGroup?, onDismiss: () -> Unit,
) {
    deleting?.let { group ->
        val current = state.groups.firstOrNull { it.id == group.id }
        val message = current?.let { labels.deleteMessage(it.title) }
            ?: labels.missingGroupMessage
            ?: labels.deleteMessage(group.title)
        SingboxConfirmDialog(
            labels.deleteTitle, message, labels.delete, labels.cancel,
            onConfirm = {
                onDismiss()
                if (state.groups.any { it.id == group.id && it.deleteEnabled }) actions.deleteGroup(group.id)
            },
            onDismiss = { onDismiss() },
            confirmEnabled = state.groups.any { it.id == group.id && it.deleteEnabled },
        )
    }
}
