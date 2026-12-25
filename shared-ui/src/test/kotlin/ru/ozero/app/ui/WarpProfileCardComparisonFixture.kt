package ru.ozero.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.WarpProfileCard
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun WarpProfileCardComparisonFixture(selected: MutableState<Boolean>, edit: () -> Unit, delete: () -> Unit) {
    OzeroTheme {
        Surface {
            Column(Modifier.size(360.dp, 140.dp).testTag("warp_profile_card_360").padding(16.dp)) {
                WarpProfileCard("WARP", "192.0.2.1:2408", selected.value, { selected.value = true }) {
                    IconButton(onClick = edit, modifier = Modifier.testTag("warp-card-edit")) {
                        Icon(Icons.Filled.Edit, contentDescription = null)
                    }
                    IconButton(onClick = delete, modifier = Modifier.testTag("warp-card-delete")) {
                        Icon(Icons.Filled.Delete, contentDescription = null)
                    }
                }
            }
        }
    }
}
