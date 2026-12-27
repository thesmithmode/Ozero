package ru.ozero.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import ru.ozero.app.ui.components.EngineChip
import ru.ozero.app.ui.components.HomeConnectionStatusModel
import ru.ozero.app.ui.components.HomePowerControl
import ru.ozero.app.ui.components.SharedHomeScreen
import ru.ozero.app.ui.components.POWER_DISC_TEST_TAG
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.components.HomeCardsModel
import ru.ozero.app.ui.components.HomeDock
import ru.ozero.app.ui.components.DockTab
import ru.ozero.app.ui.components.BOTTOM_DOCK_TEST_TAG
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

    fun homeStatusChanges(compact: Boolean, runOnIdle: (() -> Unit) -> Unit) {
        val status = mutableStateOf(HomeConnectionStatusModel("Disconnected", null))
        render {
            OzeroTheme {
                Box(Modifier.size(360.dp, if (compact) 600.dp else 800.dp)) {
                    SharedHomeScreen(
                        scrollState = rememberScrollState(),
                        status = status.value,
                        power = HomePowerControl(
                            state = PowerDiscState.Off,
                            description = "Connect",
                            logo = ColorPainter(Color.White),
                            onClick = {},
                        ),
                        cards = HomeCardsModel(),
                        engineSelector = {},
                        dock = null,
                    )
                }
            }
        }
        ui.onNodeWithText("Disconnected").assertIsDisplayed()
        runOnIdle { status.value = HomeConnectionStatusModel("Connected", "WARP") }
        ui.onNodeWithText("Connected").assertIsDisplayed()
        ui.onNodeWithText("WARP").assertIsDisplayed()
        ui.onNodeWithText("Disconnected").assertDoesNotExist()
        runOnIdle { status.value = HomeConnectionStatusModel("Disconnecting", null) }
        ui.onNodeWithText("Disconnecting").assertIsDisplayed()
        ui.onNodeWithText("WARP").assertDoesNotExist()
    }

    fun regularHomeSpacing(withGapContent: Boolean) {
        render {
            Box(Modifier.size(360.dp, 720.dp).testTag("regular_home_frame")) {
                SharedHomeScreen(
                    scrollState = rememberScrollState(),
                    status = HomeConnectionStatusModel("Disconnected", null),
                    power = HomePowerControl(PowerDiscState.Off, "Connect", ColorPainter(Color.White), onClick = {}),
                    cards = HomeCardsModel(killswitchText = "Killswitch"),
                    engineSliderVisible = withGapContent,
                    engineSelector = {
                        Column {
                            Box(Modifier.size(100.dp, 20.dp).testTag("regular_last_control"))
                            if (withGapContent) {
                                androidx.compose.foundation.layout.Spacer(Modifier.height(2.dp))
                                Box(Modifier.size(80.dp, 4.dp).testTag("regular_gap_content"))
                            }
                        }
                    },
                    dock = HomeDock(listOf(DockTab("home", Icons.Default.Home, "Home")), "home") {},
                )
            }
        }
        val first = ui.onNodeWithTag(MainScreenTestTags.KILLSWITCH_BADGE).getUnclippedBoundsInRoot()
        val last = ui.onNodeWithTag("regular_last_control").getUnclippedBoundsInRoot()
        val dock = ui.onNodeWithTag(BOTTOM_DOCK_TEST_TAG).getUnclippedBoundsInRoot()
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
