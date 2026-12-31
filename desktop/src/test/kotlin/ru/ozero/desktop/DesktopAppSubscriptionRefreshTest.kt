package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.toggleSingboxGroup

@OptIn(ExperimentalTestApi::class)
class DesktopAppSubscriptionRefreshTest {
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
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `failed auto refresh reports the failure and preserves cached profile`() {
        DesktopPreferencesStore().save(DesktopUserPreferences())
        val requests = AtomicInteger()
        val attempted = CountDownLatch(1)
        val server = localSubscriptionServer(503, requests, attempted)
        try {
            val cached = seedSubscription(
                url = "http://127.0.0.1:${server.address.port}/subscription",
                autoUpdate = true,
            )
            withApp { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    val settingsScroll = LazyListState()
                    val singboxScroll = LazyListState()
                    setContent {
                        fixture.Content(
                            settingsScrollState = settingsScroll,
                            singboxSettingsScrollState = singboxScroll,
                        )
                    }
                    settle()
                    assertTrue(attempted.await(5, TimeUnit.SECONDS), "Automatic refresh should reach loopback server")
                    openSingboxSettings(settingsScroll)
                    scrollToSubscription(cached.id)
                    toggleSingboxGroup(cached.id)
                    settle()
                    awaitText("Ошибка обновления: сервер вернул ошибку HTTP")
                    onNodeWithText("Ошибка обновления: сервер вернул ошибку HTTP").assertIsDisplayed()
                    onNodeWithTag("singbox-group-menu-${cached.id}").performClick()
                    settle()
                    onNodeWithText("Сведения").assertIsDisplayed().performClick()
                    settle()
                    onNodeWithText("Показаны данные предыдущей загрузки: обновить серверы не удалось.")
                        .assertIsDisplayed()
                    onNodeWithText("Отмена").performClick()
                    scrollToProfile(cached)
                    onNodeWithText("Cached primary").assertIsDisplayed()
                }
            }
            val saved = DesktopSubscriptionStore().load().single()
            assertEquals(cached.profiles, saved.profiles)
            assertEquals(1, saved.serverCount)
            assertEquals("http", saved.lastRefreshErrorCode)
            assertTrue(saved.lastAttemptAt > 0)
        } finally {
            server.stop(0)
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `disabled auto refresh keeps the cached profile without a request`() {
        DesktopPreferencesStore().save(DesktopUserPreferences())
        val requests = AtomicInteger()
        val unexpectedRequest = CountDownLatch(1)
        val server = localSubscriptionServer(503, requests, unexpectedRequest)
        try {
            val cached = seedSubscription(
                url = "http://127.0.0.1:${server.address.port}/subscription",
                autoUpdate = false,
            )
            withApp { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    val settingsScroll = LazyListState()
                    val singboxScroll = LazyListState()
                    setContent {
                        fixture.Content(
                            settingsScrollState = settingsScroll,
                            singboxSettingsScrollState = singboxScroll,
                        )
                    }
                    settle()
                    assertTrue(!unexpectedRequest.await(250, TimeUnit.MILLISECONDS))
                    openSingboxSettings(settingsScroll)
                    toggleSingboxGroup(cached.id)
                    settle()
                    scrollToProfile(cached)
                    onNodeWithText("Cached primary").assertIsDisplayed()
                    assertTrue(
                        onAllNodesWithText("сервер вернул ошибку HTTP", substring = true)
                            .fetchSemanticsNodes().isEmpty(),
                    )
                }
            }
            assertEquals(0, requests.get())
            val saved = DesktopSubscriptionStore().load().single()
            assertEquals(cached, saved)
        } finally {
            server.stop(0)
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `manual refresh remains available with auto update disabled and retains cached profile`() {
        DesktopPreferencesStore().save(DesktopUserPreferences())
        val requests = AtomicInteger()
        val attempted = CountDownLatch(1)
        val server = localSubscriptionServer(503, requests, attempted)
        try {
            val cached = seedSubscription(
                url = "http://127.0.0.1:${server.address.port}/subscription",
                autoUpdate = false,
            )
            withApp { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    val settingsScroll = LazyListState()
                    val singboxScroll = LazyListState()
                    setContent {
                        fixture.Content(
                            settingsScrollState = settingsScroll,
                            singboxSettingsScrollState = singboxScroll,
                        )
                    }
                    settle()
                    assertTrue(!attempted.await(250, TimeUnit.MILLISECONDS))
                    openSingboxSettings(settingsScroll)
                    scrollToSubscription(cached.id)
                    toggleSingboxGroup(cached.id)
                    settle()
                    onNodeWithContentDescription("Обновить").assertIsDisplayed().performClick()
                    settle()
                    assertTrue(attempted.await(5, TimeUnit.SECONDS), "Manual refresh should reach loopback server")
                    awaitText("Ошибка обновления: сервер вернул ошибку HTTP")
                    assertEquals("http", DesktopSubscriptionStore().load().single().lastRefreshErrorCode)
                    scrollToProfile(cached)
                    onNodeWithText("Cached primary").assertIsDisplayed()
                }
            }
            val saved = DesktopSubscriptionStore().load().single()
            assertEquals(cached.profiles, saved.profiles)
            assertEquals("http", saved.lastRefreshErrorCode)
            assertEquals(1, requests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `toolbar cancels an outstanding manual request and keeps the saved subscription`() {
        DesktopPreferencesStore().save(DesktopUserPreferences())
        val requests = AtomicInteger()
        val attempted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = localSubscriptionServer(503, requests, attempted, release)
        try {
            val cached = seedSubscription("http://127.0.0.1:${server.address.port}/subscription", autoUpdate = false)
            withApp { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    val settingsScroll = LazyListState()
                    val singboxScroll = LazyListState()
                    setContent {
                        fixture.Content(
                            settingsScrollState = settingsScroll, singboxSettingsScrollState = singboxScroll,
                        )
                    }
                    settle()
                    openSingboxSettings(settingsScroll)
                    onNodeWithTag("singbox_refresh_all_button").performClick()
                    settle()
                    assertTrue(attempted.await(5, TimeUnit.SECONDS))
                    onNodeWithTag("singbox_cancel_refresh_button").assertIsDisplayed().performClick()
                    settle()
                    onNodeWithTag("singbox_refresh_all_button").assertIsDisplayed()
                    release.countDown()
                    toggleSingboxGroup(cached.id)
                    settle()
                    scrollToProfile(cached)
                    onNodeWithText("Cached primary").assertIsDisplayed()
                }
            }
            assertEquals(1, requests.get())
            assertEquals(cached, DesktopSubscriptionStore().load().single())
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    private fun localSubscriptionServer(
        statusCode: Int,
        requests: AtomicInteger,
        requestLatch: CountDownLatch? = null,
        release: CountDownLatch? = null,
    ): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/subscription") { exchange ->
                requests.incrementAndGet()
                requestLatch?.countDown()
                release?.await(15, TimeUnit.SECONDS)
                exchange.sendResponseHeaders(statusCode, -1)
                exchange.close()
            }
            start()
        }

    private fun seedSubscription(url: String, autoUpdate: Boolean): DesktopSubscriptionGroup {
        val groupId = DesktopSubscriptionStore.newGroupId()
        val profileJson = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
             "outbounds":[{"type":"vless","server":"node.example","server_port":443,
             "uuid":"00000000-0000-4000-8000-000000000000"}]}
        """.trimIndent()
        val group = DesktopSubscriptionGroup(
            id = groupId,
            name = "Cached local source",
            url = url,
            autoUpdate = autoUpdate,
            lastUpdated = 1,
            serverCount = 1,
            profiles = listOf(
                DesktopSubscriptionProfile(
                    id = DesktopSubscriptionStore.profileId(groupId, profileJson),
                    name = "Cached primary",
                    profileJson = profileJson,
                ),
            ),
        )
        DesktopSubscriptionStore().save(listOf(group))
        return group
    }

    private fun withApp(content: (DesktopAppTestFixture) -> Unit) {
        DesktopAppTestFixture(home).use(content)
    }

    private fun ComposeUiTest.openSingboxSettings(settingsScroll: LazyListState) {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        scrollSettingsPageToTarget(settingsScroll, DesktopSettingsNavTestTags.SINGBOX)
        onNodeWithTag(DesktopSettingsNavTestTags.SINGBOX)
            .assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun ComposeUiTest.scrollToSubscription(id: String) {
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:$id")
    }

    private fun ComposeUiTest.scrollToProfile(group: DesktopSubscriptionGroup) {
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG)
            .performScrollToKey("profile:${group.id}:${group.profiles.single().id}")
    }

    private fun ComposeUiTest.awaitText(text: String) {
        waitUntil(timeoutMillis = 10_000) {
            mainClock.advanceTimeByFrame()
            onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
