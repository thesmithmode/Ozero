package ru.ozero.app.ui.backup

import android.app.Application
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupReceiptOwnershipComposeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val manager = mockk<AppBackupManager>(relaxed = true)
    private lateinit var model: BackupViewModel

    @After
    fun release() {
        if (::model.isInitialized) model.viewModelScope.cancel()
    }

    @Test
    fun previousRestoreNoticeDoesNotDismissOrAuthorizeANewerPreview() {
        val firstPayload = """{"version":1,"settings":{"uiLocaleTag":"fr"}}"""
        val nextPayload = """{"version":1,"settings":{"uiLocaleTag":"en"}}"""
        val first = AppBackupSerializer.deserialize(firstPayload)
        val next = AppBackupSerializer.deserialize(nextPayload)
        val selected = setOf(BackupCategory.GENERAL_SETTINGS)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { manager.import(first, selected) } coAnswers {
            entered.complete(Unit)
            release.await()
        }
        model = compose.runOnUiThread { BackupViewModel(manager, Dispatchers.Main.immediate) }
        compose.setContent { OzeroTheme { BackupScreen(onBack = {}, viewModel = model) } }
        try {
            importDocument("first", firstPayload)
            compose.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).assertIsEnabled().performClick()
            compose.runOnIdle { assertEquals(true, entered.isCompleted) }
            importDocument("next", nextPayload)
            val nextId = compose.runOnIdle { checkNotNull(model.preview.value).id }
            compose.runOnIdle { release.complete(Unit) }
            compose.waitForIdle()
            val receiptId = compose.runOnIdle { checkNotNull(model.receipt.value).id }
            assertNotEquals(nextId, receiptId)
            compose.onNodeWithText(compose.activity.getString(R.string.backup_import_success)).assertExists()
            compose.mainClock.advanceTimeBy(6_000)
            compose.runOnIdle {
                assertEquals(nextId, model.preview.value?.id)
                assertEquals(null, model.receipt.value)
            }
            compose.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).assertIsEnabled().performClick()
            compose.waitForIdle()
            coVerify(exactly = 1) { manager.import(first, selected) }
            coVerify(exactly = 1) { manager.import(next, selected) }
            compose.runOnIdle { assertNotNull(model.receipt.value) }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun toolbarBackInvokesHostWithoutStartingImportOrExport() {
        model = compose.runOnUiThread { BackupViewModel(manager, Dispatchers.Main.immediate) }
        var backs = 0
        compose.setContent { OzeroTheme { BackupScreen(onBack = { backs++ }, viewModel = model) } }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.settings_back)).performClick()
        compose.runOnIdle { assertEquals(1, backs) }
        coVerify(exactly = 0) { manager.import(any(), any()) }
        coVerify(exactly = 0) { manager.export(any()) }
    }

    @Test
    fun cancellingNewerPreviewKeepsTheFirstRestoreOwnedUntilItsNoticeIsAcknowledged() {
        val firstPayload = """{"version":1,"settings":{"uiLocaleTag":"fr"}}"""
        val nextPayload = """{"version":1,"settings":{"uiLocaleTag":"en"}}"""
        val first = AppBackupSerializer.deserialize(firstPayload)
        val next = AppBackupSerializer.deserialize(nextPayload)
        val selected = setOf(BackupCategory.GENERAL_SETTINGS)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { manager.import(first, selected) } coAnswers {
            entered.complete(Unit)
            release.await()
        }
        model = compose.runOnUiThread { BackupViewModel(manager, Dispatchers.Main.immediate) }
        compose.setContent { OzeroTheme { BackupScreen(onBack = {}, viewModel = model) } }
        try {
            importDocument("first-cancel", firstPayload)
            compose.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
            compose.runOnIdle { assertEquals(true, entered.isCompleted) }
            importDocument("next-cancel", nextPayload)
            compose.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).assertIsNotEnabled()
            compose.onNodeWithTag(BackupTestTags.CATEGORY_CANCEL).performClick()
            compose.runOnIdle {
                assertEquals(null, model.preview.value)
                assertEquals(BackupUiState.InProgress, model.uiState.value)
                assertEquals(true, model.durableBlocked.value)
            }
            coVerify(exactly = 0) { manager.import(next, selected) }
            compose.runOnIdle { release.complete(Unit) }
            compose.waitForIdle()
            compose.onNodeWithText(compose.activity.getString(R.string.backup_import_success)).assertExists()
            compose.mainClock.advanceTimeBy(6_000)
            compose.runOnIdle {
                assertEquals(BackupUiState.Idle, model.uiState.value)
                assertEquals(false, model.durableBlocked.value)
            }
            importDocument("next-retry", nextPayload)
            compose.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).assertIsEnabled().performClick()
            compose.waitForIdle()
            coVerify(exactly = 1) { manager.import(first, selected) }
            coVerify(exactly = 1) { manager.import(next, selected) }
        } finally {
            release.complete(Unit)
        }
    }

    private fun importDocument(name: String, payload: String) {
        val uri = Uri.parse("content://example.invalid/$name")
        shadowOf(compose.activity.contentResolver).registerInputStreamSupplier(uri) {
            ByteArrayInputStream(payload.toByteArray())
        }
        compose.runOnUiThread { model.beginImport(compose.activity, uri) }
        compose.waitForIdle()
    }
}
