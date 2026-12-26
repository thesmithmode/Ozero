package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

data class SingboxSubscriptionFieldLabels(
    val name: String,
    val url: String,
    val namePlaceholder: String? = null,
)

/** The Android subscription fields with platform-owned input, errors and editing rules. */
@Composable
fun SingboxSubscriptionFields(
    name: String,
    url: String,
    labels: SingboxSubscriptionFieldLabels,
    onNameChange: (String) -> Unit,
    onUrlChange: (String) -> Unit,
    nameEnabled: Boolean = true,
    urlEnabled: Boolean = true,
    urlError: String? = null,
    nameTag: String? = null,
    urlTag: String? = null,
) {
    Column {
        OutlinedTextField(
            value = name,
            onValueChange = onNameChange,
            enabled = nameEnabled,
            label = { Text(labels.name) },
            placeholder = if (labels.namePlaceholder != null) {
                { Text(labels.namePlaceholder) }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth().then(nameTag?.let { Modifier.testTag(it) } ?: Modifier),
            singleLine = true,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = url,
            onValueChange = onUrlChange,
            enabled = urlEnabled,
            label = { Text(labels.url) },
            modifier = Modifier.fillMaxWidth().then(urlTag?.let { Modifier.testTag(it) } ?: Modifier),
            singleLine = true,
            isError = urlError != null,
            supportingText = if (urlError != null) {
                { Text(urlError) }
            } else {
                null
            },
        )
    }
}
