package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.ui.servers.ServersTestTags
import ru.ozero.app.ui.servers.checkEmptyServersText
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class ServersComparisonScreenshotTest {
    @TempDir lateinit var directory: Path

    @Test
    fun emptyAt360Dp() = runComposeUiTest {
        val store = DesktopServersStore(directory.resolve("servers.json"))
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("servers_comparison_viewport")) {
                    DesktopServers(onBack = {}, store = store)
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(ServersTestTags.EMPTY).fetchSemanticsNodes().isNotEmpty() }
        val viewport = onNodeWithTag("servers_comparison_viewport").assertIsDisplayed()
        val text = onNodeWithText("Нет серверов. Импортируйте подписку.", useUnmergedTree = true)
            .assertIsDisplayed()
        saveComparisonScreenshot(viewport, "servers-empty-360.png")
        checkEmptyServersText(viewport, text)
    }

    @Test
    fun selectionSaveAndClearAt360Dp() = runComposeUiTest {
        val file = directory.resolve("servers.json")
        Files.writeString(
            file,
            """
            {"servers":[
              {"id":"a","country":"A","role":"entry","protocol":"vless","uri":"uri-a","port":1,"priority":10,"isAlive":true,"lastCheckedAt":0,"pairId":null},
              {"id":"b","country":"B","role":"exit","protocol":"vless","uri":"uri-b","port":2,"priority":10,"isAlive":true,"lastCheckedAt":0,"pairId":null}
            ]}
            """.trimIndent(),
        )
        DesktopPrivateFiles.secureOwnedFile(file)
        val store = DesktopServersStore(file)
        var backs = 0
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("servers_comparison_viewport")) {
                    DesktopServers(onBack = { backs++ }, store = store)
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(ServersTestTags.SAVE).fetchSemanticsNodes().isNotEmpty() }
        val viewport = onNodeWithTag("servers_comparison_viewport").assertIsDisplayed()
        onNodeWithTag(ServersTestTags.SAVE).assertIsNotEnabled()
        onNodeWithTag(ServersTestTags.ENTRY_DROPDOWN).performClick()
        onNodeWithTag(ServersTestTags.ENTRY_OPTION_PREFIX + "a").performClick()
        onNodeWithTag(ServersTestTags.EXIT_DROPDOWN).performClick()
        onNodeWithTag(ServersTestTags.EXIT_OPTION_PREFIX + "a").performClick()
        onNodeWithTag(ServersTestTags.SAVE).assertIsNotEnabled()
        onNodeWithTag(ServersTestTags.EXIT_DROPDOWN).performClick()
        onNodeWithTag(ServersTestTags.EXIT_OPTION_PREFIX + "b").performClick()
        onNodeWithText("A/vless → B/vless").assertIsDisplayed()
        onNodeWithTag(ServersTestTags.SAVE).assertIsEnabled()
        saveComparisonScreenshot(viewport, "servers-selected-360.png")
        onNodeWithTag(ServersTestTags.SAVE).performClick()
        waitUntil(timeoutMillis = 5_000) { DesktopServersStore(file).load().first { it.id == "a" }.pairId == "b" }
        assertEquals("b", DesktopServersStore(file).load().first { it.id == "a" }.pairId)
        onNodeWithTag(ServersTestTags.CLEAR).performClick()
        waitUntil(timeoutMillis = 5_000) { DesktopServersStore(file).load().first { it.id == "a" }.pairId == null }
        assertEquals(null, DesktopServersStore(file).load().first { it.id == "a" }.pairId)
        onNodeWithTag(ServersTestTags.BACK).performClick()
        assertEquals(1, backs)
    }

    @Test
    fun corruptStoreKeepsBackAvailable() = runComposeUiTest {
        val file = directory.resolve("servers.json")
        Files.writeString(file, "{invalid")
        DesktopPrivateFiles.secureOwnedFile(file)
        var backs = 0
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                DesktopServers(onBack = { backs++ }, store = DesktopServersStore(file))
            }
        }
        onNodeWithTag(ServersTestTags.LOADING).assertIsDisplayed()
        onNodeWithTag(ServersTestTags.BACK).performClick()
        assertEquals(1, backs)
        assertEquals("{invalid", Files.readString(file))
    }
}
