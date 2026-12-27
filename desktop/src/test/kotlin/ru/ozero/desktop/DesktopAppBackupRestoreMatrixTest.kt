package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
class DesktopAppBackupRestoreMatrixTest {
    @TempDir
    lateinit var home: Path

    private var originalHome: String? = null

    @BeforeEach
    fun isolateUserHome() {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it must be unset for an isolated app test")
        }
        originalHome = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
    }

    @AfterEach
    fun restoreUserHome() {
        originalHome?.let { System.setProperty("user.home", it) }
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `partial export omits credentials and restore leaves unselected preferences untouched`() {
        val archive = home.resolve("partial.ozbk")
        val categories = setOf(BackupCategory.BYEDPI, BackupCategory.MASQUE)
        val data = DesktopBackupData(
            DesktopUserPreferences(), emptyList(), fptnToken = "must-not-be-exported", categories = categories,
        )
        DesktopBackupArchive.write(archive, data, PASSWORD.toCharArray())
        val decoded = DesktopBackupArchive.read(archive, PASSWORD.toCharArray())
        assertEquals(categories, decoded.categories)
        assertEquals(null, decoded.fptnToken)
        val current = DesktopUserPreferences(ipv6Enabled = true)
        DesktopPreferencesStore().save(current)
        openBackupScreen(FakeBackupDialogLauncher(archive, PASSWORD.toCharArray())) {
            confirmBackupImport()
            waitForText(
                "Восстановлено: Профиль и транспорт WARP (MASQUE), Параметры и списки ByeDPI.",
            )
        }
        assertEquals(current, DesktopPreferencesStore().load())
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `valid archive restores preferences and clears supplied password`() {
        val archive = home.resolve("restore.ozbk")
        val expected = DesktopUserPreferences(autoConnect = true)
        DesktopBackupArchive.write(archive, DesktopBackupData(expected, emptyList()), PASSWORD.toCharArray())
        val launcher = FakeBackupDialogLauncher(archive, PASSWORD.toCharArray())
        DesktopPreferencesStore().save(DesktopUserPreferences())

        openBackupScreen(launcher) {
            confirmBackupImport()
            waitForText("Резервная копия восстановлена.")
        }

        assertEquals(expected, DesktopPreferencesStore().load())
        assertTrue(launcher.suppliedPassword!!.all { it == '\u0000' })
        assertEquals(1, launcher.chooseCalls)
        assertEquals(1, launcher.passwordCalls)
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `durable restore releases its original shutdown guard even after overrides change`() {
        val archive = home.resolve("owned-restore.ozbk")
        val expected = DesktopUserPreferences(autoConnect = true)
        DesktopBackupArchive.write(archive, DesktopBackupData(expected, emptyList()), PASSWORD.toCharArray())
        DesktopPreferencesStore().save(DesktopUserPreferences())
        val launcher = FakeBackupDialogLauncher(archive, PASSWORD.toCharArray())
        DesktopAppTestFixture(home, backupDialogLauncher = launcher).use { fixture ->
            val state = fixture.contentState()
            val job = SupervisorJob()
            state.coroutineScope = CoroutineScope(job + Dispatchers.Main)
            val original = fixture.backupRestoration
            val replacement = AtomicBoolean(false)
            try {
                SwingUtilities.invokeAndWait {
                    state.importDesktopBackupCategories(BackupCategory.standard)
                    assertTrue(original.get())
                    // The main-thread publication cannot complete until this
                    // exact UI owner replacement has returned to the EDT.
                    state.ui = state.ui.copy(backupRestoration = replacement)
                }
                awaitRealCompletion {
                    var pending = true
                    SwingUtilities.invokeAndWait { pending = state.desktopBackupBusy }
                    !pending
                }
                assertFalse(original.get(), "The exact restoration shutdown guard must be released")
                assertFalse(replacement.get())
                assertEquals(expected, DesktopPreferencesStore().load())
                assertTrue(launcher.suppliedPassword!!.all { it == '\u0000' })
            } finally {
                runBlocking { job.cancelAndJoin() }
            }
        }
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `wrong password preserves current preferences and reports failure`() {
        val archive = home.resolve("restore.ozbk")
        DesktopBackupArchive.write(
            archive,
            DesktopBackupData(DesktopUserPreferences(), emptyList()),
            PASSWORD.toCharArray(),
        )
        val current = DesktopUserPreferences(ipv6Enabled = true)
        DesktopPreferencesStore().save(current)
        val launcher = FakeBackupDialogLauncher(archive, WRONG_PASSWORD.toCharArray())

        openBackupScreen(launcher) {
            onNodeWithText("Импортировать настройки").performClick()
            waitForText("Не удалось восстановить копию. Проверьте файл и пароль.")
        }

        assertEquals(current, DesktopPreferencesStore().load())
        assertTrue(launcher.suppliedPassword!!.all { it == '\u0000' })
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `file and password cancellation leave settings untouched`() {
        val current = DesktopUserPreferences()
        DesktopPreferencesStore().save(current)
        val cancelledFile = FakeBackupDialogLauncher(file = null, password = PASSWORD.toCharArray())
        openBackupScreen(cancelledFile) {
            onNodeWithText("Импортировать настройки").performClick()
            mainClock.advanceTimeBy(100)
        }
        assertEquals(1, cancelledFile.chooseCalls)
        assertEquals(0, cancelledFile.passwordCalls)
        assertEquals(current, DesktopPreferencesStore().load())

        val cancelledPassword = FakeBackupDialogLauncher(home.resolve("unused.ozbk"), password = null)
        openBackupScreen(cancelledPassword) {
            onNodeWithText("Импортировать настройки").performClick()
            mainClock.advanceTimeBy(100)
        }
        assertEquals(1, cancelledPassword.chooseCalls)
        assertEquals(1, cancelledPassword.passwordCalls)
        assertEquals(current, DesktopPreferencesStore().load())
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `malformed archive reports failure and keeps settings`() {
        val malformed = home.resolve("malformed.ozbk")
        Files.write(malformed, byteArrayOf(1, 2, 3))
        val current = DesktopUserPreferences()
        DesktopPreferencesStore().save(current)

        openBackupScreen(FakeBackupDialogLauncher(malformed, PASSWORD.toCharArray())) {
            onNodeWithText("Импортировать настройки").performClick()
            waitForText("Не удалось восстановить копию. Проверьте файл и пароль.")
        }

        assertEquals(current, DesktopPreferencesStore().load())
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `onboarding import requires fresh consent and no automatic start`() {
        val archive = home.resolve("restore.ozbk")
        val archived = DesktopUserPreferences(
            autoConnect = true,
            urNetworkTermsAccepted = true,
            ipv6Enabled = true,
        )
        DesktopBackupArchive.write(archive, DesktopBackupData(archived, emptyList()), PASSWORD.toCharArray())
        val launcher = FakeBackupDialogLauncher(archive, PASSWORD.toCharArray())
        DesktopAppTestFixture(home, backupDialogLauncher = launcher).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content(initialOnboarding = true) }
                mainClock.advanceTimeBy(500)
                onNodeWithTag("power_disc").assertDoesNotExist()
                clickOnboardingButton("onboarding_next")
                waitForText("Зачем Ozero")
                clickOnboardingButton("onboarding_next")
                waitForText("Импортировать настройки")
                onNodeWithText("Импортировать настройки").performSemanticsAction(SemanticsActions.OnClick)
                waitForText("Что восстановить?")
                assertFalse(DesktopPreferencesStore().load().ipv6Enabled)
                assertFalse(fixture.backupRestoration.get())
                assertTrue(launcher.suppliedPassword!!.all { it.code == 0 })
                onNodeWithTag("backup_category_CORE").assertIsOn()
                onNodeWithTag("backup_category_GFVPN").assertIsNotEnabled()
                clickOnboardingButton("backup_category_confirm")
                waitForText("Резервная копия восстановлена.")
                clickOnboardingButton("onboarding_next")
                waitForText("Запрос необходимых разрешений")
                val finish = waitForButton("onboarding_finish")
                finish.performSemanticsAction(SemanticsActions.OnClick)
                mainClock.advanceTimeBy(500)
                onNodeWithTag("power_disc").assertIsDisplayed()
            }
        }
        assertEquals(
            archived.copy(autoConnect = false, urNetworkTermsAccepted = false),
            DesktopPreferencesStore().load(),
        )
        assertTrue(launcher.suppliedPassword!!.all { it == '\u0000' })
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `onboarding cancels a preview without writing and restores only the subsequent selection`() {
        val archive = home.resolve("partial.ozbk")
        val backup = DesktopBackupData(
            DesktopUserPreferences(ipv6Enabled = true),
            emptyList(),
            categories = setOf(BackupCategory.CORE, BackupCategory.MASQUE),
            masqueTransport = "H2",
        )
        DesktopBackupArchive.write(archive, backup, PASSWORD.toCharArray())
        val launcher = FakeBackupDialogLauncher(archive, PASSWORD.toCharArray())
        DesktopAppTestFixture(home, backupDialogLauncher = launcher).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content(initialOnboarding = true) }
                mainClock.advanceTimeBy(500)
                clickOnboardingButton("onboarding_next")
                waitForText("Зачем Ozero")
                clickOnboardingButton("onboarding_next")
                waitForText("Импортировать настройки")
                onNodeWithText("Импортировать настройки").performSemanticsAction(SemanticsActions.OnClick)
                waitForText("Что восстановить?")
                onNodeWithTag("backup_category_BYEDPI").assertIsNotEnabled()
                onNodeWithTag("backup_category_CORE").assertIsOn()
                onNodeWithTag("backup_category_MASQUE").assertIsOn()
                clickOnboardingButton("backup_category_MASQUE")
                clickOnboardingButton("backup_category_cancel")
                mainClock.advanceTimeBy(500)
                onNodeWithText("Что восстановить?").assertDoesNotExist()
                assertFalse(DesktopPreferencesStore().load().ipv6Enabled)
                assertEquals("AUTO", DesktopMasqueProfileStore().load().transport.name)
                onNodeWithText("Импортировать настройки").performSemanticsAction(SemanticsActions.OnClick)
                waitForText("Что восстановить?")
                assertEquals(2, launcher.chooseCalls)
                onNodeWithTag("backup_category_MASQUE").assertIsOn()
                clickOnboardingButton("backup_category_CORE")
                clickOnboardingButton("backup_category_confirm")
                waitForText("Восстановлено: Профиль и транспорт WARP (MASQUE).")
                assertFalse(DesktopPreferencesStore().load().ipv6Enabled)
                assertEquals("H2", DesktopMasqueProfileStore().load().transport.name)
                waitForButton("onboarding_next")
            }
        }
    }

    private fun ComposeUiTest.waitForButton(tag: String): SemanticsNodeInteraction {
        val matcher = hasTestTag(tag) and isEnabled()
        val button = onNode(matcher)
        waitUntil(timeoutMillis = 10_000) {
            mainClock.advanceTimeBy(100)
            onAllNodes(matcher).fetchSemanticsNodes().size == 1 && button.isDisplayed()
        }
        return button
    }

    private fun ComposeUiTest.clickOnboardingButton(tag: String) {
        waitForButton(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun ComposeUiTest.confirmBackupImport() {
        onNodeWithText("Импортировать настройки").performClick()
        waitForText("Что восстановить?")
        onNodeWithText("Продолжить").performClick()
    }

    private fun openBackupScreen(
        launcher: FakeBackupDialogLauncher,
        action: androidx.compose.ui.test.ComposeUiTest.() -> Unit,
    ) {
        DesktopAppTestFixture(home, backupDialogLauncher = launcher).use { fixture ->
            fixture.navigationState.openHomeDestination(SettingsDestination.Backup)
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content(settingsScrollState = LazyListState()) }
                mainClock.advanceTimeBy(500)
                waitForIdle()
                onNodeWithText("Импортировать настройки").assertIsDisplayed()
                val result = runCatching {
                    action()
                    waitForIdle()
                }
                val retirement = runCatching {
                    // Durable restore runs on real Dispatchers.IO, not the
                    // Compose test clock. Keep the composition and isolated
                    // home alive until the exact worker releases its guard.
                    awaitRealCompletion {
                        mainClock.advanceTimeBy(100)
                        waitForIdle()
                        !fixture.backupRestoration.get()
                    }
                }
                result.exceptionOrNull()?.let { failure ->
                    retirement.exceptionOrNull()?.let(failure::addSuppressed)
                    throw failure
                }
                retirement.getOrThrow()
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.waitForText(value: String) {
        awaitRealCompletion {
            mainClock.advanceTimeBy(100)
            waitForIdle()
            runCatching { onNodeWithText(value, substring = false).assertIsDisplayed() }.isSuccess
        }
        onNodeWithText(value, substring = false).assertIsDisplayed()
    }

    private fun awaitRealCompletion(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!condition()) {
            assertTrue(System.nanoTime() < deadline, "Desktop backup did not complete within the real deadline")
            Thread.sleep(20)
        }
    }

    private class FakeBackupDialogLauncher(
        private val file: Path?,
        private val password: CharArray?,
    ) : DesktopBackupDialogLauncher {
        var chooseCalls = 0
        var passwordCalls = 0
        var suppliedPassword: CharArray? = null

        override fun chooseBackupFile(save: Boolean): java.io.File? {
            chooseCalls++
            assertFalse(save)
            return file?.toFile()
        }

        override fun requestPassword(confirm: Boolean): CharArray? {
            passwordCalls++
            assertFalse(confirm)
            return password?.clone().also { suppliedPassword = it }
        }
    }

    private companion object {
        const val PASSWORD = "backup-test-password"
        const val WRONG_PASSWORD = "wrong-test-password"
    }
}
