package ru.ozero.app.ui.settings.engines

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.fakes.RoboCursor
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.ImportedWarpConfig
import ru.ozero.enginewarp.RegisteredWarpConfig
import ru.ozero.enginewarp.WarpAutoConfig
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpFileImporter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpImportReceiptComposeTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val resolver get() = shadowOf(app.contentResolver)
    private var pendingRequest: Int? = null
    private var pickerFailure: RuntimeException? = null
    private lateinit var request: Intent

    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                pickerFailure?.let { throw it }
                check(pendingRequest == null)
                pendingRequest = requestCode
                request = contract.createIntent(app, input)
            }
        }
    }

    private fun respond(uri: Uri?) {
        compose.runOnIdle {
            val code = checkNotNull(pendingRequest)
            pendingRequest = null
            val result = if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
            assertTrue(picker.activityResultRegistry.dispatchResult(code, result, Intent().setData(uri)))
        }
        compose.waitForIdle()
    }

    private fun chooseWarp(uri: Uri?, configured: Boolean = false) {
        val tag = if (configured) "warp_import_button" else "warp_import_button_empty"
        compose.onNodeWithTag(tag).performClick()
        compose.waitForIdle()
        assertEquals(Intent.ACTION_GET_CONTENT, request.action)
        assertEquals("*/*", request.type)
        respond(uri)
    }

    private fun document(name: String): Uri = Uri.parse("content://ozero.fixture/import/$name")

    private fun displayName(uri: Uri, name: String?): RoboCursor {
        val cursor = RoboCursor()
        cursor.setResults(if (name == null) emptyArray() else arrayOf(arrayOf<Any>(name)))
        resolver.setCursor(uri, cursor)
        return cursor
    }

    @Test
    fun warpImportFinishingInEditorShowsItsNewReceiptOnceOnBack() {
        val primary = WarpConfigSlot(
            id = "primary", name = "Primary", isActive = true,
            config = WarpConfig(
                privateKey = "fixture-private", peerPublicKey = "fixture-peer", peerEndpoint = "primary.example:443",
                interfaceAddressV4 = "192.0.2.1/32", interfaceAddressV6 = "2001:db8::1/128",
            ),
        )
        val content = "local profile fixture".toByteArray()
        val fixture = WarpImportReceiptFixture(primary, content)
        val model = compose.runOnUiThread { fixture.createModel() }
        val uri = document("fresh.conf")
        val metadata = displayName(uri, "Fresh.conf")
        val stream = TrackedInput(content)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        resolver.registerInputStreamSupplier(uri) {
            entered.countDown()
            check(release.await(20, TimeUnit.SECONDS)) { "Local document read was not released" }
            stream
        }
        try {
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                    OzeroTheme { WarpEngineSettingsScreen(onBack = {}, viewModel = model) }
                }
            }
            compose.waitUntil(10_000L) { model.uiState.value.slots.any { it.id == primary.id } }
            compose.onNodeWithTag("warp_import_success").assertDoesNotExist()
            rejectUnavailablePickers(model, primary)
            chooseWarp(uri, configured = true)
            awaitWarpFeedbackRead(model, metadata, entered)
            openWarpFeedbackEditor(primary.name)
            compose.onNodeWithTag("warp_edit_name").assertIsDisplayed()
            assertEquals(primary.id, model.uiState.value.editDraft?.slotId)
            assertEquals(0, model.uiState.value.importSuccessCount)

            release.countDown()
            awaitWarpFeedbackCommit(model, fixture, stream)
            assertEquals(primary.id, model.uiState.value.editDraft?.slotId)
            assertEquals("imported", model.uiState.value.activeSlotId)
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithTag("warp_edit_name").assertIsDisplayed()
            assertTrue(stream.closed && metadata.getCloseWasCalled())
            compose.mainClock.autoAdvance = false
            compose.advanceWarpFeedback(2_300)
            compose.onNodeWithTag("warp_edit_name").assertIsDisplayed()
            compose.onNodeWithTag("warp_import_success").assertDoesNotExist()

            compose.onNodeWithTag("warp_edit_back").performClick()
            compose.advanceWarpFeedback(650)
            compose.onNodeWithTag("warp_import_success").assertIsDisplayed()
            compose.onNodeWithText("Fresh.conf").assertIsDisplayed()
            compose.advanceWarpFeedback(1_600)
            compose.onNodeWithTag("warp_import_success").assertDoesNotExist()
            openWarpFeedbackEditor("Fresh.conf")
            compose.advanceWarpFeedback(80)
            compose.onNodeWithTag("warp_edit_name").assertIsDisplayed()
            compose.onNodeWithTag("warp_edit_back").performClick()
            compose.advanceWarpFeedback(650)
            compose.onNodeWithTag("warp_import_success").assertDoesNotExist()
            assertEquals(1, model.uiState.value.importSuccessCount)
        } finally {
            release.countDown()
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { model.viewModelScope.cancel() }
        }
    }

    private fun rejectUnavailablePickers(model: WarpEngineSettingsViewModel, primary: WarpConfigSlot) {
        for (failure in listOf(ActivityNotFoundException(), SecurityException("private provider detail"))) {
            compose.runOnIdle { pickerFailure = failure }
            compose.onNodeWithTag("warp_import_button").performClick()
            compose.onNodeWithText(app.getString(R.string.warp_import_error)).assertIsDisplayed()
            compose.onNodeWithText("private provider detail").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(null, pendingRequest)
                assertEquals(listOf(primary), model.uiState.value.slots)
                assertEquals(0, model.uiState.value.importSuccessCount)
            }
        }
        compose.runOnIdle { pickerFailure = null }
    }

    private fun awaitWarpFeedbackRead(
        model: WarpEngineSettingsViewModel,
        metadata: RoboCursor,
        entered: CountDownLatch,
    ) {
        try {
            awaitWarpMainDelivery(model) { entered.count == 0L }
        } catch (timeout: ComposeTimeoutException) {
            assertTrue("Document metadata cursor closed before opening the stream", metadata.getCloseWasCalled())
            throw timeout
        }
        assertTrue(metadata.getCloseWasCalled())
    }

    private fun awaitWarpMainDelivery(
        model: WarpEngineSettingsViewModel,
        condition: () -> Boolean,
    ) {
        compose.waitUntil(10_000L) {
            // The real IO completion posts to Android Main; advancing Compose frames alone need not deliver it.
            compose.runOnUiThread { shadowOf(Looper.getMainLooper()).idle() }
            val state = model.uiState.value
            assertEquals("WARP document import error", null, state.errorMessage)
            assertEquals("WARP document validation error", null, state.errorMessageRes)
            condition()
        }
    }

    private fun awaitWarpFeedbackCommit(
        model: WarpEngineSettingsViewModel,
        fixture: WarpImportReceiptFixture,
        stream: TrackedInput,
    ) {
        try {
            awaitWarpMainDelivery(model) {
                val state = model.uiState.value
                state.importSuccessCount == 1 && state.slots.size == 2
            }
        } catch (timeout: ComposeTimeoutException) {
            assertTrue("Document stream closed", stream.closed)
            fixture.assertCommitted()
            throw timeout
        }
        fixture.assertCommitted()
        compose.waitForIdle()
    }

    private fun openWarpFeedbackEditor(name: String) {
        compose.onNode(
            hasAnyAncestor(hasText(name)) and hasClickAction() and
                hasContentDescription(app.getString(R.string.warp_edit_title)),
        ).performClick()
    }

    private class TrackedInput(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        @Volatile
        var closed = false
        override fun close() {
            closed = true
            super.close()
        }
    }
}

