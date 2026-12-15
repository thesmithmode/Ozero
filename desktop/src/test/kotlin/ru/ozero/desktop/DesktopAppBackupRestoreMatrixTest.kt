package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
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
    fun `valid archive restores preferences and clears supplied password`() {
        val archive = home.resolve("restore.ozbk")
        val expected = DesktopUserPreferences(appMode = DesktopAppMode.EXPERT, autoConnect = true)
        DesktopBackupArchive.write(archive, DesktopBackupData(expected, emptyList()), PASSWORD.toCharArray())
        val launcher = FakeBackupDialogLauncher(archive, PASSWORD.toCharArray())
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.SIMPLE))

        openBackupScreen(launcher) {
            onNodeWithText("Импортировать настройки из зашифрованной копии").performClick()
            waitForText("Резервная копия восстановлена.")
        }

        assertEquals(expected, DesktopPreferencesStore().load())
        assertTrue(launcher.suppliedPassword!!.all { it == '\u0000' })
        assertEquals(1, launcher.chooseCalls)
        assertEquals(1, launcher.passwordCalls)
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `wrong password preserves current preferences and reports failure`() {
        val archive = home.resolve("restore.ozbk")
        DesktopBackupArchive.write(
            archive,
            DesktopBackupData(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT), emptyList()),
            PASSWORD.toCharArray(),
        )
        val current = DesktopUserPreferences(appMode = DesktopAppMode.SIMPLE, autoConnect = true)
        DesktopPreferencesStore().save(current)
        val launcher = FakeBackupDialogLauncher(archive, WRONG_PASSWORD.toCharArray())

        openBackupScreen(launcher) {
            onNodeWithText("Импортировать настройки из зашифрованной копии").performClick()
            waitForText("Не удалось восстановить копию. Проверьте файл и пароль.")
        }

        assertEquals(current, DesktopPreferencesStore().load())
        assertTrue(launcher.suppliedPassword!!.all { it == '\u0000' })
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `file and password cancellation leave settings untouched`() {
        val current = DesktopUserPreferences(appMode = DesktopAppMode.EXPERT)
        DesktopPreferencesStore().save(current)
        val cancelledFile = FakeBackupDialogLauncher(file = null, password = PASSWORD.toCharArray())
        openBackupScreen(cancelledFile) {
            onNodeWithText("Импортировать настройки из зашифрованной копии").performClick()
            mainClock.advanceTimeBy(100)
        }
        assertEquals(1, cancelledFile.chooseCalls)
        assertEquals(0, cancelledFile.passwordCalls)
        assertEquals(current, DesktopPreferencesStore().load())

        val cancelledPassword = FakeBackupDialogLauncher(home.resolve("unused.ozbk"), password = null)
        openBackupScreen(cancelledPassword) {
            onNodeWithText("Импортировать настройки из зашифрованной копии").performClick()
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
        val current = DesktopUserPreferences(appMode = DesktopAppMode.EXPERT)
        DesktopPreferencesStore().save(current)

        openBackupScreen(FakeBackupDialogLauncher(malformed, PASSWORD.toCharArray())) {
            onNodeWithText("Импортировать настройки из зашифрованной копии").performClick()
            waitForText("Не удалось восстановить копию. Проверьте файл и пароль.")
        }

        assertEquals(current, DesktopPreferencesStore().load())
    }

    @Test
    @Timeout(value = 240, unit = TimeUnit.SECONDS)
    fun `onboarding imports the mode but requires fresh consent and no automatic start`() {
        val archive = home.resolve("restore.ozbk")
        val archived = DesktopUserPreferences(
            appMode = DesktopAppMode.EXPERT,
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
                clickOnboardingButton("onboarding_import")
                waitForText("Резервная копия восстановлена.")
                clickOnboardingButton("onboarding_next")
                waitForText("Запрос необходимых разрешений")
                clickOnboardingButton("onboarding_next")
                val finish = waitForButton("onboarding_finish")
                onNodeWithTag("onboarding_mode_expert").assertIsDisplayed().assertIsSelected()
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

    private fun openBackupScreen(
        launcher: FakeBackupDialogLauncher,
        action: androidx.compose.ui.test.ComposeUiTest.() -> Unit,
    ) {
        DesktopAppTestFixture(home, backupDialogLauncher = launcher).use { fixture ->
            fixture.navigationState.openHomeDestination(SettingsDestination.Backup)
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content(settingsScrollState = ScrollState(0)) }
                mainClock.advanceTimeBy(500)
                waitForIdle()
                onNodeWithText("Импортировать настройки из зашифрованной копии").assertIsDisplayed()
                action()
                waitForIdle()
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.waitForText(value: String) {
        var attempts = 0
        while (attempts < 120) {
            mainClock.advanceTimeBy(100)
            waitForIdle()
            if (runCatching { onNodeWithText(value, substring = false).assertIsDisplayed() }.isSuccess) return
            attempts++
        }
        onNodeWithText(value).assertIsDisplayed()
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
