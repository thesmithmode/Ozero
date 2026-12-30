package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainOfflinePreflightFixtureTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `root keeps isolated preflight dependencies after recomposition`(useDefaultRoot: Boolean) {
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                var width by mutableStateOf(460.dp)
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content(useDefaultRoot = useDefaultRoot, viewport = Modifier.size(width, 800.dp))
                }
                settle()
                val state = runOnIdle { data.rememberedAppState() }
                assertSame(fixture.preflight.routes, state.takeoverRouteSnapshot)
                assertSame(fixture.preflight.handover, state.karingHandover)
                runOnIdle { width = 480.dp }
                settle()
                assertSame(state, runOnIdle { data.rememberedAppState() })
                assertSame(fixture.preflight.routes, state.takeoverRouteSnapshot)
                assertSame(fixture.preflight.handover, state.karingHandover)
            }
        }
    }
}
