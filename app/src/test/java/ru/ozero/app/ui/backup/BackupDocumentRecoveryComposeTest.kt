package ru.ozero.app.ui.backup

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.settings.WithSettingsLocale
import ru.ozero.app.ui.settings.activateNextWithEnter
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import ru.ozero.corebackup.BackupSingbox
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupDocumentRecoveryComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val manager = mockk<AppBackupManager>(relaxed = true)
    private lateinit var model: BackupViewModel
    private var request: Pair<Int, Intent>? = null
    private var pickerFailure: RuntimeException? = null
    private val general = BackupCategory.GENERAL_SETTINGS
    private val dns = BackupCategory.DNS_HOSTS
    private val split = BackupCategory.SPLIT_TUNNEL
    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                pickerFailure?.let { throw it }
                check(request == null)
                request = requestCode to contract.createIntent(rule.activity, input)
            }
        }
    }

    @After
    fun release() {
        if (::model.isInitialized) model.viewModelScope.cancel()
    }

    private fun render(importOnly: Boolean = false): StateRestorationTester {
        model = rule.runOnUiThread { BackupViewModel(manager, Dispatchers.Main.immediate) }
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme {
                    BackupScreen(
                        onBack = {},
                        viewModel = model,
                        importOnly = importOnly,
                        showTopBar = !importOnly,
                        showWarning = !importOnly,
                    )
                }
            }
        }
        return restoration
    }

    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))
    private fun checkBox(category: BackupCategory) =
        rule.onNodeWithTag(BackupTestTags.CATEGORY_CHECKBOX_PREFIX + category.name)
    private fun toggle(category: BackupCategory) = checkBox(category).performScrollTo().performClick()
    private fun confirm() = rule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM)
    private fun cancel() = rule.onNodeWithTag(BackupTestTags.CATEGORY_CANCEL)

    private fun respond(uri: Uri) {
        rule.runOnIdle {
            val (code, _) = checkNotNull(request)
            request = null
            assertTrue(picker.activityResultRegistry.dispatchResult(code, Activity.RESULT_OK, Intent().setData(uri)))
        }
        rule.waitForIdle()
    }

    private fun selectImportDocument(uri: Uri) {
        text(R.string.backup_import_button).assertIsEnabled().performClick()
        val intent = rule.runOnIdle { checkNotNull(request).second }
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        assertArrayEquals(arrayOf("*/*"), intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES))
        respond(uri)
    }

    private fun document(name: String, payload: String): Uri {
        val uri = Uri.parse("content://example.invalid/$name")
        shadowOf(rule.activity.contentResolver).registerInputStreamSupplier(uri) {
            ByteArrayInputStream(payload.toByteArray())
        }
        return uri
    }

    private fun awaitDismissal(message: String) {
        val notice = rule.onNodeWithText(message)
        notice.assertExists()
        text(R.string.backup_import_button).assertIsNotEnabled()
        rule.mainClock.advanceTimeBy(6_000)
        notice.assertDoesNotExist()
        text(R.string.backup_import_button).assertIsEnabled()
        assertEquals(BackupUiState.Idle, model.uiState.value)
    }

    private fun recoverError(reason: String) {
        assertEquals(BackupUiState.Error(reason), model.uiState.value)
        text(R.string.backup_select_import_title).assertDoesNotExist()
        awaitDismissal(rule.activity.getString(R.string.backup_error, reason))
    }

    private fun recoverPickerError(reason: String) {
        assertEquals(BackupUiState.PickerUnavailable, model.uiState.value)
        text(R.string.backup_select_import_title).assertDoesNotExist()
        rule.onNodeWithText(rule.activity.getString(R.string.backup_error, reason)).assertDoesNotExist()
        awaitDismissal(reason)
    }

    @Test
    @Config(qualifiers = "ru-rRU-w480dp-h1050dp-mdpi")
    fun compactBackupShowsWarningAndBothActionsBeforeOpeningDocuments() {
        lateinit var view: View
        model = rule.runOnUiThread { BackupViewModel(manager, Dispatchers.Main.immediate) }
        rule.setContent {
            view = LocalView.current
            Box(Modifier.size(360.dp, 640.dp).testTag("backup_comparison_viewport")) {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                    OzeroTheme { BackupScreen(onBack = {}, viewModel = model) }
                }
            }
        }
        text(R.string.backup_warning).assertIsDisplayed()
        text(R.string.backup_export_button).assertIsDisplayed().assertIsEnabled()
        text(R.string.backup_import_button).assertIsDisplayed().assertIsEnabled()
        val bounds = rule.onNodeWithTag("backup_comparison_viewport").fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "backup-360x640.png") }
        text(R.string.backup_export_button).performClick()
        confirm().assertIsDisplayed()
        cancel().performClick()
        text(R.string.backup_import_button).performClick()
        rule.runOnIdle { assertEquals(Intent.ACTION_OPEN_DOCUMENT, checkNotNull(request).second.action) }
    }

    @Test
    fun unavailableAndroidPickerShowsErrorAndCanRetryBothDocumentActions() {
        render()
        val reason = rule.activity.getString(R.string.error_generic)
        pickerFailure = ActivityNotFoundException()
        text(R.string.backup_import_button).performClick()
        recoverPickerError(reason)
        assertNull(request)
        coVerify(exactly = 0) { manager.import(any(), any()) }

        pickerFailure = SecurityException()
        text(R.string.backup_export_button).performClick()
        confirm().performClick()
        recoverPickerError(reason)
        assertNull(request)
        coVerify(exactly = 0) { manager.export(any()) }

        pickerFailure = null
        text(R.string.backup_export_button).performClick()
        confirm().performClick()
        rule.runOnIdle { assertEquals(Intent.ACTION_CREATE_DOCUMENT, checkNotNull(request).second.action) }
    }

    @Test
    fun pickerFailureNoticeUsesCurrentLanguageAcrossReopeningWithoutExposingExceptionPath() {
        val visible = mutableStateOf(true)
        val locale = mutableStateOf("en")
        val privatePath = "/private/backup.ozero"
        pickerFailure = SecurityException(privatePath)
        model = rule.runOnUiThread { BackupViewModel(manager, Dispatchers.Main.immediate) }
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                WithSettingsLocale(locale.value) {
                    OzeroTheme { if (visible.value) BackupScreen(onBack = {}, viewModel = model) }
                }
            }
        }
        rule.onNodeWithText("Import settings").performClick()
        val message = "Error"
        rule.onNodeWithText(message).assertExists()
        rule.onNodeWithText(privatePath, substring = true).assertDoesNotExist()
        val receiptId = rule.runOnIdle { checkNotNull(model.receipt.value).id }

        rule.runOnIdle { locale.value = "ru" }
        rule.onNodeWithText("Ошибка").assertExists()
        rule.mainClock.advanceTimeBy(350)
        rule.onNodeWithText(message).assertDoesNotExist()
        rule.runOnIdle { visible.value = false }
        rule.waitForIdle()
        rule.runOnIdle {
            assertEquals(receiptId, model.receipt.value?.id)
            visible.value = true
        }
        rule.onNodeWithText("Ошибка").assertExists()
        rule.onNodeWithText("Ошибка: Error").assertDoesNotExist()
        rule.onNodeWithText(privatePath, substring = true).assertDoesNotExist()
        rule.mainClock.advanceTimeBy(6_000)
        rule.runOnIdle {
            assertNull(model.receipt.value)
            assertEquals(BackupUiState.Idle, model.uiState.value)
            visible.value = false
        }
        rule.waitForIdle()
        rule.runOnIdle { visible.value = true }
        rule.onNodeWithText(message).assertDoesNotExist()
        rule.onNodeWithText("Ошибка").assertDoesNotExist()
        rule.onNodeWithText("Импортировать настройки").assertIsEnabled()
        coVerify(exactly = 0) { manager.import(any(), any()) }
    }

    @Test
    fun cancellingDocumentPickersDoesNotReadOrWriteAndAllowsAnotherAttempt() {
        render()
        text(R.string.backup_export_button).performClick()
        toggle(split)
        confirm().performClick()
        rule.runOnIdle {
            val (code, _) = checkNotNull(request)
            request = null
            assertTrue(picker.activityResultRegistry.dispatchResult(code, Activity.RESULT_CANCELED, null))
        }
        rule.waitForIdle()
        assertEquals(BackupUiState.Idle, model.uiState.value)
        coVerify(exactly = 0) { manager.export(any()) }

        text(R.string.backup_import_button).performClick()
        rule.runOnIdle {
            val (code, _) = checkNotNull(request)
            request = null
            assertTrue(picker.activityResultRegistry.dispatchResult(code, Activity.RESULT_CANCELED, null))
        }
        rule.waitForIdle()
        assertEquals(BackupUiState.Idle, model.uiState.value)
        coVerify(exactly = 0) { manager.import(any(), any()) }
        text(R.string.backup_export_button).assertIsEnabled().performClick()
        checkBox(split).assertIsOn()
        cancel().performClick()
    }

    @Test
    fun switchingToArabicKeepsExportExclusionsAndKeyboardCancelDiscardsTheDraft() {
        val locale = mutableStateOf("en")
        model = rule.runOnUiThread { BackupViewModel(manager, Dispatchers.Main.immediate) }
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                WithSettingsLocale(locale.value) {
                    OzeroTheme { BackupScreen(onBack = {}, viewModel = model) }
                }
            }
        }
        rule.onNodeWithText("Export settings").performClick()
        toggle(BackupCategory.WARP)
        toggle(BackupCategory.SINGBOX)
        rule.runOnIdle { locale.value = "ar" }
        rule.onNodeWithText("ما الذي تريد نسخه احتياطيًا؟").assertIsDisplayed()
        rule.onNodeWithText("What to back up?").assertDoesNotExist()
        checkBox(BackupCategory.WARP).assertIsOff()
        checkBox(BackupCategory.SINGBOX).assertIsOff()
        checkBox(general).assertIsOn()
        confirm().assertIsEnabled()
        rule.activateNextWithEnter(checkBox(BackupCategory.ALL.last()).performScrollTo(), cancel())
        confirm().assertDoesNotExist()
        assertNull(request)
        coVerify(exactly = 0) { manager.export(any()) }

        rule.runOnIdle { locale.value = "en" }
        rule.onNodeWithText("Export settings").performClick()
        rule.onNodeWithText("What to back up?").assertIsDisplayed()
        BackupCategory.ALL.forEach { checkBox(it).assertIsOn() }
        cancel().performClick()
    }

    @Test
    fun recreatingAnOpenPickerPreservesExcludedSecretsAndAnExplicitlyEmptyDraft() {
        val restoration = render()
        text(R.string.backup_export_button).performClick()
        toggle(BackupCategory.WARP)
        restoration.emulateSavedInstanceStateRestore()
        checkBox(BackupCategory.WARP).assertIsOff()
        (BackupCategory.ALL - BackupCategory.WARP).forEach { category ->
            checkBox(category).assertIsOn()
            toggle(category)
        }
        confirm().assertIsNotEnabled()
        restoration.emulateSavedInstanceStateRestore()
        BackupCategory.ALL.forEach { checkBox(it).assertIsOff() }
        confirm().assertIsNotEnabled()
        assertNull(request)
        coVerify(exactly = 0) { manager.export(any()) }
        toggle(dns)
        confirm().assertIsEnabled()
        cancel().performClick()
    }

    @Test
    fun documentReturnedAfterRecreationCannotExportWithoutAnActiveCategorySelection() {
        val restoration = render()
        text(R.string.backup_export_button).performClick()
        toggle(split)
        confirm().performClick()
        rule.runOnIdle { assertEquals(Intent.ACTION_CREATE_DOCUMENT, checkNotNull(request).second.action) }
        restoration.emulateSavedInstanceStateRestore()
        val file = File.createTempFile("previous", ".ozb", rule.activity.cacheDir)
        try {
            file.writeText("previous")
            respond(Uri.fromFile(file))
            coVerify(exactly = 0) { manager.export(any()) }
            assertEquals("previous", file.readText())
            assertEquals(BackupUiState.Idle, model.uiState.value)
            text(R.string.backup_export_button).assertIsEnabled().performClick()
            checkBox(split).assertIsOn()
            cancel().performClick()
        } finally {
            file.delete()
        }
    }

    @Test
    @Config(qualifiers = "ru-rRU-w480dp-h1050dp-mdpi")
    fun nativeCategoryActionsReportLocalizedNamesAndKeepReplacementConsentAccurate() {
        render()
        val labels = mapOf(
            general to R.string.backup_category_general,
            dns to R.string.backup_category_dns_hosts,
            BackupCategory.BYEDPI to R.string.backup_category_byedpi,
            BackupCategory.WARP to R.string.backup_category_warp,
            BackupCategory.URNETWORK to R.string.backup_category_urnetwork,
            BackupCategory.STRATEGY to R.string.backup_category_strategy,
            split to R.string.backup_category_split_tunnel,
            BackupCategory.MASQUE to R.string.masque_title,
            BackupCategory.SINGBOX to R.string.settings_singbox_title,
        )
        fun observe(category: BackupCategory, enabled: Boolean, checked: Boolean, click: Boolean = false) {
            val node = checkBox(category).performScrollTo().fetchSemanticsNode()
            val view = (checkNotNull(node.root) as ViewRootForTest).view
            rule.runOnIdle {
                val provider = checkNotNull(view.accessibilityNodeProvider)
                val info = checkNotNull(provider.createAccessibilityNodeInfo(node.id))
                val expected = rule.activity.getString(labels.getValue(category))
                assertTrue(
                    "Unnamed checkbox: ${category.name}",
                    expected in listOfNotNull(info.contentDescription?.toString(), info.text?.toString()),
                )
                assertTrue(info.isCheckable)
                assertEquals(enabled, info.isEnabled)
                assertEquals(checked, info.isChecked)
                assertEquals(enabled, info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                if (click) assertTrue(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_CLICK, null))
            }
        }

        text(R.string.backup_export_button).performClick()
        labels.keys.forEach { observe(it, enabled = true, checked = true) }
        observe(general, enabled = true, checked = true, click = true)
        labels.keys.forEach { observe(it, enabled = true, checked = it != general) }
        cancel().performClick()
        assertNull(request)
        coVerify(exactly = 0) { manager.export(any()) }

        val data = AppBackupSerializer.deserialize("""{"version":1,"settings":{"ipv6Enabled":true}}""")
            .copy(singbox = BackupSingbox("""{"groups":[],"chain":[]}"""))
        selectImportDocument(document("categories", AppBackupSerializer.serialize(data)))
        val singbox = BackupCategory.SINGBOX
        val available = setOf(general, singbox)
        assertEquals(available, model.preview.value?.categories)
        text(R.string.backup_singbox_replace_warning).assertExists()
        labels.keys.forEach { observe(it, enabled = it in available, checked = it in available) }
        observe(singbox, enabled = true, checked = true, click = true)
        text(R.string.backup_singbox_replace_warning).assertDoesNotExist()
        observe(singbox, enabled = true, checked = false)
        observe(general, enabled = true, checked = true)
        observe(singbox, enabled = true, checked = false, click = true)
        text(R.string.backup_singbox_replace_warning).assertExists()
        observe(singbox, enabled = true, checked = true, click = true)
        observe(singbox, enabled = true, checked = false)
        confirm().performClick()
        coVerify(exactly = 1) { manager.import(data, setOf(general)) }
        coVerify(exactly = 1) { manager.import(any(), any()) }
    }

    @Test
    fun emptyArchiveAndCancelledSubsetCannotAuthorizeTheNextImport() {
        render()
        selectImportDocument(document("empty", """{"version":1}"""))
        text(R.string.backup_select_import_title).assertExists()
        BackupCategory.ALL.forEach { checkBox(it).assertIsOff().assertIsNotEnabled() }
        confirm().assertIsNotEnabled()
        cancel().performClick()
        assertEquals(BackupUiState.Idle, model.uiState.value)

        selectImportDocument(
            document("first", """{"version":1,"settings":{"autoStart":false,"customDnsServers":"192.0.2.1"}}"""),
        )
        checkBox(general).assertIsOn()
        checkBox(dns).assertIsOn()
        toggle(general)
        toggle(dns)
        confirm().assertIsNotEnabled()
        toggle(dns)
        confirm().assertIsEnabled()
        cancel().performClick()
        coVerify(exactly = 0) { manager.import(any(), any()) }

        val payload = """{"version":1,"settings":{"ipv6Enabled":true,"splitMode":"BLOCKLIST"}}"""
        selectImportDocument(document("second", payload))
        checkBox(general).assertIsOn()
        checkBox(split).assertIsOn()
        checkBox(dns).assertIsOff().assertIsNotEnabled()
        toggle(general)
        confirm().performClick()
        val expected = AppBackupSerializer.deserialize(payload)
        coVerify(exactly = 1) { manager.import(expected, setOf(split)) }
        coVerify(exactly = 1) { manager.import(any(), any()) }
        awaitDismissal(rule.activity.getString(R.string.backup_import_success))
    }

    @Test
    fun damagedAndUnreadableDocumentsDoNotBlockAValidRetry() {
        render()
        selectImportDocument(document("damaged", "{not-json"))
        val damaged = model.uiState.value as BackupUiState.Error
        recoverError(damaged.message)
        coVerify(exactly = 0) { manager.import(any(), any()) }

        val unreadable = Uri.parse("content://example.invalid/unreadable")
        shadowOf(rule.activity.contentResolver).registerInputStreamSupplier(unreadable) {
            throw IOException("read interrupted")
        }
        selectImportDocument(unreadable)
        recoverError("read interrupted")
        coVerify(exactly = 0) { manager.import(any(), any()) }

        val payload = """{"version":1,"settings":{"ipv6Enabled":true,"splitMode":"BLOCKLIST"}}"""
        selectImportDocument(document("valid", payload))
        checkBox(general).assertIsOn()
        checkBox(split).assertIsOn()
        toggle(general)
        confirm().performClick()
        coVerify(exactly = 1) { manager.import(AppBackupSerializer.deserialize(payload), setOf(split)) }
        coVerify(exactly = 1) { manager.import(any(), any()) }
        awaitDismissal(rule.activity.getString(R.string.backup_import_success))
    }

    @Test
    fun importOnlyHostRecoversFromPermissionAndVersionErrorsWithoutOpeningAnExportPath() {
        render(importOnly = true)
        val denied = Uri.parse("content://example.invalid/denied")
        shadowOf(rule.activity.contentResolver).registerInputStreamSupplier(denied) {
            throw SecurityException("permission revoked")
        }
        selectImportDocument(denied)
        text(R.string.backup_export_button).assertDoesNotExist()
        recoverError("permission revoked")
        selectImportDocument(document("unsupported", """{"version":0}"""))
        val failure = model.uiState.value as BackupUiState.Error
        assertTrue(failure.message.contains("Unsupported backup version 0"))
        recoverError(failure.message)
        coVerify(exactly = 0) { manager.import(any(), any()) }

        val payload = """{"version":1,"settings":{"bydpiUseUiMode":false}}"""
        selectImportDocument(document("retry", payload))
        checkBox(BackupCategory.BYEDPI).assertIsOn()
        checkBox(general).assertIsNotEnabled()
        confirm().performClick()
        coVerify(exactly = 1) { manager.import(any(), setOf(BackupCategory.BYEDPI)) }
        awaitDismissal(rule.activity.getString(R.string.backup_import_success))
        text(R.string.backup_export_button).assertDoesNotExist()
        coVerify(exactly = 0) { manager.export(any()) }
    }

    @Test
    fun failedPersistenceReleasesThePickerAndRetryUsesTheNewSelectionExactlyOnce() {
        val firstWrite = CompletableDeferred<Unit>()
        var attempts = 0
        coEvery { manager.import(any(), any()) } coAnswers {
            if (++attempts == 1) firstWrite.await()
        }
        render()
        val uri = document("retry", """{"version":2,"settings":{"autoStart":true,"hostsMode":"BLOCK"}}""")
        selectImportDocument(uri)
        toggle(dns)
        confirm().performClick()
        text(R.string.backup_select_import_title).assertDoesNotExist()
        text(R.string.backup_import_button).assertDoesNotExist()
        text(R.string.backup_export_button).assertDoesNotExist()
        assertEquals(BackupUiState.InProgress, model.uiState.value)
        coVerify(exactly = 1) { manager.import(any(), setOf(general)) }
        rule.runOnIdle { firstWrite.completeExceptionally(IOException("storage busy")) }
        rule.waitForIdle()
        text(R.string.backup_export_button).assertIsNotEnabled()
        recoverError("storage busy")
        selectImportDocument(uri)
        checkBox(dns).assertIsOn()
        toggle(general)
        confirm().performClick()
        coVerify(exactly = 1) { manager.import(any(), setOf(dns)) }
        awaitDismissal(rule.activity.getString(R.string.backup_import_success))
        assertEquals(2, attempts)
    }

    @Test
    fun exportRejectsEmptySelectionAndRoundTripsOnlyTheConfirmedCategories() {
        val chosen = setOf(general, dns)
        val data = AppBackupSerializer.deserialize(
            """{"version":3,"settings":{"autoStart":false,"customDnsServers":"192.0.2.53"}}""",
        )
        coEvery { manager.export(chosen) } returns data
        val restoration = render()
        text(R.string.backup_export_button).performClick()
        restoration.emulateSavedInstanceStateRestore()
        text(R.string.backup_select_export_title).assertExists()
        BackupCategory.ALL.forEach { category ->
            checkBox(category).assertIsOn().assertIsEnabled()
            toggle(category)
        }
        confirm().assertIsNotEnabled()
        assertNull(request)
        toggle(dns)
        toggle(general)
        confirm().assertIsEnabled().performClick()
        val intent = rule.runOnIdle { checkNotNull(request).second }
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("application/octet-stream", intent.type)
        assertEquals(rule.activity.getString(R.string.backup_filename), intent.getStringExtra(Intent.EXTRA_TITLE))
        coVerify(exactly = 0) { manager.export(any()) }
        val file = File.createTempFile("settings", ".ozb", rule.activity.cacheDir)
        try {
            respond(Uri.fromFile(file))
            coVerify(exactly = 1) { manager.export(chosen) }
            text(R.string.backup_import_button).assertIsNotEnabled()
            text(R.string.backup_export_button).assertIsNotEnabled()
            val bytes = file.readBytes()
            assertTrue(bytes.isNotEmpty())
            assertFalse(bytes.contentEquals(AppBackupSerializer.serialize(data).toByteArray()))
            assertEquals(data, AppBackupSerializer.deserializeAuto(bytes))
            awaitDismissal(rule.activity.getString(R.string.backup_export_success))

            selectImportDocument(Uri.fromFile(file))
            checkBox(general).assertIsOn()
            checkBox(dns).assertIsOn()
            (BackupCategory.ALL - chosen).forEach { checkBox(it).assertIsNotEnabled() }
            toggle(dns)
            confirm().performClick()
            coVerify(exactly = 1) { manager.import(data, setOf(general)) }
            awaitDismissal(rule.activity.getString(R.string.backup_import_success))
        } finally {
            file.delete()
        }
    }

    @Test
    fun exportFailureDoesNotWriteTheDestinationOrReuseTheRejectedSelection() {
        coEvery { manager.export(any()) } throws IOException("export unavailable")
        render()
        val file = File.createTempFile("existing", ".ozb", rule.activity.cacheDir)
        try {
            file.writeText("unchanged")
            text(R.string.backup_export_button).performClick()
            toggle(split)
            confirm().performClick()
            respond(Uri.fromFile(file))
            text(R.string.backup_export_button).assertIsNotEnabled()
            recoverError("export unavailable")
            assertEquals("unchanged", file.readText())
            coVerify(exactly = 1) { manager.export(BackupCategory.ALL - split) }
            text(R.string.backup_export_button).performClick()
            checkBox(split).assertIsOn()
            cancel().performClick()
            assertNull(request)
            coVerify(exactly = 1) { manager.export(any()) }
        } finally {
            file.delete()
        }
    }

    @Test
    fun changedAvailabilityRemovesStaleSelectionsBeforeConfirmation() {
        val available = mutableStateOf(setOf(general, dns))
        val confirmations = mutableListOf<Set<BackupCategory>>()
        var dismissals = 0
        rule.setContent {
            OzeroTheme {
                CategoryPickerDialog(
                    title = "Categories",
                    available = available.value,
                    initiallySelected = setOf(general, dns),
                    onConfirm = { confirmations += it },
                    onDismiss = { dismissals++ },
                )
            }
        }
        toggle(general)
        rule.runOnIdle { available.value = setOf(general, split) }
        checkBox(dns).assertIsOff().assertIsNotEnabled()
        checkBox(general).assertIsOff().assertIsEnabled()
        checkBox(split).assertIsOff().assertIsEnabled()
        confirm().assertIsNotEnabled()
        toggle(split)
        confirm().performClick()
        rule.runOnIdle { available.value = emptySet() }
        confirm().assertIsNotEnabled()
        cancel().performClick()
        rule.runOnIdle {
            assertEquals(listOf(setOf(split)), confirmations)
            assertEquals(1, dismissals)
        }
    }
}
