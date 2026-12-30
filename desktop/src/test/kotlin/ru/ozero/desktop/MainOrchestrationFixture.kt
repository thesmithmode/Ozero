package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.settings.DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionGroup

@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@Timeout(120)
internal abstract class MainOrchestrationFixture {
    @TempDir
    lateinit var home: Path

    private var originalHome: String? = null
    private var activeLazyState: LazyListState? = null
    protected lateinit var renderedState: DesktopAppState
        private set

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
    ) = app(destination, fixture, afterDisposal = {}, scenario = scenario)

    protected fun app(
        destination: SettingsDestination? = null,
        fixture: DesktopAppTestFixture = DesktopAppTestFixture(home),
        afterDisposal: () -> Unit,
        scenario: ComposeUiTest.(DesktopAppTestFixture) -> Unit,
    ) {
        fixture.use {
            destination?.let(fixture.navigationState::openHomeDestination)
            val lazyState = LazyListState()
            var sessionJob: Job? = null
            try {
                withLazyState(lazyState) {
                    runComposeUiTest {
                        mainClock.autoAdvance = false
                        lateinit var data: CompositionData
                        setContent {
                            data = currentComposer.compositionData
                            fixture.Content(singboxSettingsScrollState = lazyState)
                        }
                        settle()
                        renderedState = runOnIdle { data.rememberedAppState() }
                        sessionJob = renderedState.coroutineScope.coroutineContext.job
                        scenario(fixture)
                    }
                }
            } finally {
                // Request cancellation before releasing any deliberately held fixture work.
                sessionJob?.cancel()
                try {
                    afterDisposal()
                } finally {
                    // Blocking operations must finish before this fixture's temporary home is removed.
                    sessionJob?.let(::retireDesktopAppTestScope)
                }
            }
        }
    }

    protected fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(500)
        waitForIdle()
    }

    protected fun ComposeUiTest.awaitState(
        timeoutMillis: Long = 10_000,
        timeSource: TimeSource = TimeSource.Monotonic,
        condition: () -> Boolean,
    ) {
        // Skiko 1.7.0 waitUntil builds a timeout message but keeps rendering instead of throwing.
        val deadline = timeSource.markNow() + timeoutMillis.milliseconds
        do {
            mainClock.advanceTimeBy(100)
            val satisfied = condition()
            if (deadline.hasPassedNow()) break
            if (satisfied) return
            Thread.sleep(10)
            waitForIdle()
        } while (!deadline.hasPassedNow())
        throw TimeoutException("Desktop state condition still not satisfied after $timeoutMillis ms")
    }

    protected fun ComposeUiTest.awaitMessage(text: String) {
        awaitState { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    protected fun ComposeUiTest.confirmBackupImport() {
        awaitState { onAllNodes(hasText("Импортировать настройки") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        click("Импортировать настройки")
        awaitMessage("Что восстановить?")
        click("Продолжить")
    }

    protected fun ComposeUiTest.confirmBackupExport() {
        awaitState {
            onAllNodes(hasText("Экспортировать настройки") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        click("Экспортировать настройки")
        awaitMessage("Что бэкапить?")
        click("Продолжить")
    }

    protected fun ComposeUiTest.click(text: String) = click(onNode(hasText(text) and hasClickAction()))

    protected fun ComposeUiTest.click(node: SemanticsNodeInteraction) {
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    protected fun withLazyState(state: LazyListState, scenario: () -> Unit) {
        check(activeLazyState == null)
        activeLazyState = state
        try {
            scenario()
        } finally {
            activeLazyState = null
        }
    }

    protected fun ComposeUiTest.scrollLazy(key: String, viewport: String = DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG) {
        onNodeWithTag(viewport).assertExists()
        val state = checkNotNull(activeLazyState)
        // Request actual list layout under the paused app clock rather than querying offscreen semantics.
        runOnIdle { state.requestScrollToItem(0) }
        mainClock.advanceTimeBy(100)
        val count = state.layoutInfo.totalItemsCount
        repeat(count) { index ->
            runOnIdle { state.requestScrollToItem(index) }
            mainClock.advanceTimeBy(100)
            if (state.layoutInfo.visibleItemsInfo.any { it.key == key }) {
                val item = state.layoutInfo.visibleItemsInfo.first { it.key == key }
                runOnIdle { state.requestScrollToItem(item.index) }
                settle()
                return
            }
        }
        error("Lazy settings item not found: $key")
    }

    protected fun ComposeUiTest.locateSingbox(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        val node = onNode(matcher)
        if (runCatching { node.assertIsDisplayed() }.isSuccess) return node
        val state = checkNotNull(activeLazyState)
        runOnIdle { state.requestScrollToItem(0) }
        mainClock.advanceTimeBy(100)
        repeat(100) {
            if (runCatching { node.assertIsDisplayed() }.isSuccess) return node
            if (!state.canScrollForward) return@repeat
            runOnIdle { state.dispatchRawDelta(200f) }
            mainClock.advanceTimeBy(16)
        }
        return node.assertIsDisplayed()
    }

    protected fun ComposeUiTest.singboxText(text: String) = locateSingbox(hasText(text))

    protected fun ComposeUiTest.dismissSingboxMenu() {
        val roots = onAllNodes(isRoot())
        roots[roots.fetchSemanticsNodes().lastIndex].performKeyInput {
            keyDown(Key.Escape)
            keyUp(Key.Escape)
        }
        settle()
    }

    protected fun ComposeUiTest.openSingboxAdd(label: String) {
        click(onNodeWithTag("singbox_add_button"))
        click(label)
    }

    protected fun ComposeUiTest.openSingboxMore(label: String) {
        click(onNodeWithTag("singbox_advanced_settings_button"))
        click(onNodeWithTag("singbox_advanced_more_button"))
        click(label)
    }

    protected fun ComposeUiTest.closeSingboxDialog() {
        click("Отмена")
        if (onAllNodes(hasTestTag("singbox_advanced_back")).fetchSemanticsNodes().isNotEmpty()) {
            click(onNodeWithTag("singbox_advanced_back"))
        }
    }

    protected fun ComposeUiTest.expandGroup(group: DesktopSubscriptionGroup) {
        click(locateSingbox(hasTestTag("singbox-group-toggle-${group.id}")))
    }

    protected fun ComposeUiTest.openGroupDetails(group: DesktopSubscriptionGroup) {
        click(groupAction(group, "Сведения"))
    }

    protected fun ComposeUiTest.groupAction(group: DesktopSubscriptionGroup, text: String): SemanticsNodeInteraction {
        scrollLazy("subscription:${group.id}")
        return when (text) {
            "Удалить" -> onNodeWithTag("singbox_delete_group_${group.id}")
            "Обновить" -> onNode(
                hasContentDescription(text) and hasClickAction() and
                    hasAnyAncestor(hasTestTag(DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX + group.id)),
            )
            else -> {
                click(onNodeWithTag("singbox-group-menu-${group.id}"))
                onNode(
                    hasText(
                        when (text) {
                            "↑" -> "Переместить вверх"
                            "↓" -> "Переместить вниз"
                            else -> text
                        },
                    ),
                )
            }
        }
    }

    protected fun ComposeUiTest.profileAction(
        group: DesktopSubscriptionGroup,
        profile: DesktopSubscriptionProfile,
        text: String,
    ): SemanticsNodeInteraction {
        return when {
            text == "Добавить в цепочку" -> {
                scrollLazy("chain")
                val add = onNodeWithTag("singbox_chain_add")
                if (runCatching { add.assertIsEnabled() }.isFailure) return add
                click(add)
                onNodeWithTag("singbox_chain_choice_${profile.id}")
            }
            text.startsWith("Узел ") -> {
                scrollLazy("chain")
                onNodeWithTag("desktop-singbox-chain-${profile.id}-remove")
            }
            else -> {
                scrollLazy("profile:${group.id}:${profile.id}")
                val tag = "$DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX${group.id}:${profile.id}"
                if (text == profile.name) onNode(hasTestTag(tag) and hasText(text)) else onNodeWithTag(tag)
            }
        }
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

/** Ensure this fixture's cancelled background writes have actually retired before its temporary home is removed. */
internal fun retireDesktopAppTestScope(job: Job) = runBlocking {
    withTimeout(10_000) { job.cancelAndJoin() }
}
