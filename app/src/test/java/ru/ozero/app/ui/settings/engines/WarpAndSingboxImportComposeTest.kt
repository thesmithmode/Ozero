package ru.ozero.app.ui.settings.engines

import android.app.Activity
import android.app.Application
import android.content.ContentResolver
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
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
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpSettingsUiState
import java.io.ByteArrayInputStream
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpAndSingboxImportComposeTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val resolver get() = shadowOf(app.contentResolver)
    private var pendingRequest: Int? = null
    private lateinit var request: Intent

    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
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

    private fun chooseSingbox(uri: Uri?) {
        compose.onNodeWithTag("singbox_add_button").performClick()
        compose.onNodeWithText(app.getString(R.string.singbox_add_menu_file)).performClick()
        compose.waitForIdle()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.action)
        assertArrayEquals(
            arrayOf("text/*", "application/octet-stream"),
            request.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)
        )
        respond(uri)
        compose.onNodeWithText(app.getString(R.string.singbox_add_menu_file)).assertDoesNotExist()
    }

    private fun document(name: String): Uri = Uri.parse("content://ozero.fixture/import/$name")

    private fun displayName(uri: Uri, name: String?): RoboCursor {
        val cursor = RoboCursor()
        cursor.setResults(if (name == null) emptyArray() else arrayOf(arrayOf<Any>(name)))
        resolver.setCursor(uri, cursor)
        return cursor
    }

    @Test
    fun providerReturningNoStreamDoesNotStartEitherImportAndCanBeRetried() {
        val missing = document("missing.conf")
        val provider = mockk<ContentResolver>()
        every { provider.query(missing, any(), null, null, null) } returns null
        every { provider.openInputStream(missing) } returns null
        val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        every { warp.uiState } returns MutableStateFlow(WarpSettingsUiState())
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        val singbox = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState())
        every { singbox.state } returns state
        every { singbox.onShowAddMenu(any()) } answers {
            state.value = state.value.copy(showAddMenu = firstArg())
        }
        val showWarp = mutableStateOf(true)
        compose.setContent {
            val base = LocalContext.current
            val context = remember(base) {
                object : ContextWrapper(base) {
                    override fun getContentResolver() = provider
                }
            }
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker, LocalContext provides context) {
                OzeroTheme {
                    if (showWarp.value) {
                        WarpEngineSettingsScreen(onBack = {}, viewModel = warp)
                    } else {
                        SingboxEngineSettingsScreen(onBack = {}, viewModel = singbox)
                    }
                }
            }
        }
        chooseWarp(missing)
        verify(exactly = 0) { warp.onImportFile(any(), any()) }
        verify(exactly = 0) { warp.onImportOpenFailed(any()) }
        compose.runOnIdle { showWarp.value = false }
        chooseSingbox(missing)
        verify(exactly = 2) { provider.openInputStream(missing) }
        verify(exactly = 0) { singbox.onImportFromFile(any(), any()) }
        val content = "fixture://example.invalid/#North"
        every { provider.openInputStream(missing) } returns content.byteInputStream()
        chooseSingbox(missing)
        verify(exactly = 1) { singbox.onImportFromFile(content, "missing.conf") }
    }

    @Test
    fun warpRejectsBothYamlExtensionsBeforeOpeningAndRecoversFromPermissionLoss() {
        val model = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(WarpSettingsUiState())
        every { model.uiState } returns state
        every { model.cooldownRemainingMs } returns MutableStateFlow(0L)
        val imports = mutableListOf<Pair<String?, String>>()
        every { model.onImportFile(any(), any()) } answers {
            imports += secondArg<String?>() to firstArg<InputStream>().bufferedReader().use { it.readText() }
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme { WarpEngineSettingsScreen(onBack = {}, viewModel = model) }
            }
        }
        chooseWarp(null)
        verify(exactly = 0) { model.onClashYamlRejected() }
        listOf("routes.YAML", "routes.YmL").forEachIndexed { index, name ->
            val uri = document("yaml-$index")
            val cursor = displayName(uri, name)
            resolver.registerInputStreamSupplier(uri) { error("YAML must be rejected before opening") }
            chooseWarp(uri)
            assertTrue(cursor.getCloseWasCalled())
        }
        verify(exactly = 2) { model.onClashYamlRejected() }
        verify(exactly = 0) { model.onImportOpenFailed(any()) }
        val denied = document("denied")
        val failure = SecurityException("permission revoked")
        resolver.registerInputStreamSupplier(denied) { throw failure }
        chooseWarp(denied)
        verify(exactly = 1) { model.onImportOpenFailed(failure) }
        assertTrue(imports.isEmpty())

        val config = WarpConfig(
            privateKey = "private", peerPublicKey = "peer", peerEndpoint = "example.org:443",
            interfaceAddressV4 = "192.0.2.1/32", interfaceAddressV6 = "2001:db8::1/128",
        )
        val active = WarpConfigSlot(id = "primary", name = "Primary", config = config, isActive = true)
        compose.runOnIdle {
            state.value = WarpSettingsUiState(slots = listOf(active), activeSlotId = active.id)
        }
        listOf("Profile.conf", null).forEachIndexed { index, name ->
            val uri = document("profile-$index")
            val cursor = displayName(uri, name)
            resolver.registerInputStream(uri, "profile $index".byteInputStream())
            chooseWarp(uri, configured = true)
            assertTrue(cursor.getCloseWasCalled())
            compose.onNodeWithText(active.name).assertIsDisplayed()
        }
        assertEquals(listOf("Profile.conf" to "profile 0", "import" to "profile 1"), imports)
        verify(exactly = 0) { model.onDeleteSlot(any()) }
    }

    @Test
    fun singboxIgnoresCancellationUnreadableAndOversizedDocumentsThenImportsUtf8() {
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState())
        every { model.state } returns state
        every { model.onShowAddMenu(any()) } answers {
            state.value = state.value.copy(showAddMenu = firstArg())
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme { SingboxEngineSettingsScreen(onBack = {}, viewModel = model) }
            }
        }
        chooseSingbox(null)
        val denied = document("denied")
        resolver.registerInputStreamSupplier(denied) { throw SecurityException("expired") }
        chooseSingbox(denied)
        val large = document("oversized")
        val oversized = TrackedInput(ByteArray(2 * 1024 * 1024 + 1))
        resolver.registerInputStream(large, oversized)
        chooseSingbox(large)
        assertTrue(oversized.closed)
        verify(exactly = 0) { model.onImportFromFile(any(), any()) }

        val valid = document("routes.txt")
        val content = "fixture://example.invalid/#Север\nfixture://example.invalid/#南"
        val stream = TrackedInput(content.toByteArray())
        resolver.registerInputStream(valid, stream)
        chooseSingbox(valid)
        assertTrue(stream.closed)
        verify(exactly = 1) { model.onImportFromFile(content, "routes.txt") }
    }

    private class TrackedInput(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
        override fun close() {
            closed = true
            super.close()
        }
    }
}
