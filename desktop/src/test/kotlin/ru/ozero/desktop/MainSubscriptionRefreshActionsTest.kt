package ru.ozero.desktop

import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.AUTO_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.dueDesktopSubscriptions

internal class MainSubscriptionRefreshActionsTest : MainDesktopActionFixture() {
    private val source = cachedSource("Source")
    private val other = cachedSource("Other", 1)
    private val requests = CopyOnWriteArrayList<String>()
    private val calls = CopyOnWriteArrayList<Call>()
    private val insecureRequests = CopyOnWriteArrayList<String>()
    private lateinit var offline: DesktopSubscriptionClient

    override fun createSubscriptionClient() = offline

    @Test
    fun `single refresh error follows language and retains its safe type`() {
        with(desktop) {
            val failed = source.copy(url = "https://source.example/fail")
            subscriptionGroups = listOf(failed)
            subscriptionStore.save(subscriptionGroups)
            userPreferences = userPreferences.copy(languageTag = "ru")
            SwingUtilities.invokeAndWait { refreshSubscription(failed.id, null) }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals("Ошибка обновления: сервер вернул ошибку HTTP", subscriptionError)
            assertEquals("http", subscriptionGroups.single().lastRefreshErrorCode)
            userPreferences = userPreferences.copy(languageTag = "en")
            assertEquals("Refresh error: server returned an HTTP error", subscriptionError)
        }
    }

