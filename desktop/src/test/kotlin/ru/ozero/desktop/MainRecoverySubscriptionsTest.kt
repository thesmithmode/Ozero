package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class MainRecoverySubscriptionsTest : MainOrchestrationFixture() {
    private lateinit var server: HttpServer
    private val store by lazy { DesktopSubscriptionStore() }
    private val preferences by lazy { DesktopPreferencesStore() }
    private val requests = AtomicInteger()
    private val requestHeaders = CopyOnWriteArrayList<Pair<String, String>>()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val responseAttempted = CountDownLatch(1)
    private val base get() = "http://127.0.0.1:${server.address.port}"

    @BeforeEach
    fun serveSubscriptions() {
        val link = "vless://00000000-0000-4000-8000-000000000000@fresh.example:443?" +
            "encryption=none&security=tls&sni=fresh.example#Replacement"
        val body = Base64.getEncoder().encode(link.toByteArray())
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                requests.incrementAndGet()
                requestHeaders +=
                    exchange.requestURI.path to exchange.requestHeaders.getFirst("Cache-Control").orEmpty()
                if (exchange.requestURI.path == "/wait") {
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                }
                if (exchange.requestURI.path == "/fail") {
                    exchange.sendResponseHeaders(503, -1)
                } else {
                    try {
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    } catch (failure: IOException) {
                        if (exchange.requestURI.path != "/wait") throw failure
                    }
                    responseAttempted.countDown()
                }
            }
        }
        server.start()
    }

    @AfterEach
    fun stopServer() {
        release.countDown()
        if (::server.isInitialized) server.stop(0)
    }

    private fun select(group: DesktopSubscriptionGroup): DesktopUserPreferences {
        val settings = DesktopUserPreferences(
            lastEngineId = "singbox",
            manualEngineId = "SINGBOX",
            selectedServerId = "sb-${group.profiles.first().id}",
        )
        preferences.save(settings)
        return settings
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `batch retry retains failed source data and clears only a replaced selection`(retain: Boolean) {
        val first = cachedSource("First").copy(url = "$base/fresh")
        val second = cachedSource("Second", 1).copy(url = "$base/fail")
        val original = listOf(first, second)
        store.save(original)
        val before = select(if (retain) second else first)
        app(SettingsDestination.Singbox) {
            blockWrites(DesktopPaths.current.subscriptions()) {
                click(onNodeWithTag("singbox_refresh_all_button"))
                awaitEditorMessage("Не удалось безопасно сохранить обновлённые подписки.")
            }
            assertEquals(original, store.load())
            assertEquals(before, preferences.load())
            click(onNodeWithTag("singbox_refresh_all_button"))
            awaitEditorMessage("Не удалось обновить подписок: 1 из 2.")
            val (fresh, failed) = awaitPublishedSubscriptions()
            expandGroup(fresh)
            profileAction(fresh, fresh.profiles.single(), "Replacement").assertExists()
            assertEquals(listOf("Replacement"), fresh.profiles.map { it.name })
            assertEquals(second.profiles, failed.profiles)
            assertEquals("http", failed.lastRefreshErrorCode)
            assertEquals(if (retain) before else before.copy(singboxSelectionId = null), preferences.load())
            assertEquals(6, requests.get())
            assertEquals(
                listOf("", "no-cache", "", "no-cache"),
                requestHeaders.filter { it.first == "/fresh" }.map { it.second },
            )
            assertEquals(listOf("", ""), requestHeaders.filter { it.first == "/fail" }.map { it.second })
        }
    }

    @Test
    fun `batch preference failure reports the stale selection without discarding the new cache`() {
        val group = cachedSource("Previous").copy(url = "$base/wait")
        store.save(listOf(group))
        val before = select(group)
        app(SettingsDestination.Singbox) {
            blockWrites(DesktopPaths.current.preferences()) {
                click(onNodeWithTag("singbox_refresh_all_button"))
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertEquals(group, store.load().single())
                release.countDown()
                awaitState {
                    renderedState.profileSaveError == "Обновите выбор sing-box: сервер из подписки изменился."
                }
                openSingboxMore("Локальный профиль")
                awaitMessage("Обновите выбор sing-box: сервер из подписки изменился.")
                closeSingboxDialog()
            }
            assertEquals(before, preferences.load())
            assertEquals("Replacement", store.load().single().profiles.single().name)
            val fresh = store.load().single()
            expandGroup(fresh)
            click(profileAction(fresh, fresh.profiles.single(), "Выбрать"))
            assertEquals("sb-${store.load().single().profiles.single().id}", preferences.load().singboxSelectionId)
        }
    }

    @Test
    fun `adding then replacing a selected source resets its selection and keeps the unrelated source`() {
        val cached = cachedSource("Stable").copy(url = "$base/fail")
        store.save(listOf(cached))
        app(SettingsDestination.Singbox) {
            openSingboxAdd("Добавить подписку")
            locateSingbox(hasSetTextAction() and hasText("Название")).performTextReplacement("New")
            settle()
            locateSingbox(hasSetTextAction() and hasText("URL подписки")).performTextReplacement("$base/fresh")
            settle()
            click(singboxText("Добавить подписку"))
            val saved = awaitPublishedSubscriptions().last()
            assertEquals("Replacement", saved.profiles.single().name)
            expandGroup(saved)
            profileAction(saved, saved.profiles.single(), "Replacement").assertExists()
            click(profileAction(saved, saved.profiles.single(), "Выбрать"))
            assertEquals("sb-${saved.profiles.single().id}", preferences.load().singboxSelectionId)
            click(groupAction(saved, "Изменить"))
            locateSingbox(hasSetTextAction() and hasText("$base/fresh")).performTextReplacement("$base/changed")
            settle()
            click(singboxText("Сохранить подписку"))
            val (unchanged, edited) = awaitPublishedSubscriptions()
            assertEquals(2, requests.get())
            assertEquals("Replacement", edited.profiles.single().name)
            assertNull(preferences.load().singboxSelectionId)
            assertEquals(cached, unchanged)
            assertEquals(saved.id, edited.id)
            assertEquals("$base/changed", edited.url)
        }
    }

    @Test
    fun `a failed single refresh retains both groups and the cached selection until retry`() {
        val cached = cachedSource("Original").copy(url = "$base/fresh")
        val unrelated = cachedSource("Other", 1).copy(url = "$base/fail")
        val saved = listOf(cached, unrelated)
        store.save(saved)
        val before = select(cached)
        app(SettingsDestination.Singbox) {
            blockWrites(DesktopPaths.current.subscriptions()) {
                click(groupAction(cached, "Обновить"))
                awaitEditorMessage("Не удалось безопасно сохранить обновлённую подписку.")
            }
            assertEquals(saved, store.load())
            assertEquals(before, preferences.load())
            click(groupAction(cached, "Обновить"))
            val fresh = awaitPublishedSubscriptions().first()
            assertEquals("Replacement", fresh.profiles.single().name)
            expandGroup(fresh)
            profileAction(fresh, fresh.profiles.single(), "Replacement").assertExists()
            assertEquals(unrelated, store.load().last())
            assertEquals(before.copy(singboxSelectionId = null), preferences.load())
            assertEquals(4, requests.get())
            assertEquals(listOf("", "no-cache", "", "no-cache"), requestHeaders.map { it.second })
            assertTrue(requestHeaders.all { it.first == "/fresh" })
        }
    }

    @Test
    fun `TLS retry waits for explicit confirmation and durable preferences before issuing a request`() {
        val group = cachedSource(
            "Local",
        ).copy(url = "$base/fresh", lastAttemptAt = 1, lastRefreshErrorCode = "tls_certificate")
        store.save(listOf(group))
        app(SettingsDestination.Singbox) {
            val review = "Повторить без проверки сертификата"
            val accept = "Доверять и повторить"
            openGroupDetails(group)
            click(onNodeWithText(review))
            click(
                onNode(
                    hasText("Отмена") and
                        hasAnyAncestor(hasAnyDescendant(hasText(accept))),
                ),
            )
            assertEquals(0, requests.get())
            assertEquals(group, store.load().single())
            blockWrites(DesktopPaths.current.subscriptions()) {
                click(onNodeWithText(review))
                click(accept)
                click("Отмена")
                awaitEditorMessage("Не удалось сохранить настройку TLS.")
            }
            assertEquals(0, requests.get())
            assertEquals(group, store.load().single())
            openGroupDetails(group)
            click(onNodeWithText(review))
            click(accept)
            click("Отмена")
            val fresh = awaitPublishedSubscriptions().single()
            assertEquals("Replacement", fresh.profiles.single().name)
            expandGroup(fresh)
            profileAction(fresh, fresh.profiles.single(), "Replacement").assertExists()
            assertTrue(fresh.allowInsecureTls)
            assertNull(fresh.lastRefreshErrorCode)
            assertEquals(2, requests.get())
            assertEquals(listOf("", "no-cache"), requestHeaders.map { it.second })
            assertTrue(requestHeaders.all { it.first == "/fresh" })
            openGroupDetails(fresh)
            onNodeWithText(review).assertDoesNotExist()
            click("Отмена")
        }
    }

    @Test
    fun `removal warns when saved chain cleanup fails after the source has been removed`() {
        val group = cachedSource("Selected").copy(url = "$base/fresh")
        store.save(listOf(group))
        val before = select(group).copy(singboxChainProfileIds = listOf(group.profiles.last().id))
        preferences.save(before)
        app(SettingsDestination.Singbox) {
            blockWrites(DesktopPaths.current.preferences()) {
                click(groupAction(group, "Удалить"))
                click(onNodeWithText("Удалить"))
                awaitEditorMessage("Не удалось очистить удалённые профили из цепочки sing-box.")
            }
            assertTrue(store.load().isEmpty())
            assertEquals(before, preferences.load())
        }
    }

    @Test
    fun `disposing the application cancels a late refresh before it can replace the selected source`() {
        val group = cachedSource("Pending").copy(url = "$base/wait")
        store.save(listOf(group))
        val before = select(group)
        try {
            app(SettingsDestination.Singbox, afterDisposal = { release.countDown() }) {
                click(groupAction(group, "Обновить"))
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertEquals(1L, responseAttempted.count)
            }
        } finally {
            release.countDown()
        }
        assertTrue(responseAttempted.await(5, TimeUnit.SECONDS))
        assertTrue(renderedState.coroutineScope.coroutineContext[kotlinx.coroutines.Job]!!.isCancelled)
        assertEquals(group, store.load().single())
        assertEquals(before, preferences.load())
    }

    private fun ComposeUiTest.awaitPublishedSubscriptions(): List<DesktopSubscriptionGroup> {
        awaitState { renderedState.refreshingSubscriptionId == null }
        settle()
        val saved = store.load()
        assertEquals(saved, renderedState.subscriptionGroups)
        return saved
    }

    private fun ComposeUiTest.awaitEditorMessage(text: String) {
        awaitMessage(text)
        onNodeWithText(text).assertIsDisplayed()
    }
}
