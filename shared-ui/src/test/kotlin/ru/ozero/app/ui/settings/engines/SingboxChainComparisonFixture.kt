package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroTheme

/** The same real chain rows and labels in a full 360dp viewport on each platform. */
@Composable
internal fun SingboxChainComparisonFixture(order: MutableState<List<String>>) {
    OzeroTheme {
        Surface(Modifier.size(360.dp, 720.dp).testTag("singbox_chain_viewport")) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                SingboxChainHeading(
                    "sing-box chain",
                    "The first profile is closest to the internet. " +
                        "The selected sing-box server connects through this chain.",
                    null,
                )
                order.value.forEachIndexed { index, name ->
                    SingboxChainStepRow(
                        SingboxChainStepPresentation(
                            name, "Step ${index + 1}", "Remove", index == 0, index == order.value.lastIndex,
                        ),
                        onRemove = { order.value = order.value - name },
                        onMoveUp = { order.value = order.value.reversed() },
                        onMoveDown = { order.value = order.value.reversed() },
                        testTagPrefix = "chain-$name-",
                    )
                }
            }
        }
    }
}