    @Test
    fun `automatic refresh reports only to diagnostics and clears that report on recovery`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "en")
            val failed = source.copy(url = "https://source.example/fail")
            subscriptionGroups = listOf(failed, other)
            subscriptionStore.save(subscriptionGroups)
            SwingUtilities.invokeAndWait { refreshSubscriptionBatch(subscriptionGroups, AUTO_SUBSCRIPTIONS_REFRESH_ID) }
            awaitUi { refreshingSubscriptionId == null }
            assertNull(subscriptionError)
            assertEquals("http", subscriptionGroups.first().lastRefreshErrorCode)
            assertEquals("Could not automatically refresh 1 of 2 subscriptions.", backgroundRefreshError.value)
            subscriptionError = "Manual result"
            SwingUtilities.invokeAndWait {
                refreshSubscriptionBatch(listOf(subscriptionGroups.last()), AUTO_SUBSCRIPTIONS_REFRESH_ID)
            }
            awaitUi { refreshingSubscriptionId == null }
            assertNull(backgroundRefreshError.value)
            assertEquals("Manual result", subscriptionError)
        }
    }

    @Test
    fun `automatic refresh preserves existing profile error when selection cannot be saved`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            selectSubscriptionProfile(source.profiles.last())
            profileSaveError = "Existing error"
            blockWrites(DesktopPaths.current.preferences()) {
                SwingUtilities.invokeAndWait { refreshSubscriptionBatch(listOf(source), AUTO_SUBSCRIPTIONS_REFRESH_ID) }
                awaitUi { refreshingSubscriptionId == null }
            }
            assertEquals("Existing error", profileSaveError)
            assertTrue(!backgroundRefreshError.value.isNullOrBlank())
            assertEquals("Replacement", subscriptionGroups.first().profiles.single().name)
        }
    }

    private var requestEntered = CountDownLatch(1)

    @Volatile
    private var responseBody = ByteArray(0)

    @Volatile
    private var releaseResponse: CountDownLatch? = null

    @BeforeEach
    fun installOfflineClient() {
        val link = "vless://00000000-0000-4000-8000-000000000000@fresh.example:443?" +
            "encryption=none&security=tls&sni=fresh.example#Replacement"
        responseBody = Base64.getEncoder().encode(link.toByteArray())
        fun transport(insecure: Boolean) = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url.toString()
            if (insecure) insecureRequests += request.url.toString()
            val gate = releaseResponse
            calls += chain.call()
            requestEntered.countDown()
            check(gate?.await(10, TimeUnit.SECONDS) != false)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(if (request.url.encodedPath == "/fail") 503 else 200)
                .message("Offline")
                .body(
                    when (request.url.encodedPath) {
                        "/malformed" -> "not a subscription".toByteArray()
                        "/large" -> ByteArray(8 * 1024 * 1024 + 1) { 'x'.code.toByte() }
                        else -> responseBody
                    }.toResponseBody(),
                )
                .build()
        }.build()
        offline = DesktopSubscriptionClient(transport(false), transport(true))
        assertSame(offline, desktop.subscriptionClient)
        desktop.subscriptionGroups = listOf(source, other)
        desktop.subscriptionStore.save(desktop.subscriptionGroups)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a different transport or key retains the saved chain name without substituting a route`(transport: Boolean) {
        with(desktop) {
            fun refresh() {
                SwingUtilities.invokeAndWait { refreshSubscription(source.id, null) }
                awaitUi { refreshingSubscriptionId == null }
            }
            refresh()
            val original = responseBody
            val hop = subscriptionStore.load().first().profiles.single()
            selectSubscriptionProfile(other.profiles.first())
            changeSingboxChainMember(hop.id, true)
            assertEquals(listOf(hop.id), preferencesStore.load().singboxChainProfileIds)
            val link = Base64.getDecoder().decode(original).decodeToString()
            val changed = if (transport) {
                link.replace("#", "&type=ws&path=%2Fsocket#")
            } else {
                link.replace("00000000-", "11111111-")
            }
            responseBody = Base64.getEncoder().encode(changed.toByteArray())
            repeat(2) {
                SwingUtilities.invokeAndWait {
                    refreshSubscriptionBatch(listOf(subscriptionGroups.first()), AUTO_SUBSCRIPTIONS_REFRESH_ID)
                }
                awaitUi { refreshingSubscriptionId == null }
                val saved = subscriptionStore.load().first()
                assertEquals(hop.name, saved.profiles.single().name)
                assertTrue(saved.profiles.single().id != hop.id)
                assertEquals(mapOf(hop.id to "Replacement"), saved.unavailableChainNames)
                assertEquals(listOf(hop.id), preferencesStore.load().singboxChainProfileIds)
                assertTrue(resolveConfiguredSingbox().isFailure)
            }
            responseBody = original
            refresh()
            assertTrue(subscriptionStore.load().first().unavailableChainNames.isEmpty())
            changeSingboxChainMember(hop.id, add = false, missingSnapshot = listOf(hop.id))
            assertEquals(listOf(hop.id), preferencesStore.load().singboxChainProfileIds)
            assertTrue(resolveConfiguredSingbox().isSuccess)
        }
    }

    @Test
    fun `automatic refresh never exposes manual cancellation`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                refreshSubscriptionBatch(subscriptionGroups, AUTO_SUBSCRIPTIONS_REFRESH_ID)
                assertEquals(AUTO_SUBSCRIPTIONS_REFRESH_ID, refreshingSubscriptionId)
                assertNull(cancelSubscriptionRefresh)
            }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals(2, calls.size)
            assertTrue(calls.none { it.isCanceled() })
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `manual cancellation closes every blocked call and a late response cannot replace a retry`(batch: Boolean) {
        with(desktop) {
            val initial = listOf(source, other.copy(url = "https://other.example/list"))
            subscriptionGroups = initial
            subscriptionStore.save(initial)
            selectSubscriptionProfile(source.profiles.last())
            val selected = userPreferences
            val blocked = CountDownLatch(1)
            val retry = CountDownLatch(1)
            val count = if (batch) 2 else 1
            requestEntered = CountDownLatch(count)
            releaseResponse = blocked
            fun start() = if (batch) refreshAllSubscriptions() else refreshSubscription(source.id, null)
            try {
                SwingUtilities.invokeAndWait { start() }
                assertTrue(requestEntered.await(5, TimeUnit.SECONDS))
                val oldJob = checkNotNull(subscriptionRefreshJob)
                val cancel = checkNotNull(cancelSubscriptionRefresh)
                requestEntered = CountDownLatch(count)
                releaseResponse = retry
                SwingUtilities.invokeAndWait {
                    subscriptionCatalogCommitting = true
                    assertNull(cancelSubscriptionRefresh)
                    cancel()
                    assertTrue(oldJob.isActive)
                    subscriptionCatalogCommitting = false
                    cancel()
                    assertNull(refreshingSubscriptionId)
                    assertNull(cancelSubscriptionRefresh)
                    assertEquals(count, calls.count { it.isCanceled() })
                    start()
                    cancel()
                }
                assertTrue(requestEntered.await(5, TimeUnit.SECONDS))
                val retryJob = checkNotNull(subscriptionRefreshJob)
                blocked.countDown()
                runBlocking { withTimeout(5_000) { oldJob.join() } }
                assertTrue(oldJob.isCancelled)
                assertTrue(retryJob.isActive)
                assertSame(retryJob, subscriptionRefreshJob)
                assertEquals(count * 2, calls.size)
                assertTrue(calls.drop(count).none { it.isCanceled() })
                assertEquals(initial, subscriptionGroups)
                assertEquals(initial, subscriptionStore.load())
                assertEquals(selected, preferencesStore.load())
                assertNull(subscriptionError)
                assertTrue(unpersistedSubscriptionAttempts.isEmpty())
            } finally {
                blocked.countDown()
                retry.countDown()
            }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals("Replacement", subscriptionStore.load().first().profiles.single().name)
            assertNull(subscriptionRefreshJob)
        }
    }

    @Test
    fun `nine automatic sources isolate failed malformed and oversized responses`() {
        with(desktop) {
            val groups = (0 until 9).map { index ->
                val path = when (index) {
                    0 -> "fail"
                    1 -> "malformed"
                    2 -> "large"
                    else -> "good$index"
                }
                cachedSource("Source $index", index).copy(
                    url = "https://source$index.example/$path", autoUpdate = true, lastUpdated = 0,
                )
            }
            subscriptionGroups = groups
            subscriptionStore.save(groups)
            val pinned = groups[0].profiles.first()
            userPreferences = userPreferences.copy(
                singboxSelectionId = "sb-${pinned.id}", singboxPinnedProfileId = pinned.id,
            )
            preferencesStore.save(userPreferences)
            SwingUtilities.invokeAndWait { refreshSubscriptionBatch(groups, AUTO_SUBSCRIPTIONS_REFRESH_ID) }
            awaitUi { refreshingSubscriptionId == null }

            assertNull(subscriptionError)
            val saved = subscriptionStore.load()
            assertEquals(groups.take(3).map { it.profiles }, saved.take(3).map { it.profiles })
            assertEquals(listOf("http", "no_profiles", "body_too_large"), saved.take(3).map { it.lastRefreshErrorCode })
            assertTrue(saved.drop(3).all { it.profiles.single().name == "Replacement" })
            assertEquals("sb-${pinned.id}", preferencesStore.load().singboxSelectionId)
            assertEquals(pinned.id, preferencesStore.load().singboxPinnedProfileId)
            assertTrue(dueDesktopSubscriptions(saved, System.currentTimeMillis() + 60_000).isEmpty())
        }
    }

    @Test
    fun `missing pinned profile can be unpinned without selecting another profile`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                singboxPinnedProfileId = "missing",
                singboxSelectionId = "sb-missing",
            )
            preferencesStore.save(userPreferences)
            SwingUtilities.invokeAndWait { unpinSingboxProfile("missing") }
            assertNull(userPreferences.singboxPinnedProfileId)
            assertEquals("sb-missing", userPreferences.singboxSelectionId)
            assertNull(preferencesStore.load().singboxPinnedProfileId)
        }
    }

    @Test
    fun `country selection replaces all exclusions together`() {
        with(desktop) {
            userPreferences = userPreferences.copy(singboxExcludedCountriesByGroup = mapOf(source.id to setOf("DE")))
            preferencesStore.save(userPreferences)
            SwingUtilities.invokeAndWait { setSingboxExcludedCountries(source.id, setOf("FR", "IT")) }
            assertEquals(setOf("FR", "IT"), userPreferences.singboxExcludedCountriesByGroup[source.id])
            assertEquals(setOf("FR", "IT"), preferencesStore.load().singboxExcludedCountriesByGroup[source.id])
        }
    }

    @Test
    fun `only current certificate failure consent persists and starts an insecure retry`() {
        with(desktop) {
            val failed = source.copy(lastRefreshErrorCode = "tls_certificate")
            subscriptionGroups = listOf(failed, other)
            subscriptionStore.save(subscriptionGroups)
            SwingUtilities.invokeAndWait { allowInsecureTlsRetry(failed) }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals(listOf(source.url), requests.toList())
            assertEquals(listOf(source.url), insecureRequests.toList())
            val refreshed = subscriptionStore.load().first()
            assertTrue(refreshed.allowInsecureTls)
            assertNull(refreshed.lastRefreshErrorCode)
            assertEquals("Replacement", refreshed.profiles.single().name)
            assertEquals(other, subscriptionGroups.last())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `refresh keeps the current manual selection and chain beyond the capped provider order`(batch: Boolean) {
        fun links(prefix: String) = (1..50).joinToString("\n") { index ->
            "vless://00000000-0000-4000-8000-000000000000@$prefix$index.example:443?" +
                "encryption=none&security=tls&sni=$prefix$index.example#$prefix$index"
        }
        val oldLinks = links("old")
        responseBody = Base64.getEncoder().encode(oldLinks.toByteArray())
        with(desktop) {
            val initial = subscriptionClient.refresh(source.copy(profiles = emptyList()))
            val last = initial.profiles.last()
            val chainMember = initial.profiles[48]
            subscriptionGroups = listOf(initial, other)
            subscriptionStore.save(subscriptionGroups)
            SwingUtilities.invokeAndWait {
                selectSubscriptionProfile(if (batch) initial.profiles.first() else last)
                changeSingboxChainMember(chainMember.id, add = true)
            }
            responseBody = Base64.getEncoder().encode((links("fresh") + "\n" + oldLinks).toByteArray())
            requestEntered = CountDownLatch(1)
            val release = CountDownLatch(1)
            releaseResponse = release
            try {
                SwingUtilities.invokeAndWait {
                    if (batch) {
                        refreshSubscriptionBatch(listOf(initial), "batch")
                    } else {
                        refreshSubscription(initial.id, null)
                    }
                }
                assertTrue(requestEntered.await(5, TimeUnit.SECONDS))
                if (batch) SwingUtilities.invokeAndWait { selectSubscriptionProfile(last) }
            } finally {
                release.countDown()
            }
            awaitUi { refreshingSubscriptionId == null }
            val refreshed = subscriptionGroups.first()
            assertEquals(50, refreshed.profiles.size)
            assertTrue(refreshed.serverCount > refreshed.profiles.size)
            assertTrue(refreshed.profiles.any { it.id == last.id })
            assertTrue(refreshed.profiles.any { it.id == chainMember.id })
            assertEquals(48, refreshed.profiles.count { it.name.startsWith("fresh") })
            assertEquals(last.id, selectedSubscriptionProfileId)
            assertEquals(last.profileJson, profile?.sourceJson)
            assertEquals(listOf(chainMember.id), userPreferences.singboxChainProfileIds)
            assertEquals(subscriptionGroups, subscriptionStore.load())
            assertNull(subscriptionError)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a single refresh replaces the selected cache even when the stale preference cannot be reset`(
        blocked: Boolean,
    ) {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val selected = source.profiles.last()
            selectSubscriptionProfile(selected)
            val original = userPreferences
            fun refresh() {
                refreshSubscription(source.id, false)
                awaitUi { refreshingSubscriptionId == null }
            }
            if (blocked) {
                blockWrites(DesktopPaths.current.preferences()) { refresh() }
                assertEquals("Обновите выбор sing-box: сервер из подписки изменился.", profileSaveError)
                assertEquals(original, userPreferences)
            } else {
                refresh()
                assertNull(profileSaveError)
                assertEquals(original.copy(singboxSelectionId = null), userPreferences)
            }
            assertEquals(userPreferences, preferencesStore.load())
            assertEquals(listOf(source.url), requests.toList())
            assertNull(subscriptionError)
            assertNull(profile)
            assertEquals("Replacement", subscriptionGroups.first().profiles.single().name)
            assertEquals(other, subscriptionGroups.last())
            assertEquals(subscriptionGroups, subscriptionStore.load())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `editing a source after a failed selection reset does not restore stale profile data`(blocked: Boolean) {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val selected = source.profiles.first()
            selectSubscriptionProfile(selected)
            val previous = userPreferences
            val url = "https://source.example/fail"
            fun edit() {
                editSubscription(source.id, "Updated", url)
                awaitUi { refreshingSubscriptionId == null }
            }
            if (blocked) {
                blockWrites(DesktopPaths.current.preferences()) { edit() }
                assertEquals("Не удалось сбросить выбор изменённой подписки.", profileSaveError)
                assertEquals(previous, userPreferences)
            } else {
                edit()
                assertNull(profileSaveError)
                assertNull(userPreferences.singboxSelectionId)
            }
            val updated = subscriptionStore.load().first()
            assertEquals("http", updated.lastRefreshErrorCode)
            assertEquals(url, updated.url)
            assertTrue(updated.profiles.isEmpty())
            assertEquals(listOf(url), requests.toList())
            assertNull(profile)
            assertEquals(userPreferences, preferencesStore.load())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `changing an unrelated source leaves any current profile and selection untouched`(selected: Boolean) {
        with(desktop) {
            if (selected) selectSubscriptionProfile(other.profiles.first())
            val before = userPreferences
            val active = profile
            editSubscription(source.id, "New", "https://source.example/new")
            awaitUi { refreshingSubscriptionId == null }
            assertNull(subscriptionError)
            assertSame(active, profile)
            assertEquals(before, userPreferences)
            assertEquals(other, subscriptionStore.load().last())
            assertEquals(1, requests.size)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a cached endpoint can be selected and persisted while another source is waiting`(batch: Boolean) {
        with(desktop) {
            val cached = other.profiles.first()
            val release = CountDownLatch(1)
            releaseResponse = release
            try {
                SwingUtilities.invokeAndWait {
                    selectSubscriptionProfile(source.profiles.first())
                    if (batch) {
                        refreshSubscriptionBatch(listOf(source), "batch")
                    } else {
                        refreshSubscription(source.id, null)
                    }
                }
                assertTrue(requestEntered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait { selectSubscriptionProfile(cached) }
                assertEquals(cached.id, selectedSubscriptionProfileId)
                assertEquals(userPreferences, preferencesStore.load())
            } finally {
                release.countDown()
            }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals(cached.id, selectedSubscriptionProfileId)
            assertEquals(cached.profileJson, profile?.sourceJson)
            assertEquals(userPreferences, preferencesStore.load())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `late refresh completion cannot clear a newer busy owner or an unrelated selection`(batch: Boolean) {
        with(desktop) {
            selectSubscriptionProfile(other.profiles.first())
            val before = userPreferences
            val active = profile
            SwingUtilities.invokeAndWait {
                if (batch) {
                    refreshSubscriptionBatch(listOf(source), "batch")
                } else {
                    refreshSubscription(source.id, null)
                }
                refreshingSubscriptionId = other.id
            }
            awaitUi { subscriptionGroups.first().profiles.size == 1 }
            assertEquals(other.id, refreshingSubscriptionId)
            assertEquals(listOf(source.url), requests.toList())
            assertEquals(other, subscriptionGroups.last())
            assertSame(active, profile)
            assertEquals(before, preferencesStore.load())
            assertEquals(subscriptionGroups, subscriptionStore.load())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["refresh", "batch", "edit", "remove"])
    fun `invalidating a selected subscription preserves an unrelated imported preview until it can be saved`(
        action: String,
    ) {
        with(desktop) {
            val old = source.profiles.first()
            val draft = SingboxDesktopProfile.parse(old.profileJson.replace("node0.example", "draft.example"))
            SwingUtilities.invokeAndWait {
                selectSubscriptionProfile(old)
                // Both JSON and share-link import leave the new preview uncommitted until Save.
                if (action == "edit" || action == "remove") profile = draft
                when (action) {
                    "refresh" -> refreshSubscription(source.id, null)
                    "batch" -> refreshSubscriptionBatch(listOf(source), "batch")
                    "edit" -> editSubscription(source.id, "Updated", "https://source.example/new")
                    "remove" -> removeSubscription(source.id)
                }
                if (action == "refresh" || action == "batch") profile = draft
            }
            awaitUi { refreshingSubscriptionId == null }
            assertNull(userPreferences.singboxSelectionId)
            assertSame(draft, profile)
            assertNull(singboxProfileStore.load())
            saveSingboxProfileSelection()
            assertEquals(draft.desktopSelectionId(), preferencesStore.load().singboxSelectionId)
            assertEquals(draft.sourceJson, singboxProfileStore.load()?.sourceJson)
        }
    }

    @Test
    fun `automatic refresh failure records the attempt without invalidating the current connection`() {
        with(desktop) {
            val due = source.copy(url = "https://source.example/fail", autoUpdate = true, lastUpdated = 0)
            subscriptionGroups = listOf(due)
            subscriptionStore.save(subscriptionGroups)
            subscriptionError = "Manual result"
            val attempt = autoHistory.selection(listOf("network"), listOf("WARP", "SINGBOX"))
            SwingUtilities.invokeAndWait { refreshDueSubscriptions() }
            awaitUi { refreshingSubscriptionId == null }
            val saved = subscriptionStore.load().single()
            assertEquals("http", saved.lastRefreshErrorCode)
            assertTrue(saved.lastAttemptAt > 0)
            assertEquals(due.profiles, saved.profiles)
            assertEquals("Manual result", subscriptionError)
            assertTrue(attempt.isCurrent())

            subscriptionGroups = listOf(saved.copy(profiles = saved.profiles.drop(1)))
            assertFalse(attempt.isCurrent())
        }
    }

    @Test
    fun `automatic refresh loads an empty source before a cached one without rearranging saved groups`() {
        with(desktop) {
            val cached = source.copy(autoUpdate = true, lastUpdated = 0)
            val empty = other.copy(autoUpdate = true, lastUpdated = 0, serverCount = 0, profiles = emptyList())
            subscriptionGroups = listOf(cached, empty)
            subscriptionStore.save(subscriptionGroups)
            unpersistedSubscriptionAttempts[empty.id] = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(16)

            SwingUtilities.invokeAndWait { refreshDueSubscriptions() }
            awaitUi { refreshingSubscriptionId == null }

            assertEquals(listOf(empty.url, cached.url), requests.toList())
            assertEquals(listOf(cached.id, empty.id), subscriptionStore.load().map { it.id })
            assertTrue(subscriptionGroups.all { it.profiles.single().name == "Replacement" })
            assertTrue(unpersistedSubscriptionAttempts.isEmpty())
        }
    }

    @Test
    fun `failed auto refresh store write does not retry on the next timer tick`() {
        with(desktop) {
            val due = source.copy(autoUpdate = true, lastUpdated = 0, lastAttemptAt = 0)
            subscriptionGroups = listOf(due, other)
            subscriptionStore.save(subscriptionGroups)
            subscriptionError = "Manual result"
            blockWrites(DesktopPaths.current.subscriptions()) {
                SwingUtilities.invokeAndWait { refreshDueSubscriptions() }
                awaitUi { refreshingSubscriptionId == null }
                assertEquals(listOf(due.url), requests.toList())
                assertEquals("Manual result", subscriptionError)
                assertTrue(!backgroundRefreshError.value.isNullOrBlank())
                SwingUtilities.invokeAndWait { refreshDueSubscriptions() }
                assertNull(refreshingSubscriptionId)
                assertEquals(listOf(due.url), requests.toList())
            }
            assertEquals(listOf(due, other), subscriptionStore.load())
        }
    }

    @Test
    fun `failed subscription writes cannot publish a replacement or start an edit request`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val original = subscriptionGroups
            selectSubscriptionProfile(source.profiles.last())
            val active = profile
            val before = userPreferences
            blockWrites(DesktopPaths.current.subscriptions()) {
                editSubscription(source.id, "New", "https://source.example/new")
                assertEquals("Не удалось сохранить подписку. Проверьте название и URL.", subscriptionError)
                assertTrue(requests.isEmpty())
                refreshSubscription(source.id, null)
                awaitUi { refreshingSubscriptionId == null }
                assertEquals("Не удалось безопасно сохранить обновлённую подписку.", subscriptionError)
                refreshAllSubscriptions()
                awaitUi { refreshingSubscriptionId == null }
                assertEquals("Не удалось безопасно сохранить обновлённые подписки.", subscriptionError)
            }
            assertEquals(listOf(source.url, source.url, other.url), requests.toList())
            assertEquals(original, subscriptionGroups)
            assertEquals(original, subscriptionStore.load())
            assertSame(active, profile)
            assertEquals(before, preferencesStore.load())
        }
    }

    @Test
    fun `an unsaved preview cannot override the pin even while the server is available`() {
        with(desktop) {
            val pinned = source.profiles.first()
            val draft = SingboxDesktopProfile.parse(pinned.profileJson.replace("node0.example", "draft.example"))
            SwingUtilities.invokeAndWait {
                pinSingboxProfile(pinned, true)
                profile = draft
            }
            assertTrue(singboxConfiguredForStart)
            assertEquals(pinned.profileJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
            assertSame(draft, profile)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a missing pin blocks an unsaved preview until the pin returns or the draft is saved`(batch: Boolean) {
        with(desktop) {
            val pinned = source.profiles.first()
            val draft = SingboxDesktopProfile.parse(pinned.profileJson.replace("node0.example", "draft.example"))
            SwingUtilities.invokeAndWait {
                pinSingboxProfile(pinned, true)
                if (batch) {
                    refreshSubscriptionBatch(listOf(source), "batch")
                } else {
                    refreshSubscription(source.id, null)
                }
                profile = draft
            }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals("Replacement", subscriptionGroups.first().profiles.single().name)
            assertEquals(pinned.id, preferencesStore.load().singboxPinnedProfileId)
            assertEquals("sb-" + pinned.id, preferencesStore.load().singboxSelectionId)
            assertSame(draft, profile)
            assertFalse(singboxConfiguredForStart)
            assertTrue(resolveConfiguredSingbox().isFailure)
            assertTrue(resolveConfiguredSingbox(requireChainConfig = true).isFailure)
            if (batch) {
                subscriptionGroups = listOf(source, other)
                assertTrue(singboxConfiguredForStart)
                assertEquals(pinned.profileJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
                assertSame(draft, profile)
            } else {
                SwingUtilities.invokeAndWait { saveSingboxProfileSelection() }
                assertNull(preferencesStore.load().singboxPinnedProfileId)
                assertEquals(draft.sourceJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
            }
        }
    }

    @Test
    fun `missing pinned server remains selected and cannot be replaced after refresh`() {
        with(desktop) {
            val pinned = source.profiles.first()
            SwingUtilities.invokeAndWait { pinSingboxProfile(pinned, true) }
            assertEquals(pinned.id, preferencesStore.load().singboxPinnedProfileId)
            refreshSubscription(source.id, null)
            awaitUi { refreshingSubscriptionId == null }
            assertEquals(pinned.id, preferencesStore.load().singboxPinnedProfileId)
            assertEquals("sb-" + pinned.id, preferencesStore.load().singboxSelectionId)
            assertNull(profile)
            assertTrue(resolveConfiguredSingbox().isFailure)
        }
    }

    @Test
    fun `refreshing the same server preserves the selected profile without rewriting preferences`() {
        with(desktop) {
            refreshSubscription(source.id, null)
            awaitUi { refreshingSubscriptionId == null }
            val server = subscriptionGroups.first().profiles.single()
            selectSubscriptionProfile(server)
            val selected = checkNotNull(profile)
            val saved = preferencesStore.load()
            blockWrites(DesktopPaths.current.preferences()) {
                refreshSubscription(source.id, null)
                awaitUi { refreshingSubscriptionId == null }
                assertNull(profileSaveError)
            }
            assertSame(selected, profile)
            assertEquals(server.id, selectedSubscriptionProfileId)
            assertEquals(saved, preferencesStore.load())
            assertEquals(listOf(source.url, source.url), requests.toList())
        }
    }
}
