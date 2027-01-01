package ru.ozero.app.ui.settings.engines

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.util.InputTooLargeException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxImportRecoveryTest {
    @get:Rule
    val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private var requestCode: Int? = null
    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                this@SingboxImportRecoveryTest.requestCode = requestCode
            }
        }
    }

    @Test
    fun interruptedReadClosesDocumentWithoutImportingPartialDataAndAllowsRetry() {
        val model = model()
        val uri = Uri.parse("content://ozero.fixture/read-retry")
        val resolver = shadowOf(app.contentResolver)
        val closed = AtomicBoolean()
        resolver.registerInputStreamSupplier(uri) {
            object : InputStream() {
                private val partial = "incomplete".byteInputStream()

                override fun read(): Int {
                    val next = partial.read()
                    if (next == -1) throw IOException("transfer interrupted")
                    return next
                }

                override fun close() {
                    closed.set(true)
                }
            }
        }
        show(model)
        choose(uri)
        dismissError()
        assertTrue(closed.get())
        coVerify(exactly = 0) { model.onImportFromFile(any(), any(), any()) }

        val calls = AtomicInteger()
        coEvery { model.onImportFromFile(any(), any(), any()) } answers {
            calls.incrementAndGet()
            Unit
        }
        resolver.registerInputStreamSupplier(uri) { "recovered".byteInputStream() }
        choose(uri)
        compose.waitUntil { calls.get() == 1 }
        coVerify(exactly = 1) { model.onImportFromFile("recovered", "read-retry", any()) }
    }

    @Test
    fun failedFileSaveShowsErrorAndAllowsRetry() {
        val model = model()
        val uri = Uri.parse("content://ozero.fixture/save-retry")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { "profile".byteInputStream() }
        val calls = AtomicInteger()
        coEvery { model.onImportFromFile(any(), any(), any()) } answers {
            if (calls.incrementAndGet() == 1) throw SQLiteException("save failed")
            Unit
        }
        show(model)
        choose(uri)
        dismissError()
        choose(uri)
        compose.waitUntil { calls.get() == 2 }
        coVerify(exactly = 2) { model.onImportFromFile("profile", "save-retry", any()) }
        compose.onNodeWithText(app.getString(R.string.singbox_file_import_failed)).assertDoesNotExist()
    }

    @Test
    fun replacingDocumentIgnoresPermissionLossInPreviousProvider() {
        replaceDuringRead(SecurityException("grant expired"))
    }

    @Test
    fun replacingDocumentIgnoresLateSizeLimitFromPreviousProvider() {
        replaceDuringRead(InputTooLargeException(1024))
    }

    @Test
    fun replacingDocumentIgnoresDatabaseFailureFromPreviousProvider() {
        replaceDuringRead(SQLiteException("provider closed"))
    }

    private fun replaceDuringRead(lateFailure: Exception) {
        val model = model()
        val previous = Uri.parse("content://ozero.fixture/previous")
        val replacement = Uri.parse("content://ozero.fixture/replacement")
        val resolver = shadowOf(app.contentResolver)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        val imports = AtomicInteger()
        coEvery { model.onImportFromFile(any(), any(), any()) } answers {
            imports.incrementAndGet()
            Unit
        }
        resolver.registerInputStreamSupplier(previous) {
            object : InputStream() {
                override fun read(): Int {
                    entered.countDown()
                    try {
                        check(release.await(15, TimeUnit.SECONDS))
                    } catch (_: InterruptedException) {
                        interrupted.set(true)
                        throw lateFailure
                    }
                    return -1
                }

                override fun close() = closed.countDown()
            }
        }
        resolver.registerInputStreamSupplier(replacement) { "new profile".byteInputStream() }
        show(model)
        try {
            choose(previous)
            compose.waitUntil(5_000) { entered.count == 0L }
            choose(replacement)
            compose.waitUntil(5_000) { closed.count == 0L && imports.get() == 1 }
            compose.waitForIdle()
            assertTrue(interrupted.get())
            coVerify(exactly = 1) { model.onImportFromFile("new profile", "replacement", any()) }
            coVerify(exactly = 1) { model.onImportFromFile(any(), any(), any()) }
            compose.onNodeWithText(app.getString(R.string.singbox_file_import_failed)).assertDoesNotExist()
            compose.onNodeWithText(app.getString(R.string.singbox_file_import_too_large)).assertDoesNotExist()
        } finally {
            release.countDown()
        }
    }

    private fun model(): SingboxEngineSettingsViewModel {
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState())
        every { model.state } returns state
        every { model.onShowAddMenu(any()) } answers { state.value = state.value.copy(showAddMenu = firstArg()) }
        return model
    }

    private fun show(model: SingboxEngineSettingsViewModel) {
        val chainModel = singboxChainTestViewModel()
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme {
                    SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chainModel)
                }
            }
        }
    }

    private fun choose(uri: Uri) {
        compose.onNodeWithTag("singbox_add_button").performClick()
        compose.onNodeWithText(app.getString(R.string.singbox_add_menu_file)).performClick()
        compose.runOnIdle {
            val code = checkNotNull(requestCode)
            requestCode = null
            assertTrue(picker.activityResultRegistry.dispatchResult(code, Activity.RESULT_OK, Intent().setData(uri)))
        }
    }

    private fun dismissError() {
        val message = app.getString(R.string.singbox_file_import_failed)
        compose.waitUntil { compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText(app.getString(android.R.string.ok)).performClick()
        compose.runOnIdle { assertEquals(null, requestCode) }
    }
}
