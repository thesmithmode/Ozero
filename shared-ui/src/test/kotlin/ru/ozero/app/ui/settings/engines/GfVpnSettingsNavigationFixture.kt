package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp

internal class GfVpnSettingsNavigationFixture(private val dedicatedPage: Boolean) {
    private var advanced by mutableStateOf(false)

    @Composable
    fun Content() {
        MaterialTheme {
            Box(Modifier.size(400.dp, 720.dp)) {
                val listState = rememberLazyListState()
                val page: (@Composable () -> Unit)? = if (dedicatedPage) {
                    { DedicatedPage() }
                } else {
                    null
                }
                GfVpnSettingsContent(
                    advanced = advanced,
                    listState = listState.takeUnless { dedicatedPage },
                    header = {
                        if (!dedicatedPage) {
                            item {
                                Text("Settings header", Modifier.testTag("fixture_gfvpn_header"))
                            }
                        }
                    },
                    main = {
                        item { Text("Current mode", Modifier.testTag("fixture_gfvpn_main")) }
                        item {
                            TextButton(onClick = {
                                advanced = true
                            }, modifier = Modifier.testTag("fixture_gfvpn_open")) {
                                Text("Advanced settings")
                            }
                        }
                    },
                    advancedContent = { advancedItems() },
                    advancedPage = page,
                )
            }
        }
    }

    private fun LazyListScope.advancedItems() {
        item { Text("Advanced options", Modifier.testTag("fixture_gfvpn_advanced")) }
        item {
            TextButton(onClick = { advanced = false }, modifier = Modifier.testTag("fixture_gfvpn_close")) {
                Text("Back")
            }
        }
    }

    @Composable
    private fun DedicatedPage() {
        Column {
            Text("Advanced options", Modifier.testTag("fixture_gfvpn_advanced"))
            TextButton(onClick = { advanced = false }, modifier = Modifier.testTag("fixture_gfvpn_close")) {
                Text("Back")
            }
        }
    }
}

internal fun SemanticsNodeInteractionsProvider.checkGfVpnSettingsNavigation(dedicatedPage: Boolean) {
    onNodeWithTag("fixture_gfvpn_main").assertIsDisplayed()
    onNodeWithTag("fixture_gfvpn_advanced").assertDoesNotExist()
    onNodeWithTag("fixture_gfvpn_open").performClick()

    onNodeWithTag("fixture_gfvpn_advanced").assertIsDisplayed()
    onNodeWithTag("fixture_gfvpn_main").assertDoesNotExist()
    onNodeWithTag("fixture_gfvpn_open").assertDoesNotExist()
    if (dedicatedPage) {
        onNodeWithTag("fixture_gfvpn_header").assertDoesNotExist()
    } else {
        onNodeWithTag("fixture_gfvpn_header").assertIsDisplayed()
    }
    onNodeWithTag("fixture_gfvpn_close").performClick()
    onNodeWithTag("fixture_gfvpn_advanced").assertDoesNotExist()
    onNodeWithTag("fixture_gfvpn_main").assertIsDisplayed()
}
