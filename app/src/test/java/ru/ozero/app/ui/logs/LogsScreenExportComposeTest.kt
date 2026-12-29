package ru.ozero.app.ui.logs

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.FileProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import ru.ozero.app.R
import ru.ozero.app.logging.LogBuffer
import ru.ozero.app.logging.LogFileStore
import ru.ozero.app.logging.LogLevel
import ru.ozero.app.logging.LogcatReader
import ru.ozero.app.logging.UnifiedLogger
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h960dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LogsScreenExportComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val buffer = LogBuffer()
    private val reader = LogcatReader(buffer)
    private lateinit var model: LogsViewModel
    private var backs = 0
    private val clipboard get() = checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
    private val app get() = compose.activity.application

    private fun initializeFileProvider() {
        val authority = app.packageName + ".fileprovider"
        val info = checkNotNull(app.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA))
        assertFalse(info.exported)
        assertTrue(info.grantUriPermissions)
        FileProvider().attachInfo(app, info)
    }

    private fun render(levels: List<LogLevel> = LogLevel.entries): StateRestorationTester {
        LogFileStore.resetForTest()
        checkNotNull(LogFileStore.init(app))
        UnifiedLogger.clear()
        levels.forEach { level ->
            val tag = if (level == LogLevel.ERROR) "Transport" else "Session"
            UnifiedLogger.log(level.name, tag, "event-" + level.name)
        }
        compose.runOnUiThread {
            model = LogsViewModel(buffer, reader).also { it.ioContext = Dispatchers.Main.immediate }
        }
        val tester = StateRestorationTester(compose)
        tester.setContent {
            OzeroTheme { LogsScreen(onBack = { backs++ }, viewModel = model) }
        }
        compose.waitForIdle()
        assertEquals(levels.size, model.uiState.value.entries.size)
        return tester
    }

    @After
    fun release() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        reader.shutdown()
        LogFileStore.resetForTest()
    }

    private fun click(tag: String) {
        compose.onNodeWithTag(tag).assertIsDisplayed().assertHasClickAction().performClick()
        compose.waitForIdle()
    }

    private fun pick(tag: String, level: LogLevel) {
        click(tag)
        compose.onNode(hasText(level.name) and hasAnyAncestor(isPopup())).performClick()
        compose.onNode(isPopup()).assertDoesNotExist()
    }

    private fun advance(seconds: Long) {
        compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds)) }
        compose.waitForIdle()
    }

    @Test
    fun routeOnlyEventsReachCopyAndShareAndClearRemovesThem() {
        LogFileStore.resetForTest()
        checkNotNull(LogFileStore.init(app))
        UnifiedLogger.clear()
        compose.runOnUiThread {
            model = LogsViewModel(buffer, reader).also { it.ioContext = Dispatchers.Main.immediate }
        }
        val routes = mutableStateOf(listOf(RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 0)))
        compose.setContent {
            CompositionLocalProvider(LocalRouteEventOverride provides (routes to { routes.value = emptyList() })) {
                OzeroTheme { LogsScreen(onBack = {}, viewModel = model) }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("#1 TCP DIRECT").assertIsDisplayed()
        pick(LogsScreenTestTags.COPY_MENU, LogLevel.INFO)
        assertTrue(checkNotNull(clipboard.primaryClip).getItemAt(0).text.toString().contains("#1 TCP DIRECT"))
        pick(LogsScreenTestTags.EXPORT_FOOTER, LogLevel.INFO)
        assertTrue(app.filesDir.resolve("logs/ozero_info.log").readText().contains("#1 TCP DIRECT"))
        click(LogsScreenTestTags.CLEAR_TOP)
        compose.onNodeWithText("#1 TCP DIRECT").assertDoesNotExist()
        clipboard.setPrimaryClip(ClipData.newPlainText("previous", "note"))
        pick(LogsScreenTestTags.COPY_MENU, LogLevel.INFO)
        assertEquals("note", checkNotNull(clipboard.primaryClip).getItemAt(0).text)
    }

    @Test
    fun clipboardContainsOnlyRequestedSeverityAndMarksAllExportsSensitive() {
        render()
        LogLevel.entries.forEach { threshold ->
            pick(LogsScreenTestTags.COPY_MENU, threshold)
            val clip = checkNotNull(clipboard.primaryClip)
            assertEquals("ozero.log", clip.description.label)
            assertTrue(checkNotNull(clip.description.extras).getBoolean("android.content.extra.IS_SENSITIVE"))
            val copied = clip.getItemAt(0).text.toString()
            for (level in LogLevel.entries) {
                assertEquals(level.severity >= threshold.severity, copied.contains("event-" + level.name))
            }
            val message = app.getString(R.string.logs_copy_done_private_toast_fmt, copied.length)
            assertEquals(message, ShadowToast.getTextOfLatestToast())
        }
    }

    @Test
    fun expiryClearsOnlyAnUnmodifiedExportAndNeverAnUnrelatedClipboardEntry() {
        render()
        pick(LogsScreenTestTags.COPY_MENU, LogLevel.TRACE)
        advance(61)
        assertFalse(clipboard.hasPrimaryClip())
        pick(LogsScreenTestTags.COPY_MENU, LogLevel.ERROR)
        clipboard.setPrimaryClip(ClipData.newPlainText("ozero.log", "different note"))
        advance(61)
        assertEquals("different note", checkNotNull(clipboard.primaryClip).getItemAt(0).text)
        copyToClipboard(compose.activity, "diagnostic", "password=example-value")
        assertEquals("password=<redacted-token>", checkNotNull(clipboard.primaryClip).getItemAt(0).text)
        clipboard.setPrimaryClip(ClipData.newPlainText("personal", "password=<redacted-token>"))
        advance(61)
        assertEquals("personal", checkNotNull(clipboard.primaryClip).description.label)
    }

    @Test
    fun emptyExportLeavesClipboardAndActivityStackUntouched() {
        render(listOf(LogLevel.DEBUG))
        clipboard.setPrimaryClip(ClipData.newPlainText("previous", "note"))
        pick(LogsScreenTestTags.COPY_MENU, LogLevel.WARN)
        assertEquals("note", checkNotNull(clipboard.primaryClip).getItemAt(0).text)
        assertEquals(app.getString(R.string.logs_copy_empty_toast), ShadowToast.getTextOfLatestToast())
        pick(LogsScreenTestTags.EXPORT_FOOTER, LogLevel.ERROR)
        assertNull(shadowOf(app).nextStartedActivity)
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        compose.onNodeWithText("event-DEBUG").assertIsDisplayed()
    }

    @Test
    fun manifestFileProviderAllowsLogsButRejectsOtherInternalFiles() {
        initializeFileProvider()
        val authority = app.packageName + ".fileprovider"
        val uri = FileProvider.getUriForFile(app, authority, app.filesDir.resolve("logs/ozero_warn.log"))
        assertEquals(listOf("logs_internal", "ozero_warn.log"), uri.pathSegments)
        assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(app, authority, app.filesDir.resolve("outside.log"))
        }
    }

    @Test
    fun shareUsesReadOnlyContentUriForTheChosenSeverity() {
        initializeFileProvider()
        render()
        compose.onNodeWithTag(LogsScreenTestTags.SHARE_MENU)
            .assertContentDescriptionEquals(app.getString(R.string.logs_share_cd))
        pick(LogsScreenTestTags.SHARE_MENU, LogLevel.WARN)
        var launched: Intent? = null
        compose.waitUntil(timeoutMillis = 5_000) {
            launched = shadowOf(compose.activity).nextStartedActivity ?: shadowOf(app).nextStartedActivity
            launched != null
        }
        val chooser = checkNotNull(launched)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, send.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val stream = checkNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals("content", stream.scheme)
        assertEquals(app.packageName + ".fileprovider", stream.authority)
        val export = app.filesDir.resolve("logs/ozero_warn.log")
        assertEquals(export.name, stream.lastPathSegment)
        val lines = export.readLines().filter(String::isNotBlank)
        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith("event-WARN"))
        assertTrue(lines[1].endsWith("event-ERROR"))
    }

    @Test
    fun emptyIntersectionSurvivesRestorationAndRecoversWhenNewMatchingEventsArrive() {
        val tester = render()
        click(LogsScreenTestTags.filterChip("Session"))
        click(LogsScreenTestTags.filterChip("ERROR"))
        compose.onNodeWithText(app.getString(R.string.logs_empty)).assertIsDisplayed()
        tester.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(app.getString(R.string.logs_footer_fmt, 0, 5)).assertIsDisplayed()
        UnifiedLogger.log("ERROR", "Session", "retry failed")
        advance(1)
        compose.onNodeWithText("retry failed").assertIsDisplayed()
        compose.onNodeWithText("event-ERROR").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.logs_footer_fmt, 1, 6)).assertIsDisplayed()
        click(LogsScreenTestTags.filterChip("Transport"))
        compose.onNodeWithText("event-ERROR").assertIsDisplayed()
        compose.onNodeWithText("retry failed").assertDoesNotExist()
    }

    @Test
    fun backNavigationAndClearButtonsDispatchDistinctActions() {
        render()
        compose.onNodeWithTag(LogsScreenTestTags.BACK)
            .assertContentDescriptionEquals(app.getString(R.string.logs_back_cd))
        click(LogsScreenTestTags.BACK)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(2, backs)
        compose.onNodeWithTag(LogsScreenTestTags.CLEAR_TOP)
            .assertContentDescriptionEquals(app.getString(R.string.logs_clear_cd))
        for (tag in listOf(LogsScreenTestTags.CLEAR_TOP, LogsScreenTestTags.CLEAR_FOOTER)) {
            click(tag)
            assertEquals(0L, UnifiedLogger.fileSize())
            advance(1)
            compose.onNodeWithText(app.getString(R.string.logs_empty)).assertIsDisplayed()
            UnifiedLogger.log("INFO", "Session", "recovered")
            advance(1)
            compose.onNodeWithText("recovered").assertIsDisplayed()
        }
        assertEquals(2, backs)
    }
}
