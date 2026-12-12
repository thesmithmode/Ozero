package ru.ozero.app.ui.components

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PowerDiscComposeMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `production disc renders accessible clickable states across diameter edges`() {
        var case by mutableStateOf(discCases().first())
        val clicks = AtomicInteger()
        val clickedState = AtomicReference<PowerDiscState?>()
        val density = AtomicReference(1f)
        composeRule.setContent {
            density.set(LocalDensity.current.density)
            OzeroTheme {
                PowerDisc(
                    state = case.state,
                    onClick = {
                        clicks.incrementAndGet()
                        clickedState.set(case.state)
                    },
                    contentDescription = case.description,
                    modifier = Modifier.testTag(OUTER_TAG),
                    diameterDp = case.diameterDp,
                )
            }
        }

        discCases().forEach { scenario ->
            composeRule.runOnIdle {
                case = scenario
                clicks.set(0)
                clickedState.set(null)
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag(OUTER_TAG).assertIsDisplayed()
            val disc = composeRule.onNodeWithTag(POWER_DISC_TEST_TAG)
                .assertContentDescriptionEquals(scenario.description)
            if (scenario.diameterDp >= MIN_CLICKABLE_DIAMETER_DP) disc.assertIsDisplayed()

            val actualWidth = composeRule.onNodeWithTag(OUTER_TAG)
                .fetchSemanticsNode()
                .boundsInRoot
                .width
            assertTrue(
                abs(actualWidth - scenario.diameterDp * density.get()) < 1f,
                "${scenario.name}: requested ${scenario.diameterDp}dp, rendered ${actualWidth / density.get()}dp",
            )

            if (scenario.diameterDp >= MIN_CLICKABLE_DIAMETER_DP) {
                disc.performClick()
                assertEquals(1, clicks.get(), scenario.name)
                assertEquals(scenario.state, clickedState.get(), scenario.name)
            } else {
                assertEquals(0, clicks.get(), "tiny disc has no inset clickable surface: ${scenario.name}")
            }
        }
    }

    @Test
    fun `state and label can change in place without losing the click callback`() {
        var state by mutableStateOf(PowerDiscState.Off)
        var description by mutableStateOf("Connect")
        val clickedStates = mutableListOf<PowerDiscState>()
        composeRule.setContent {
            OzeroTheme {
                PowerDisc(
                    state = state,
                    onClick = { clickedStates += state },
                    contentDescription = description,
                    modifier = Modifier.testTag(OUTER_TAG),
                    diameterDp = 96,
                )
            }
        }

        val transitions = listOf(
            PowerDiscState.Off to "Connect",
            PowerDiscState.Connecting to "Connecting",
            PowerDiscState.Switching to "Switching connection",
            PowerDiscState.Connected to "Disconnect",
            PowerDiscState.Off to "Reconnect",
        )
        transitions.forEach { (nextState, nextDescription) ->
            composeRule.runOnIdle {
                state = nextState
                description = nextDescription
            }
            composeRule.onNodeWithTag(POWER_DISC_TEST_TAG)
                .assertContentDescriptionEquals(nextDescription)
                .performClick()
            assertEquals(nextState, clickedStates.last())
        }

        assertEquals(transitions.map { it.first }, clickedStates)
    }

    data class DiscCase(
        val name: String,
        val state: PowerDiscState,
        val description: String,
        val diameterDp: Int,
    )

    companion object {
        private const val OUTER_TAG = "power_disc_matrix_outer"
        private const val MIN_CLICKABLE_DIAMETER_DP = 64

        private fun discCases(): List<DiscCase> {
            val diameters = listOf(1, 43, 64, 256, 512)
            val descriptions = listOf("", "Connect", "Подключение VPN", "Switching securely")
            return PowerDiscState.values().flatMapIndexed { stateIndex, state ->
                diameters.mapIndexed { sizeIndex, diameter ->
                    val description = descriptions[(stateIndex + sizeIndex) % descriptions.size]
                    DiscCase(
                        name = "${state.name} at ${diameter}dp with description '${description.take(18)}'",
                        state = state,
                        description = description,
                        diameterDp = diameter,
                    )
                }
            }
        }
    }
}
