package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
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
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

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
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val requests = AtomicInteger()
        val responseWritten = CountDownLatch(1)
        val response = Base64.getEncoder().encodeToString(
            (
                "vless://00000000-0000-4000-8000-000000000000@fresh.example:443?" +
                    "encryption=none&security=tls&sni=fresh.example#FreshPrimary"
                ).toByteArray(),
        )
        val responseBytes = response.toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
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

        try {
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
                        url = "http://127.0.0.1:${server.address.port}/subscription",
                        autoUpdate = false,
                        lastUpdated = 1,
                        lastAttemptAt = 2,
                        lastRefreshErrorCode = "http",
                        serverCount = 1,
                        profiles = listOf(cachedProfile),
                    ),
                ),
            )
            val preferencesStore = DesktopPreferencesStore()
            preferencesStore.save(
                DesktopUserPreferences(
                    appMode = DesktopAppMode.EXPERT,
                    lastEngineId = "SINGBOX",
                    manualEngineId = "SINGBOX",
                    selectedServerId = "sb-${cachedProfile.id}",
                ),
            )

            DesktopAppTestFixture(home).use { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    setContent { fixture.Content() }
                    settle()
                    openSingboxSettings()
                    scrollTo(onNodeWithText("Cached primary")).assertIsDisplayed()
                    scrollTo(onNodeWithText("Сервер подписки вернул ошибку HTTP."))
                        .assertIsDisplayed()
                    onNodeWithText("Обновить").performClick()
                    assertTrue(
                        responseWritten.await(5, TimeUnit.SECONDS),
                        "Manual refresh should finish its loopback response",
                    )
                    awaitText("FreshPrimary")
                    scrollTo(onNodeWithText("FreshPrimary")).assertIsDisplayed()
                    assertTrue(
                        onAllNodesWithText("Сервер подписки вернул ошибку HTTP.")
                            .fetchSemanticsNodes().isEmpty(),
                    )

                    val updatedGroup = DesktopSubscriptionStore().load().single()
                    assertEquals(listOf("FreshPrimary"), updatedGroup.profiles.map(DesktopSubscriptionProfile::name))
                    assertNotEquals(cachedProfile.id, updatedGroup.profiles.single().id)
                    assertEquals(null, updatedGroup.lastRefreshErrorCode)
                    assertEquals(null, preferencesStore.load().lastEngineId)
                    assertEquals(null, preferencesStore.load().selectedServerId)
                    assertEquals(1, requests.get())
                }
            }
        } finally {
            server.stop(0)
        }
    }

    private fun ComposeUiTest.openSingboxSettings() {
        onAllNodesWithText("Настройки").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
        onAllNodesWithText("Sing-box").filterToOne(hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        settle()
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    private fun ComposeUiTest.awaitText(text: String) {
        val previousAutoAdvance = mainClock.autoAdvance
        mainClock.autoAdvance = true
        try {
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            mainClock.autoAdvance = previousAutoAdvance
        }
    }
}