private class WarpImportReceiptFixture(
    private val primary: WarpConfigSlot,
    private val expectedContent: ByteArray,
) : WarpConfigSlotStore {
    private val rows = MutableStateFlow(listOf(primary))
    private val imports = AtomicInteger()
    private val adds = AtomicInteger()
    private val activations = AtomicInteger()

    fun createModel(): WarpEngineSettingsViewModel {
        val importer = object : WarpFileImporter {
            override fun import(stream: InputStream): Result<ImportedWarpConfig> {
                assertArrayEquals(expectedContent, stream.readBytes())
                imports.incrementAndGet()
                return Result.success(
                    ImportedWarpConfig(primary.config.copy(peerEndpoint = "fresh.example:443"), "local fixture"),
                )
            }
        }
        val auto = object : WarpAutoConfig {
            override suspend fun register(onProgress: ((String) -> Unit)?): Result<RegisteredWarpConfig> =
                error("Unexpected registration")
        }
        return WarpEngineSettingsViewModel(this, auto, importer)
    }

    override fun slots() = rows
    override fun activeSlot() = rows.map { list -> list.firstOrNull { it.isActive } }
    override fun activeConfig() = activeSlot().map { it?.config }

    override suspend fun addSlot(
        name: String,
        config: WarpConfig,
        rawIni: String?,
        endpointList: List<String>,
    ): String {
        check(adds.get() == 0) { "Unexpected repeated profile import" }
        rows.value = rows.value + WarpConfigSlot(
            id = "imported", name = name, config = config, rawIniOverride = rawIni, endpointList = endpointList,
        )
        adds.incrementAndGet()
        return "imported"
    }

    override suspend fun setActive(id: String) {
        check(id == "imported") { "Unexpected profile selection" }
        rows.value = rows.value.map { it.copy(isActive = it.id == id) }
        activations.incrementAndGet()
    }

    fun assertCommitted() {
        assertEquals("Local importer completed", 1, imports.get())
        assertEquals("Profile store completed insert", 1, adds.get())
        assertEquals("Profile store completed activation", 1, activations.get())
        assertEquals("Fresh.conf", rows.value.single { it.id == "imported" }.name)
        assertEquals("imported", rows.value.single { it.isActive }.id)
    }

    override suspend fun rename(id: String, name: String): Unit = error("Unexpected rename")
    override suspend fun updateSlot(
        id: String, name: String, config: WarpConfig, rawIni: String?, endpointList: List<String>,
    ): Unit = error("Unexpected editor write")
    override suspend fun delete(id: String): Unit = error("Unexpected delete")
    override suspend fun clear(): Unit = error("Unexpected clear")
    override suspend fun replaceAll(slots: List<WarpConfigSlot>): Unit = error("Unexpected replace")
}

internal fun androidx.compose.ui.test.junit4.ComposeContentTestRule.advanceWarpFeedback(ms: Long) {
    val end = mainClock.currentTime + ms
    while (mainClock.currentTime < end) {
        mainClock.advanceTimeByFrame()
        waitForIdle()
    }
}
