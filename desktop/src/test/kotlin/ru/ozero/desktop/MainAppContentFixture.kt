package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalTestApi::class)
internal abstract class MainAppContentFixture : MainOrchestrationFixture() {
    protected fun content(
        destination: SettingsDestination? = null,
        configure: DesktopAppState.() -> Unit = {},
        scenario: ComposeUiTest.(DesktopAppState) -> Unit,
    ) {
        DesktopAppTestFixture(home).use { fixture ->
            destination?.let(fixture.navigationState::openHomeDestination)
            val state = fixture.contentState().apply(configure)
            val lazyState = if (destination == SettingsDestination.GfVpn) {
                state.gfVpnSettingsScrollState
            } else {
                state.singboxSettingsScrollState
            }
            withLazyState(lazyState) {
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    setContent {
                        state.coroutineScope = rememberCoroutineScope()
                        Box(Modifier.size(460.dp, 800.dp)) { state.DesktopAppContent() }
                    }
                    settle()
                    scenario(state)
                }
            }
        }
    }
}
