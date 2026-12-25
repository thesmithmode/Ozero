package ru.ozero.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import ru.ozero.app.ui.components.EngineChip
import ru.ozero.app.ui.components.POWER_DISC_TEST_TAG
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.components.RegularHomeLayout
import ru.ozero.app.ui.components.SharedPowerDisc
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.EngineId

/** Runs against the same production components in both Compose test hosts. */
internal class SharedHomeControlsChecks(
    private val ui: SemanticsNodeInteractionsProvider,
    private val render: (@Composable () -> Unit) -> Unit,
) {
    fun neutralAndDisabledDisc(runOnIdle: (() -> Unit) -> Unit) {
        val state = mutableStateOf(PowerDiscState.Off)
        val neutral = mutableStateOf(true)
        val enabled = mutableStateOf(false)
        val animateIdle = mutableStateOf(false)
        val clicks = mutableListOf<PowerDiscState>()
        render {
            OzeroTheme {
                SharedPowerDisc(
                    state = state.value,
                    onClick = { clicks += state.value },
                    contentDescription = "VPN",
                    diameter = 96.dp,
                    enabled = enabled.value,
                    animateIdle = animateIdle.value,
                    neutral = neutral.value,
                    logo = {},
                )
            }
        }

        val disc = ui.onNodeWithTag(POWER_DISC_TEST_TAG)
        disc.assertContentDescriptionEquals("VPN").assertIsNotEnabled()
        runOnIdle {
            state.value = PowerDiscState.Connecting
            neutral.value = false
            enabled.value = true
        }
        disc.assertIsEnabled().performClick()
        runOnIdle {
            state.value = PowerDiscState.Switching
            animateIdle.value = true
        }
        disc.assertIsEnabled().performClick()
        runOnIdle { state.value = PowerDiscState.Connected }
        disc.assertIsEnabled().performClick()
        runOnIdle { state.value = PowerDiscState.Off }
        disc.assertIsEnabled().performClick()
        runOnIdle { animateIdle.value = false }
        disc.assertIsEnabled().performClick()
        runOnIdle {
            assertEquals(
                listOf(
                    PowerDiscState.Connecting,
                    PowerDiscState.Switching,
                    PowerDiscState.Connected,
                    PowerDiscState.Off,
                    PowerDiscState.Off,
                ),
                clicks,
            )
        }
    }

    fun regularHomeSpacing(withGapContent: Boolean) {
        render {
            Box(Modifier.size(360.dp, 720.dp).testTag("regular_home_frame")) {
                RegularHomeLayout(
                    status = { Box(Modifier.size(100.dp, 24.dp)) },
                    power = { Box(Modifier.size(160.dp)) },
                    controls = {
                        Box(Modifier.size(100.dp, 20.dp).testTag("regular_first_control"))
                        Box(Modifier.size(100.dp, 20.dp).testTag("regular_last_control"))
                    },
                    dock = { Box(Modifier.size(200.dp, 60.dp).testTag("regular_dock")) },
                    controlsDockGap = {
                        if (withGapContent) Box(Modifier.size(80.dp, 4.dp).testTag("regular_gap_content"))
                    },
                )
            }
        }
        val first = ui.onNodeWithTag("regular_first_control").getUnclippedBoundsInRoot()
        val last = ui.onNodeWithTag("regular_last_control").getUnclippedBoundsInRoot()
        val dock = ui.onNodeWithTag("regular_dock").getUnclippedBoundsInRoot()
        val frame = ui.onNodeWithTag("regular_home_frame").getUnclippedBoundsInRoot()
        assertEquals(8.dp, last.top - first.bottom)
        assertEquals(8.dp, dock.top - last.bottom)
        assertEquals(16.dp, frame.bottom - dock.bottom)
        if (withGapContent) {
            val gap = ui.onNodeWithTag("regular_gap_content").getUnclippedBoundsInRoot()
            assertEquals(2.dp, gap.top - last.bottom)
            assertEquals(2.dp, dock.top - gap.bottom)
        }
    }

    fun controlsAtPhoneWidth() {
        val connected = mutableStateOf(false)
        val selected = mutableStateOf<EngineId?>(null)
        render {
            Column(Modifier.width(360.dp).testTag("home_frame"), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(204.dp), contentAlignment = Alignment.Center) {
                    SharedPowerDisc(
                        state = if (connected.value) PowerDiscState.Connected else PowerDiscState.Off,
                        onClick = { connected.value = true },
                        contentDescription = if (connected.value) "Disconnect" else "Connect",
                        diameter = 204.dp,
                        enabled = !connected.value,
                        animateIdle = false,
                    ) { logo -> Box(logo) {} }
                }
                EngineChip(null, selected.value == null, "Auto", "auto_chip", { selected.value = it })
                EngineChip(EngineId.SINGBOX, selected.value == EngineId.SINGBOX, "Auto", "engine_chip", {
                    selected.value = it
                })
            }
        }
        val frame = ui.onNodeWithTag("home_frame").getUnclippedBoundsInRoot()
        assertEquals(360.dp, frame.right - frame.left)
        val disc = ui.onNodeWithTag(POWER_DISC_TEST_TAG)
        val bounds = disc.getUnclippedBoundsInRoot()
        assertEquals(160.dp, bounds.right - bounds.left)
        assertEquals(160.dp, bounds.bottom - bounds.top)
        disc.assertContentDescriptionEquals("Connect").performClick()
        disc.assertContentDescriptionEquals("Disconnect").assertIsNotEnabled()
        ui.onNodeWithTag("auto_chip").assertIsSelected()
        ui.onNodeWithTag("engine_chip").performClick().assertIsSelected()
        ui.onNodeWithTag("auto_chip").performClick().assertIsSelected()
    }
}
