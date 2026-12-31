package ru.ozero.app.ui.settings.engines

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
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
import ru.ozero.app.ui.settings.engines.singbox.SingboxManualImport
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsViewModelTestFixture
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.RecoveryResult
import org.json.JSONObject
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpSettingsUiState
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpAndSingboxImportComposeTest : SingboxSettingsViewModelTestFixture() {
    @get:Rule
    val compose = createComposeRule()
    private val chainModel = singboxChainTestViewModel()

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val resolver get() = shadowOf(app.contentResolver)
    private var pendingRequest: Int? = null
    private var pickerLaunchFailure: RuntimeException? = null
    private lateinit var request: Intent

    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                pickerLaunchFailure?.let { throw it }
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

    private fun openSingboxPicker() {
        compose.onNodeWithTag("singbox_add_button").performClick()
        compose.onNodeWithText(app.getString(R.string.singbox_add_menu_file)).performClick()
        compose.waitForIdle()
    }

    private fun chooseSingbox(uri: Uri?) {
        openSingboxPicker()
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
    fun singboxImportsModernProfilesFromDocumentIntoGroup() {
        val harness = Harness()
        val id = "12345678-1234-1234-1234-123456789abc"
        val file = java.io.File(app.cacheDir, "modern-profiles.txt").apply {
            writeText(
                "hy2://pass%3Aword@hy.example:443?sni=cert.example&obfs=salamander&obfs-password=mask#HY\n" +
                    "tuic://$id:secret@tuic.example:443?congestion_control=bbr&udp_relay_mode=quic#TUIC\n" +
                    "anytls://secret@any.example:443?sni=cert.example&alpn=h2#AnyTLS",
            )
        }
        val uri = document("modern-profiles")
        displayName(uri, file.name)
        resolver.registerInputStreamSupplier(uri) { file.inputStream() }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                    OzeroTheme {
                        SingboxEngineSettingsScreen(
                            onBack = {}, viewModel = harness.viewModel, chainViewModel = chainModel,
                        )
                    }
                }
            }
            chooseSingbox(uri)
            compose.waitUntil(timeoutMillis = 10_000) { harness.profilesFlow.value.size == 3 }
            val group = harness.groupsFlow.value.single()
            assertEquals("modern-profiles", group.name)
            assertTrue(group.id > 0)
            val profiles = harness.profilesFlow.value
            assertEquals(listOf(4, 5, 6), profiles.map { it.protocolType })
            assertEquals(listOf("HY", "TUIC", "AnyTLS"), profiles.map { it.name })
            assertEquals(
                mapOf(4 to group.id, 5 to group.id, 6 to group.id),
                profiles.associate { it.protocolType to it.groupId },
            )
            val outbounds = profiles.map { profile ->
                val recovered = PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType)
                    as RecoveryResult.Success
                JSONObject(ConfigBuilder.buildSingboxConfig(recovered.bean)).getJSONArray("outbounds").getJSONObject(0)
            }
            assertEquals(listOf("hy.example", "tuic.example", "any.example"), outbounds.map { it.getString("server") })
            assertEquals(listOf(443, 443, 443), outbounds.map { it.getInt("server_port") })
            assertEquals("hysteria2", outbounds[0].getString("type"))
            assertEquals("pass:word", outbounds[0].getString("password"))
            assertEquals("mask", outbounds[0].getJSONObject("obfs").getString("password"))
            assertEquals("tuic", outbounds[1].getString("type"))
            assertEquals(id, outbounds[1].getString("uuid"))
            assertEquals("bbr", outbounds[1].getString("congestion_control"))
            assertEquals("quic", outbounds[1].getString("udp_relay_mode"))
            assertEquals("anytls", outbounds[2].getString("type"))
            assertEquals("secret", outbounds[2].getString("password"))
            assertEquals("cert.example", outbounds[2].getJSONObject("tls").getString("server_name"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun providerReturningNoStreamDoesNotStartEitherImportAndCanBeRetried() {
        val missing = document("missing.conf")
        val provider = mockk<ContentResolver>()
        val nameLookup = CountDownLatch(1)
        val releaseName = CountDownLatch(1)
        every { provider.query(missing, any(), null, null, null) } answers {
            nameLookup.countDown()
            check(releaseName.await(10, TimeUnit.SECONDS)) { "WARP document metadata blocked the UI" }
            null
        }
        every { provider.openInputStream(missing) } returns null
        val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        every { warp.uiState } returns MutableStateFlow(WarpSettingsUiState())
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        val warpOpens = AtomicInteger()
        every { warp.onImportFile(any(), any()) } answers {
            assertEquals(null, firstArg<() -> InputStream?>().invoke())
            warpOpens.incrementAndGet()
            Unit
        }
        val singbox = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val imports = AtomicInteger()
        coEvery { singbox.onImportFromFile(any(), any(), any()) } answers {
            imports.incrementAndGet()
            Unit
        }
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
                        SingboxEngineSettingsScreen(onBack = {}, viewModel = singbox, chainViewModel = chainModel)
                    }
                }
            }
        }
        try {
            chooseWarp(missing)
            compose.waitUntil { nameLookup.count == 0L }
            compose.onNodeWithTag("warp_import_button_empty").assertIsDisplayed()
            assertEquals(0, warpOpens.get())
        } finally {
            releaseName.countDown()
        }
        compose.waitUntil { warpOpens.get() == 1 }
        verify(exactly = 1) { warp.onImportFile(any(), any()) }
        verify(exactly = 0) { warp.onImportOpenFailed(any()) }
        compose.runOnIdle { showWarp.value = false }
        chooseSingbox(missing)
        dismissImportError(R.string.singbox_file_import_failed)
        verify(exactly = 2) { provider.openInputStream(missing) }
        coVerify(exactly = 0) { singbox.onImportFromFile(any(), any(), any()) }
        val content = "fixture://example.invalid/#North"
        every { provider.openInputStream(missing) } returns content.byteInputStream()
        every { provider.query(missing, any(), null, null, null) } throws UnsupportedOperationException()
        chooseSingbox(missing)
        compose.waitUntil { imports.get() == 1 }
        coVerify(exactly = 1) { singbox.onImportFromFile(content, "missing.conf", any()) }
    }

    @Test
    fun warpRejectsBothYamlExtensionsBeforeOpeningAndRecoversFromPermissionLoss() {
        val model = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(WarpSettingsUiState())
        every { model.uiState } returns state
        every { model.cooldownRemainingMs } returns MutableStateFlow(0L)
        val imports = java.util.concurrent.CopyOnWriteArrayList<Pair<String?, String>>()
        val rejections = AtomicInteger()
        every { model.onClashYamlRejected() } answers {
            rejections.incrementAndGet()
            Unit
        }
        every { model.onImportFile(any(), any()) } answers {
            val opened = requireNotNull(firstArg<() -> InputStream?>().invoke())
            imports += secondArg<String?>() to opened.bufferedReader().use { it.readText() }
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
            compose.waitUntil(timeoutMillis = 10_000) { rejections.get() == index + 1 }
            assertTrue(cursor.getCloseWasCalled())
        }
        verify(exactly = 2) { model.onClashYamlRejected() }
        verify(exactly = 0) { model.onImportOpenFailed(any()) }
        val denied = document("denied")
        val failure = SecurityException("permission revoked")
        val failed = AtomicInteger()
        every { model.onImportOpenFailed(any()) } answers {
            failed.incrementAndGet()
            Unit
        }
        val deniedCursor = object : RoboCursor() {
            override fun moveToFirst(): Boolean = throw failure
        }
        resolver.setCursor(denied, deniedCursor)
        chooseWarp(denied)
        compose.waitUntil(timeoutMillis = 10_000) { failed.get() == 1 }
        assertTrue(deniedCursor.getCloseWasCalled())
        verify(exactly = 1) {
            model.onImportOpenFailed(match { it is SecurityException && it.message == failure.message })
        }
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
            compose.waitUntil(timeoutMillis = 10_000) { imports.size == index + 1 }
            assertTrue(cursor.getCloseWasCalled())
            compose.onNodeWithText(active.name).assertIsDisplayed()
        }
        assertEquals(listOf("Profile.conf" to "profile 0", "import" to "profile 1"), imports)
        verify(exactly = 0) { model.onDeleteSlot(any()) }
    }

    @Test
    fun unavailableSingboxDocumentPickerReportsErrorAndCanBeRetried() {
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState())
        val imports = AtomicInteger()
        every { model.state } returns state
        every { model.onShowAddMenu(any()) } answers {
            state.value = state.value.copy(showAddMenu = firstArg())
        }
        coEvery { model.onImportFromFile(any(), any(), any()) } answers {
            imports.incrementAndGet()
            Unit
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme {
                    SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chainModel)
                }
            }
        }

        for (failure in listOf(ActivityNotFoundException(), SecurityException("picker denied"))) {
            compose.runOnIdle { pickerLaunchFailure = failure }
            openSingboxPicker()
            dismissImportError(R.string.singbox_file_import_failed)
            compose.runOnIdle { assertEquals(null, pendingRequest) }
            coVerify(exactly = 0) { model.onImportFromFile(any(), any(), any()) }
        }

        compose.runOnIdle { pickerLaunchFailure = null }
        chooseSingbox(null)
        coVerify(exactly = 0) { model.onImportFromFile(any(), any(), any()) }
        val valid = document("picker-retry")
        val content = "fixture://example.invalid/#Recovered"
        val cursor = displayName(valid, "recovered.txt")
        resolver.registerInputStreamSupplier(valid) { ByteArrayInputStream(content.toByteArray()) }
        chooseSingbox(valid)
        compose.waitUntil { imports.get() == 1 }
        coVerify(exactly = 1) { model.onImportFromFile(content, "recovered.txt", any()) }
        assertTrue(cursor.getCloseWasCalled())
        compose.onNodeWithText(app.getString(R.string.singbox_file_import_failed)).assertDoesNotExist()
    }

    @Test
    fun singboxShowsImportFailuresAndRemainsResponsiveWhileDocumentProviderIsBlocked() {
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState())
        val manualImport = mockk<SingboxManualImport>()
        val generation = AtomicLong(41)
        every { model.manualImport } returns manualImport
        every { manualImport.fileDialogGeneration() } answers { generation.get() }
        val imports = AtomicInteger()
        coEvery { model.onImportFromFile(any(), any(), any()) } answers {
            imports.incrementAndGet()
            Unit
        }
        every { model.state } returns state
        every { model.onShowAddMenu(any()) } answers {
            state.value = state.value.copy(showAddMenu = firstArg())
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme {
                    SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chainModel)
                }
            }
        }
        chooseSingbox(null)
        val denied = document("denied")
        resolver.registerInputStreamSupplier(denied) { throw SecurityException("expired") }
        chooseSingbox(denied)
        dismissImportError(R.string.singbox_file_import_failed)
        val large = document("oversized")
        val oversized = TrackedInput(ByteArray(2 * 1024 * 1024 + 1))
        resolver.registerInputStream(large, oversized)
        chooseSingbox(large)
        dismissImportError(R.string.singbox_file_import_too_large)
        assertTrue(oversized.closed)
        coVerify(exactly = 0) { model.onImportFromFile(any(), any(), any()) }

        val metadataFailure = document("expired-metadata")
        resolver.registerInputStreamSupplier(metadataFailure) {
            throw android.database.sqlite.SQLiteException("document provider unavailable")
        }
        chooseSingbox(metadataFailure)
        dismissImportError(R.string.singbox_file_import_failed)
        coVerify(exactly = 0) { model.onImportFromFile(any(), any(), any()) }

        val valid = document("opaque-1042")
        val nameCursor = displayName(valid, "Мои серверы.txt")
        val content = "fixture://example.invalid/#Север\nfixture://example.invalid/#南"
        val stream = TrackedInput(content.toByteArray())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        resolver.registerInputStreamSupplier(valid) {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "Document read blocked the UI" }
            stream
        }
        try {
            chooseSingbox(valid)
            compose.waitUntil { entered.count == 0L }
            compose.onNodeWithTag("singbox_add_button").assertIsDisplayed()
            assertEquals(0, imports.get())
            generation.set(42)
        } finally {
            release.countDown()
        }
        compose.waitUntil { imports.get() == 1 }
        assertTrue(stream.closed)
        assertTrue(nameCursor.getCloseWasCalled())
        coVerify(exactly = 1) { model.onImportFromFile(content, "Мои серверы.txt", 41L) }
    }

    @Test
    fun replacingAnImportInterruptsAndClosesTheOldProviderAndKeepsReadableFilesWithoutLabels() {
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState())
        every { model.state } returns state
        every { model.onShowAddMenu(any()) } answers {
            state.value = state.value.copy(showAddMenu = firstArg())
        }
        val received = AtomicInteger()
        coEvery { model.onImportFromFile(any(), any(), any()) } answers {
            received.incrementAndGet()
            Unit
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme {
                    SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chainModel)
                }
            }
        }

        val old = document("old")
        val entered = CountDownLatch(1)
        val interruptSeen = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val release = CountDownLatch(1)
        resolver.registerInputStream(
            old,
            object : InputStream() {
                override fun read(): Int {
                    entered.countDown()
                    try {
                        check(release.await(15, TimeUnit.SECONDS)) { "Timed out reading the old document" }
                    } catch (_: InterruptedException) {
                        interruptSeen.countDown()
                        throw InterruptedIOException("Previous document was replaced")
                    }
                    return -1
                }

                override fun close() = closed.countDown()
            },
        )
        try {
            chooseSingbox(old)
            compose.waitUntil { entered.count == 0L }
            for ((index, label) in listOf("", "  ", null).withIndex()) {
                val name = "readable-$index"
                val uri = document(name)
                resolver.registerInputStream(uri, "row-$index".byteInputStream())
                if (label == null) {
                    val unavailable = mockk<RoboCursor>(relaxed = true)
                    every { unavailable.moveToFirst() } throws SecurityException("optional display name unavailable")
                    resolver.setCursor(uri, unavailable)
                } else {
                    displayName(uri, label)
                }
                chooseSingbox(uri)
                compose.waitUntil { received.get() == index + 1 }
                coVerify(exactly = 1) { model.onImportFromFile("row-$index", name, any()) }
            }
            assertMetadataFreeImports(model, received)

            compose.waitUntil { interruptSeen.count == 0L && closed.count == 0L }
            compose.onNodeWithText(app.getString(R.string.singbox_file_import_failed)).assertDoesNotExist()
        } finally {
            release.countDown()
        }
        assertEquals(5, received.get())
    }

    private fun assertMetadataFreeImports(model: SingboxEngineSettingsViewModel, received: AtomicInteger) {
        val emptyMetadata = document("empty-metadata")
        val cursor = displayName(emptyMetadata, null)
        resolver.registerInputStream(emptyMetadata, "still readable".byteInputStream())
        chooseSingbox(emptyMetadata)
        compose.waitUntil { received.get() == 4 }
        assertTrue(cursor.getCloseWasCalled())
        coVerify(exactly = 1) { model.onImportFromFile("still readable", "empty-metadata", any()) }

        coEvery { model.onImportFromFile(any(), null, any()) } answers {
            received.incrementAndGet()
            Unit
        }
        val noPath = Uri.parse("content://ozero.fixture")
        resolver.registerInputStream(noPath, "readable without URI path".byteInputStream())
        chooseSingbox(noPath)
        compose.waitUntil { received.get() == 5 }
        coVerify(exactly = 1) { model.onImportFromFile("readable without URI path", null, any()) }
    }

    private fun dismissImportError(resource: Int) {
        val message = app.getString(resource)
        compose.waitUntil {
            compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText(app.getString(android.R.string.ok)).performClick()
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
