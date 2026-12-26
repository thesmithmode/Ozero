package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun SingboxSubscriptionFieldsComparisonFixture(name: MutableState<String>, url: MutableState<String>) {
    OzeroTheme {
        Surface {
            Box(Modifier.size(360.dp, 200.dp).testTag("singbox_fields_viewport")) {
                SingboxSubscriptionFields(
                    name = name.value,
                    url = url.value,
                    labels = SingboxSubscriptionFieldLabels("Name", "Subscription URL", "Automatic name"),
                    onNameChange = { name.value = it },
                    onUrlChange = { url.value = it },
                    nameTag = "singbox_fixture_name",
                    urlTag = "singbox_fixture_url",
                )
            }
        }
    }
}
