package ru.ozero.app.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.components.ExitNodeStatus
import ru.ozero.app.ui.components.HomeIpModel
import ru.ozero.app.ui.components.HomePeerValue
import ru.ozero.app.ui.components.HomeProxyModel
import ru.ozero.app.ui.components.HomeStatusCards
import ru.ozero.app.ui.components.HomeTrafficCard
import ru.ozero.app.ui.components.HomeTrafficModel
import ru.ozero.app.ui.components.TrafficTimeframe
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonnet.IpInfo
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainScreenIpInfoCardMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `exit node content matrix covers each data state and incomplete metadata`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = mutableStateOf<IpInfoState>(IpInfoState.Idle)
        composeRule.setContent {
            OzeroTheme {
                IpInfoCard(state = state.value, onRefresh = {})
            }
        }

        val cases = listOf(
            Case(IpInfoState.Idle, context.getString(R.string.ip_card_loading), null),
            Case(IpInfoState.Loading, context.getString(R.string.ip_card_loading), null),
            Case(IpInfoState.AutoSelected, context.getString(R.string.urnetwork_auto_select), null),
            Case(
                IpInfoState.Loaded(IpInfo("203.0.113.7", "Exampleland", "US", "Example City", 1L)),
                "203.0.113.7",
                "Example City, Exampleland",
            ),
            Case(
                IpInfoState.Loaded(IpInfo("", "Exampleland", null, "Example City", 2L)),
                "Exampleland",
                null,
            ),
            Case(
                IpInfoState.Loaded(IpInfo("  ", " ", "USA", null, 3L)),
                context.getString(R.string.ip_card_country_unknown),
                null,
            ),
            Case(
                IpInfoState.Loaded(IpInfo("198.51.100.9", null, null, null, 4L)),
                "198.51.100.9",
                context.getString(R.string.ip_card_country_unknown),
            ),
            Case(
                IpInfoState.Loaded(IpInfo("192.0.2.1", null, "USA", "Example City", 5L)),
                "192.0.2.1",
                "Example City, ${context.getString(R.string.ip_card_country_unknown)}",
            ),
        )

        cases.forEach { case ->
            composeRule.runOnIdle { state.value = case.state }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(case.primary).assertIsDisplayed()
            case.location?.let { composeRule.onNodeWithText(it).assertIsDisplayed() }
            if (case.location == null && case.primary != context.getString(R.string.ip_card_country_unknown)) {
                composeRule.onAllNodesWithText(context.getString(R.string.ip_card_country_unknown)).assertCountEquals(0)
            }
        }

        val error = "gateway timeout"
        composeRule.runOnIdle { state.value = IpInfoState.Error(error) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(context.getString(R.string.ip_card_error, error)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.ip_card_refresh)).assertIsDisplayed()
    }

    @Test
    fun `peer column matrix distinguishes hidden empty unavailable searching and count`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val peers = mutableStateOf<PeerCase?>(null)
        composeRule.setContent {
            OzeroTheme {
                val value = peers.value
                IpInfoCard(
                    state = IpInfoState.AutoSelected,
                    onRefresh = {},
                    urnetworkPeerCount = value?.count,
                    urnetworkSearchSeconds = value?.searchSeconds,
                )
            }
        }

        val unavailable = context.getString(R.string.engine_status_peers_unavailable)
        val searching = context.getString(R.string.engine_status_peers_searching_value, 20)
        val cases = listOf(
            PeerCase(null, null, expected = null),
            PeerCase(0, null, expected = unavailable),
            PeerCase(0, 19, expected = unavailable),
            PeerCase(0, 20, expected = searching),
            PeerCase(3, 60, expected = "3"),
            PeerCase(-1, 21, expected = context.getString(R.string.engine_status_peers_searching_value, 21)),
            PeerCase(null, 0, expected = unavailable),
        )
        cases.forEach { case ->
            composeRule.runOnIdle { peers.value = case }
            composeRule.waitForIdle()
            if (case.expected == null) {
                composeRule
                    .onAllNodesWithText(context.getString(R.string.engine_status_peers_title))
                    .assertCountEquals(0)
                composeRule.onAllNodesWithText(unavailable).assertCountEquals(0)
            } else {
                composeRule.onNodeWithText(context.getString(R.string.engine_status_peers_title)).assertIsDisplayed()
                composeRule.onNodeWithText(case.expected).assertIsDisplayed()
            }
        }
    }

    @Test
    fun `clicking info card refreshes exactly once`() {
        val calls = AtomicInteger()
        composeRule.setContent {
            OzeroTheme {
                IpInfoCard(state = IpInfoState.Idle, onRefresh = { calls.incrementAndGet() })
            }
        }

        composeRule.onNodeWithTag(MainScreenTestTags.IP_CARD).performClick()
        composeRule.runOnIdle { assertEquals(1, calls.get()) }
    }

    @Test
    fun `country flags follow the shared country code rules`() {
        val state = mutableStateOf<IpInfoState>(
            IpInfoState.Loaded(IpInfo("203.0.113.7", null, "us", null, 1L)),
        )
        composeRule.setContent {
            OzeroTheme { IpInfoCard(state = state.value, onRefresh = {}) }
        }
        composeRule.onNodeWithText("🇺🇸").assertIsDisplayed()
        composeRule.runOnIdle {
            state.value = IpInfoState.Loaded(IpInfo("203.0.113.7", null, "U1", null, 2L))
        }
        composeRule.onNodeWithText("🏳").assertIsDisplayed()
        composeRule.runOnIdle {
            state.value = IpInfoState.Loaded(IpInfo("203.0.113.7", null, "USA", null, 3L))
        }
        composeRule.onAllNodesWithText("🏳").assertCountEquals(0)
    }

    @Test
    fun `shared status cards render peer and proxy and dispatch their actions`() {
        val refreshes = AtomicInteger()
        var copied = ""
        val visible = mutableStateOf(true)
        composeRule.setContent {
            OzeroTheme {
                Column {
                    HomeStatusCards(
                        killswitchText = null, stagnationText = null, degradedText = null, degradedHint = null,
                        ip = if (visible.value) {
                            HomeIpModel(
                                title = "IP", status = ExitNodeStatus.Value("203.0.113.7", null, null, null),
                                loadingText = "Loading", refreshText = "Refresh", unknownText = "Unknown",
                                peer = HomePeerValue("Peers", "3", MainScreenTestTags.URNETWORK_PEER_COUNT),
                                onRefresh = { refreshes.incrementAndGet() }, tagged = true,
                            )
                        } else {
                            null
                        },
                        proxy = if (visible.value) {
                            HomeProxyModel(
                                title = "Proxy", type = "SOCKS", host = "127.0.0.1", port = "1080",
                                copyLabel = "Copy", hint = "Local", copyValue = "127.0.0.1:1080",
                            )
                        } else {
                            null
                        },
                        onCopyProxy = { copied = it }, traffic = null,
                    )
                }
            }
        }
        composeRule.onNodeWithText("203.0.113.7").assertIsDisplayed()
        composeRule.onNodeWithTag(MainScreenTestTags.URNETWORK_PEER_COUNT, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag(MainScreenTestTags.IP_CARD).performClick()
        composeRule.onNodeWithText("Copy").performClick()
        composeRule.runOnIdle {
            assertEquals(1, refreshes.get())
            assertEquals("127.0.0.1:1080", copied)
            visible.value = false
        }
        composeRule.onAllNodesWithText("203.0.113.7").assertCountEquals(0)
        composeRule.onAllNodesWithText("Proxy").assertCountEquals(0)
    }

    @Test
    fun `traffic availability and periods update the rendered card`() {
        val available = mutableStateOf(false)
        composeRule.setContent {
            OzeroTheme {
                HomeTrafficCard(
                    model = HomeTrafficModel(
                        samples = emptyList(), sessionStartMs = 0L,
                        rxBps = 12.0, txBps = 34.0, rxBytes = 56L, txBytes = 78L,
                        totalsAvailable = available.value, speedAvailable = available.value,
                        labels = TrafficTimeframe.entries.associateWith { it.name },
                        formatSpeed = { "speed-$it" }, formatTotal = { "total-$it" },
                        formatUptime = { "uptime-$it" },
                    ),
                    compact = true,
                )
            }
        }
        composeRule.onNodeWithText("↓ —  ↑ —").assertIsDisplayed()
        composeRule.onAllNodesWithText("total-56", substring = true).assertCountEquals(0)
        composeRule.runOnIdle { available.value = true }
        composeRule.onNodeWithText("↓ speed-12.0  ↑ speed-34.0").assertIsDisplayed()
        composeRule.onNodeWithText("uptime-0").assertIsDisplayed()
        composeRule.onNodeWithText("total-56", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("total-78", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("M5").performClick()
        composeRule.onNodeWithText("M5").assertIsSelected()
    }

    @Test
    fun `traffic speed and totals availability change independently`() {
        val speedAvailable = mutableStateOf(false)
        val totalsAvailable = mutableStateOf(true)
        composeRule.setContent {
            OzeroTheme {
                HomeTrafficCard(
                    model = HomeTrafficModel(
                        samples = emptyList(), sessionStartMs = 0L,
                        rxBps = 12.0, txBps = 34.0, rxBytes = 56L, txBytes = 78L,
                        totalsAvailable = totalsAvailable.value, speedAvailable = speedAvailable.value,
                        labels = TrafficTimeframe.entries.associateWith { it.name },
                        formatSpeed = { "speed-$it" }, formatTotal = { "total-$it" },
                        formatUptime = { "uptime-$it" },
                    ),
                    compact = false,
                )
            }
        }
        composeRule.onNodeWithText("↓ —  ↑ —").assertIsDisplayed()
        composeRule.onNodeWithText("uptime-0").assertIsDisplayed()
        composeRule.onNodeWithText("total-56", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("M5").performClick().assertIsSelected()

        composeRule.runOnIdle {
            speedAvailable.value = true
            totalsAvailable.value = false
        }
        composeRule.onNodeWithText("↓ speed-12.0  ↑ speed-34.0").assertIsDisplayed()
        composeRule.onNodeWithText("uptime-0").assertDoesNotExist()
        composeRule.onNodeWithText("total-56", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("total-78", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("M5").assertIsSelected()
    }

    @Test
    fun `status badges require their corresponding values`() {
        val show = mutableStateOf(false)
        composeRule.setContent {
            OzeroTheme {
                HomeStatusCards(
                    killswitchText = if (show.value) "Blocked" else null,
                    stagnationText = if (show.value) "Stalled" else null,
                    degradedText = "Degraded", degradedHint = if (show.value) "Retrying" else null,
                    ip = null, proxy = null, onCopyProxy = {}, traffic = null,
                )
            }
        }
        composeRule.onNodeWithTag(MainScreenTestTags.KILLSWITCH_BADGE).assertDoesNotExist()
        composeRule.onNodeWithTag(MainScreenTestTags.STAGNATION_BADGE).assertDoesNotExist()
        composeRule.onNodeWithTag(MainScreenTestTags.HEALTH_DEGRADED_BADGE).assertDoesNotExist()
        composeRule.runOnIdle { show.value = true }
        composeRule.onNodeWithText("Blocked").assertIsDisplayed()
        composeRule.onNodeWithText("Stalled").assertIsDisplayed()
        composeRule.onNodeWithText("Degraded").assertIsDisplayed()
        composeRule.onNodeWithText("Retrying").assertIsDisplayed()
    }

    @Test
    fun `independent status warnings appear and clear without masking each other`() {
        val blocked = mutableStateOf(false)
        val stalled = mutableStateOf(false)
        val degraded = mutableStateOf(false)
        composeRule.setContent {
            OzeroTheme {
                HomeStatusCards(
                    killswitchText = if (blocked.value) "Blocked" else null,
                    stagnationText = if (stalled.value) "Stalled" else null,
                    degradedText = if (degraded.value) "Degraded" else null,
                    degradedHint = if (degraded.value) "Retrying" else null,
                    ip = null, proxy = null, onCopyProxy = {}, traffic = null,
                )
            }
        }
        composeRule.runOnIdle { blocked.value = true }
        composeRule.onNodeWithTag(MainScreenTestTags.KILLSWITCH_BADGE).assertIsDisplayed()
        composeRule.onNodeWithTag(MainScreenTestTags.STAGNATION_BADGE).assertDoesNotExist()
        composeRule.onNodeWithTag(MainScreenTestTags.HEALTH_DEGRADED_BADGE).assertDoesNotExist()

        composeRule.runOnIdle {
            stalled.value = true
            degraded.value = true
        }
        composeRule.onNodeWithText("Blocked").assertIsDisplayed()
        composeRule.onNodeWithText("Stalled").assertIsDisplayed()
        composeRule.onNodeWithText("Degraded").assertIsDisplayed()
        composeRule.onNodeWithText("Retrying").assertIsDisplayed()

        composeRule.runOnIdle { blocked.value = false }
        composeRule.onNodeWithTag(MainScreenTestTags.KILLSWITCH_BADGE).assertDoesNotExist()
        composeRule.onNodeWithText("Stalled").assertIsDisplayed()
        composeRule.onNodeWithText("Retrying").assertIsDisplayed()
        composeRule.runOnIdle { stalled.value = false }
        composeRule.onNodeWithTag(MainScreenTestTags.STAGNATION_BADGE).assertDoesNotExist()
        composeRule.onNodeWithText("Degraded").assertIsDisplayed()
        composeRule.runOnIdle { degraded.value = false }
        composeRule.onNodeWithTag(MainScreenTestTags.HEALTH_DEGRADED_BADGE).assertDoesNotExist()
    }

    private data class Case(
        val state: IpInfoState,
        val primary: String,
        val location: String?,
    )

    private data class PeerCase(
        val count: Int?,
        val searchSeconds: Int?,
        val expected: String?,
    )
}
