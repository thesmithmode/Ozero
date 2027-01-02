package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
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
class DesktopAppSubscriptionRefreshRecoveryTest {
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
    fun `successful refresh replaces cached profiles and clears stale selected server asynchronously`() {
        DesktopPreferencesStore().save(DesktopUserPreferences())
        val requests = AtomicInteger()
        val responseWritten = CountDownLatch(1)
        val server = startRefreshServer(requests, responseWritten)

        try {
            val (groupId, cachedProfile) = saveCachedSubscription(server.address.port)
            val preferencesStore = DesktopPreferencesStore()

            DesktopAppTestFixture(home).use { fixture ->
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
                    openSingboxSettings(settingsScroll)
                    toggleSingboxGroup(groupId)
                    settle()
                    onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG)
                        .performScrollToKey("profile:$groupId:${cachedProfile.id}")
                    onNodeWithText("Cached primary").assertIsDisplayed()
                    onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:$groupId")
                    onNodeWithText("Ошибка обновления: сервер вернул ошибку HTTP").assertIsDisplayed()
                    onNodeWithContentDescription("Обновить").performClick()
                    settle()
                    assertTrue(
                        responseWritten.await(5, TimeUnit.SECONDS),
                        "Manual refresh should finish its loopback response",
                    )
                    awaitRefresh {
                        DesktopSubscriptionStore().load().single().profiles.single().name == "FreshPrimary"
                    }
                    settle()
                    val freshId = DesktopSubscriptionStore().load().single().profiles.single().id
                    awaitRefresh {
                        val indexForKey = onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG)
                            .fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
                        runOnIdle { indexForKey("profile:$groupId:$freshId") >= 0 }
                    }
                    onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG)
                        .performScrollToKey("profile:$groupId:$freshId")
                    onNodeWithText("FreshPrimary").assertIsDisplayed()
                    onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:$groupId")
                    assertTrue(
                        onAllNodesWithText("сервер вернул ошибку HTTP", substring = true)
                            .fetchSemanticsNodes().isEmpty(),
                    )

                    val updatedGroup = DesktopSubscriptionStore().load().single()
                    assertEquals(listOf("FreshPrimary"), updatedGroup.profiles.map(DesktopSubscriptionProfile::name))
                    assertNotEquals(cachedProfile.id, updatedGroup.profiles.single().id)
                    assertEquals(null, updatedGroup.lastRefreshErrorCode)
                    assertEquals("singbox", preferencesStore.load().lastEngineId)
                    assertEquals(null, preferencesStore.load().singboxSelectionId)
                    assertEquals(1, requests.get())
                }
            }
        } finally {
            server.stop(0)
        }
    }

    private fun startRefreshServer(requests: AtomicInteger, responseWritten: CountDownLatch): HttpServer {
        val response = Base64.getEncoder().encodeToString(
            (
                "vless://00000000-0000-4000-8000-000000000000@fresh.example:443?" +
                    "encryption=none&security=tls&sni=fresh.example#FreshPrimary"
                ).toByteArray(),
        )
        val responseBytes = response.toByteArray()
        return HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/subscription") { exchange ->
                requests.incrementAndGet()
                try {
                    exchange.sendResponseHeaders(200, responseBytes.size.toLong())
                    exchange.responseBody.use { it.write(responseBytes) }
                } finally {
                    responseWritten.countDown()
                    exchange.close()
                }
            }
            start()
        }
    }

    private fun saveCachedSubscription(port: Int): Pair<String, DesktopSubscriptionProfile> {
        val groupId = DesktopSubscriptionStore.newGroupId()
        val cachedJson = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
             "outbounds":[{"type":"vless","server":"cached.example","server_port":443,
             "uuid":"00000000-0000-4000-8000-000000000000"}]}
        """.trimIndent()
        val cachedProfile = DesktopSubscriptionProfile(
            id = DesktopSubscriptionStore.profileId(groupId, cachedJson),
            name = "Cached primary",
            profileJson = cachedJson,
        )
        DesktopSubscriptionStore().save(
            listOf(
                DesktopSubscriptionGroup(
                    id = groupId,
                    name = "Local refresh source",
                    url = "http://127.0.0.1:$port/subscription",
                    autoUpdate = false,
                    lastUpdated = 1,
                    lastAttemptAt = 2,
                    lastRefreshErrorCode = "http",
                    serverCount = 1,
                    profiles = listOf(cachedProfile),
                ),
            ),
        )
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                lastEngineId = "singbox",
                manualEngineId = "SINGBOX",
                selectedServerId = "sb-${cachedProfile.id}",
            ),
        )
        return groupId to cachedProfile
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

    private fun ComposeUiTest.awaitRefresh(condition: () -> Boolean) {
        val started = System.nanoTime()
        val limit = TimeUnit.SECONDS.toNanos(10)
        val message = "Subscription refresh did not complete within 10 seconds"
        waitUntil(timeoutMillis = 10_000) {
            assertTrue(System.nanoTime() - started < limit, message)
            mainClock.advanceTimeBy(50)
            condition().also {
                assertTrue(System.nanoTime() - started < limit, message)
            }
        }
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }
}
