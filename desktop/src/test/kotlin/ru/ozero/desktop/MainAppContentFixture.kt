package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.job

@OptIn(ExperimentalTestApi::class)
internal abstract class MainAppContentFixture : MainOrchestrationFixture() {
    protected fun content(
        destination: SettingsDestination? = null,
        width: Dp = 460.dp,
        configure: DesktopAppState.() -> Unit = {},
        surfaceSize: IntSize? = null,
        autoAdvance: Boolean = false,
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
            var scopeReady = false
            try {
                withLazyState(lazyState) {
                    val runScenario: ComposeUiTest.() -> Unit = {
                        mainClock.autoAdvance = autoAdvance
                        setContent {
                            state.coroutineScope = rememberCoroutineScope()
                            scopeReady = true
                            Box(Modifier.size(width, 800.dp).testTag("app_content_viewport")) {
                                state.DesktopAppContent()
                            }
                        }
                        if (autoAdvance) waitForIdle() else settle()
                        scenario(state)
                    }
                    if (surfaceSize == null) {
                        runComposeUiTest(block = runScenario)
                    } else {
                        runDesktopComposeUiTest(
                            width = surfaceSize.width, height = surfaceSize.height, block = runScenario,
                        )
                    }
                }
            } finally {
                if (scopeReady) retireDesktopAppTestScope(state.coroutineScope.coroutineContext.job)
            }
        }
    }
}
