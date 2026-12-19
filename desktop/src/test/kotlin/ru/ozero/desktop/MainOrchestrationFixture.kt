package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

@OptIn(ExperimentalTestApi::class)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@Timeout(120)
internal abstract class MainOrchestrationFixture {
    @TempDir
    lateinit var home: Path

    private var originalHome: String? = null

    @BeforeEach
    fun isolateHome() {
        listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA").forEach {
            assumeTrue(System.getenv(it).isNullOrBlank(), "$it redirects desktop stores outside the temporary home")
        }
        originalHome = System.setProperty("user.home", home.toString())
    }

    @AfterEach
    fun restoreHome() {
        if (System.getProperty("user.home") == home.toString()) {
            originalHome?.let { System.setProperty("user.home", it) } ?: System.clearProperty("user.home")
        }
    }

    protected fun app(
        destination: SettingsDestination? = null,
        fixture: DesktopAppTestFixture = DesktopAppTestFixture(home),
        scenario: ComposeUiTest.(DesktopAppTestFixture) -> Unit,
    ) {
        fixture.use {
            destination?.let(fixture.navigationState::openHomeDestination)
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { fixture.Content() }
                settle()
                scenario(fixture)
            }
        }
    }

    protected fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(500)
        waitForIdle()
    }

    protected fun ComposeUiTest.awaitState(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) {
            mainClock.advanceTimeBy(100)
            condition()
        }
    }

    protected fun ComposeUiTest.awaitMessage(text: String) {
        awaitState { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    protected fun ComposeUiTest.confirmBackupImport() {
        click("Импортировать настройки из зашифрованной копии")
        awaitMessage("Заменить текущие настройки?")
        click("Продолжить импорт")
    }

    protected fun ComposeUiTest.click(text: String) = click(onNode(hasText(text) and hasClickAction()))

    protected fun ComposeUiTest.click(node: SemanticsNodeInteraction) {
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    protected fun blockWrites(path: Path, action: () -> Unit) {
        require(path.startsWith(home))
        val original = path.resolveSibling("${path.fileName}.original")
        if (Files.exists(path)) Files.move(path, original)
        try {
            Files.createDirectories(path)
            Files.writeString(path.resolve("blocker"), "occupied")
            action()
        } finally {
            Files.deleteIfExists(path.resolve("blocker"))
            Files.deleteIfExists(path)
            if (Files.exists(original)) Files.move(original, path)
        }
    }
}
