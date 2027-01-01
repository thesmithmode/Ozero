package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxPresets
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.refreshDesktopSubscriptionBatch
import ru.ozero.desktop.settings.removeDesktopSubscriptionGroup
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity
import ru.ozero.singboxfmt.BundledSubscriptionProfiles

internal class MainSubscriptionCatalogUpgradeTest : MainDesktopActionFixture() {
    private var requests = 0
    private val cacheControls = mutableListOf<String?>()

    @Volatile private var reply: String? = null

    override fun createSubscriptionClient(): DesktopSubscriptionClient {
        val offline = OkHttpClient.Builder().addInterceptor {
            requests++
            val body = checkNotNull(reply) { "Offline installation must not fetch subscriptions" }
            cacheControls.add(it.request().header("Cache-Control"))
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        return DesktopSubscriptionClient(offline, offline)
    }

    private fun fixtureBundle(
        approved: Map<BuiltinSubscriptionIdentity.Preset, String>,
        supplied: Map<BuiltinSubscriptionIdentity.Preset, String> = approved,
        version: Long = 7,
    ): BundledSubscriptionProfiles {
        val trusted = approved.mapValues { (_, text) ->
            val bytes = text.encodeToByteArray()
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            BundledSubscriptionProfiles.Release(version, bytes.size, hash)
        }
        return BundledSubscriptionProfiles(
            trusted,
            supplied.mapValues { (_, text) ->
                BundledSubscriptionProfiles.Payload(version, text.encodeToByteArray())
            }
        )
    }

    // Freeport alive.txt layout, entirely synthetic UUIDs, hosts and labels.
    private val links = listOf(
        "vless://00000000-0000-4000-8000-000000000001@first.example:443?type=tcp&security=none#alive-1",
        "vless://00000000-0000-4000-8000-000000000002@second.example:443?type=tcp&security=none#alive-2",
    )

    @Test
    fun `a substituted valid starter body leaves the builtin empty`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                onboarding = false
                val first = DesktopSingboxPresets.groups.first()
                val source = BuiltinSubscriptionIdentity.Preset(first.provider, first.id, first.url)
                val invalid = fixtureBundle(
                    mapOf(source to links.first()), mapOf(source to links.first().replace("first", "other")),
                )
                assertTrue(seedBundledSingboxSubscriptions(invalid))
                val saved = DesktopSubscriptionStore().load().single { it.url == first.url }
                assertEquals(0, saved.serverCount)
                assertTrue(saved.profiles.isEmpty())
                assertEquals(0, requests)
            }
        }
    }

    @Test
    fun `first smaller response needs matching confirmation before replacing bundled profiles`() = runBlocking {
        val headers = mutableListOf<String?>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            headers.add(chain.request().header("Cache-Control"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(links[headers.lastIndex].toResponseBody()).build()
        }.build()
        val client = DesktopSubscriptionClient(http, http)
        val original = client.importBundled(
            DesktopSubscriptionGroup("fixture", "Main", "https://new.example/list"), links.joinToString("\n"),
        )
        assertEquals(2, original.profiles.size)
        val result = refreshDesktopSubscriptionBatch(
            listOf(original), 700L, refresh = client::refreshCandidatePool,
        ).single()
        assertEquals(listOf(null, "no-cache"), headers)
        assertTrue(result.lastRefreshErrorCode != null)
        assertEquals(original.profiles, result.profiles)
        assertEquals(0L, result.lastUpdated)
    }

    @Test
    fun `later bundle fills an empty builtin once and persists truncation and deletions`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                onboarding = false
                assertTrue(seedBundledSingboxSubscriptions())
                val first = DesktopSingboxPresets.groups.first()
                val source = BuiltinSubscriptionIdentity.Preset(first.provider, first.id, first.url)
                val body = (1..51).joinToString("\n") { links.first().replace("first.example", "node$it.example") }
                val starters = fixtureBundle(mapOf(source to body))
                val group = subscriptionGroups.first().copy(name = "Chosen", autoUpdate = false)
                subscriptionGroups = listOf(group) + subscriptionGroups.drop(1)
                subscriptionStore.save(subscriptionGroups)
                subscriptionGroups = DesktopSubscriptionStore().load()
                assertTrue(seedBundledSingboxSubscriptions(starters))
                val saved = DesktopSubscriptionStore().load().first()
                assertEquals(50, saved.profiles.size)
                assertEquals(group.copy(serverCount = 51, profiles = saved.profiles), saved)
                subscriptionGroups = listOf(saved.copy(profiles = emptyList())) + subscriptionGroups.drop(1)
                subscriptionStore.save(subscriptionGroups)
                subscriptionGroups = DesktopSubscriptionStore().load()
                assertTrue(seedBundledSingboxSubscriptions(starters))
                assertTrue(subscriptionGroups.first().profiles.isEmpty())
                subscriptionGroups = removeDesktopSubscriptionGroup(subscriptionGroups, saved.id)
                subscriptionStore.save(subscriptionGroups)
                subscriptionGroups = DesktopSubscriptionStore().load()
                assertTrue(seedBundledSingboxSubscriptions(starters))
                assertTrue(subscriptionGroups.none { it.url == first.url })
                assertEquals(0, requests)
            }
        }
    }

    @Test
    fun `offline installation seeds only supplied sources without inventing profiles`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                val empty = DesktopSingboxPresets.parse("""{"version":1,"groups":[]}""")
                assertTrue(DesktopSingboxPresets.seedMissing(emptyList(), empty).isEmpty())
                onboarding = false
                assertTrue(seedBundledSingboxSubscriptions())
                val installed = DesktopSubscriptionStore().load()
                assertEquals(DesktopSingboxPresets.groups.map { it.url }, installed.map { it.url })
                assertTrue(installed.isNotEmpty())
                assertEquals(0, requests)
                assertTrue(singboxAutomaticPlan.isFailure)
                assertTrue(installed.all { it.profiles.isEmpty() && it.serverCount == 0 && it.lastUpdated == 0L })
            }
        }
    }

    @Test
    fun `offline Freeport candidates become eligible without inheriting subscription metadata probes`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                onboarding = false
                val presets = DesktopSingboxPresets.parse(
                    """{"version":1,"groups":[
                        {"provider":"fixture","id":"main","name":"Main","url":"https://new.example/list"},
                        {"provider":"fixture","id":"extra","name":"Extra","url":"https://extra.example/list"}]}""",
                )
                val (first, second) = presets
                val source = BuiltinSubscriptionIdentity.Preset(first.provider, first.id, first.url)
                val starters = fixtureBundle(
                    mapOf(
                        source to links.joinToString("\n"),
                        source.copy(provider = "other", id = second.id, url = second.url) to
                            "vless://00000000-0000-4000-8000-000000000003@outside.example:443?type=tcp#outside",
                    ),
                )
                assertTrue(seedBundledSingboxSubscriptions(starters, presets))
                val saved = DesktopSubscriptionStore().load()
                val group = saved.single { it.profiles.isNotEmpty() }
                assertEquals(first.url, group.url)
                assertEquals(2, group.serverCount)
                assertEquals(0L, group.lastUpdated)
                assertEquals(listOf("alive-1", "alive-2"), group.profiles.map { it.name })
                val plan = singboxAutomaticPlan.getOrThrow()
                assertEquals(2, plan.candidateCount)
                assertTrue("outside.example" !in plan.profile.sourceJson)
                assertTrue(singboxProbeResults.isEmpty())

                subscriptionGroups = saved.map { if (it.id == group.id) it.copy(lastUpdated = 900L) else it }
                subscriptionStore.save(subscriptionGroups)
                assertTrue(seedBundledSingboxSubscriptions(starters, presets))
                assertEquals(900L, subscriptionGroups.single { it.id == group.id }.lastUpdated)
                assertEquals(group.profiles, subscriptionGroups.single { it.id == group.id }.profiles)
                assertEquals(subscriptionGroups, DesktopSubscriptionStore().load())
                assertTrue(singboxProbeResults.isEmpty())
                val candidates = group.profiles.map { group.id to it }
                physicalNetwork = { listOf("offline-fixture") }
                val memory = singboxCandidateMemory
                assertTrue(memory.orderForStart() == null)
                memory.scan(candidates, false, { true }) { record ->
                    record(mapOf(group.profiles.last().id to DesktopServerProbeResult(latencyMs = 12)))
                    true
                }
                assertEquals(candidates.reversed(), checkNotNull(memory.orderForStart())(candidates, false))
                memory.scan(candidates, false, { true }) { record ->
                    val timeout = DesktopServerProbeResult(reason = RoutedProbeResult.Reason.TIMEOUT)
                    record(mapOf(group.profiles.first().id to timeout))
                    true
                }
                assertEquals(listOf(candidates.last()), checkNotNull(memory.orderForStart())(candidates, false))
                assertEquals(group.profiles, DesktopSubscriptionStore().load().single { it.id == group.id }.profiles)
                assertEquals(0, requests)
            }
        }
    }

    @Test
    fun `confirmed Freeport reduction keeps a missing pin blocked across a mirror upgrade`() {
        val first = DesktopSingboxPresets.parse(
            """{"version":1,"groups":[
                {"provider":"fixture","id":"main","name":"Main","url":"https://old.example/list"}]}""",
        )
        val second = DesktopSingboxPresets.parse(
            """{"version":2,"groups":[
                {"provider":"fixture","id":"main","name":"Main","url":"https://new.example/list",
                 "previousUrls":["https://old.example/list"]}]}""",
        )
        val source = BuiltinSubscriptionIdentity.Preset("fixture", "main", first.single().url)
        val starter = fixtureBundle(mapOf(source to links.first()), version = 6)
        val stale = fixtureBundle(mapOf(source.copy(url = second.single().url) to links.joinToString("\n")))
        with(desktop) {
            runBlocking(Dispatchers.Main) {
                onboarding = false
                assertTrue(seedBundledSingboxSubscriptions(starter, first))
            }
            val group = DesktopSubscriptionStore().load().single()
            assertEquals("alive-1", group.profiles.single().name)
            assertEquals(0, requests)
            fun refresh(body: String) {
                reply = body
                SwingUtilities.invokeAndWait { refreshSubscription(group.id, null) }
                awaitUi { refreshingSubscriptionId == null }
                reply = null
            }
            refresh(links.joinToString("\n"))
            val imported = DesktopSubscriptionStore().load().single()
            assertEquals(2, imported.profiles.size)
            assertTrue(singboxProbeResults.isEmpty())
            val pin = imported.profiles.single { it.name == "alive-1" }
            SwingUtilities.invokeAndWait { pinSingboxProfile(pin, true) }
            assertEquals(pin.profileJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
            refresh(links.last())
            val updated = DesktopSubscriptionStore().load().single()
            assertEquals("alive-2", updated.profiles.single().name)
            assertTrue(updated.lastUpdated > 0L)
            val edited = updated.copy(name = "Manual", autoUpdate = false, autoUpdateDelayMinutes = 720)
            subscriptionStore.save(listOf(edited))
            repeat(2) {
                runBlocking(Dispatchers.Main) {
                    subscriptionGroups = DesktopSubscriptionStore().load()
                    userPreferences = DesktopPreferencesStore().load()
                    assertTrue(seedBundledSingboxSubscriptions(stale, second))
                    assertEquals(pin.id, userPreferences.singboxPinnedProfileId)
                    assertEquals(SINGBOX_PROFILE_ID_PREFIX + pin.id, userPreferences.singboxSelectionId)
                    assertTrue(resolveConfiguredSingbox().isFailure)
                }
                assertEquals(edited.copy(url = second.single().url), DesktopSubscriptionStore().load().single())
            }
            assertEquals(3, requests)
            assertEquals(listOf(null, null, "no-cache"), cacheControls)
        }
    }

    @Test
    fun `new bundle migrates only the mirror after an accepted local refresh`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                val first = DesktopSingboxPresets.parse(
                    """{"version":1,"groups":[
                        {"provider":"fixture","id":"main","name":"Main","url":"https://old.example/list"}]}""",
                )
                val second = DesktopSingboxPresets.parse(
                    """{"version":2,"groups":[
                        {"provider":"fixture","id":"main","name":"Main","url":"https://new.example/list",
                         "previousUrls":["https://old.example/list"]},
                        {"provider":"fixture","id":"extra","name":"Extra","url":"https://extra.example/list"}]}""",
                )
                val source = DesktopSingboxPresets.seedMissing(subscriptionStore.load(), first).single()
                assertTrue(source.profiles.isEmpty())
                val config = """
                    {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
                     "outbounds":[{"type":"socks","server":"node.example","server_port":443}]}
                """.trimIndent()
                val profile = DesktopSubscriptionProfile(
                    DesktopSubscriptionStore.profileId(source.id, config), "Accepted", config,
                )
                val refreshed = source.copy(
                    name = "Manual", autoUpdate = false, autoUpdateDelayMinutes = 720,
                    lastUpdated = 900, serverCount = 1, profiles = listOf(profile),
                )
                subscriptionStore.save(listOf(refreshed))
                val selected = userPreferences.copy(
                    singboxAutoGroupId = source.id,
                    singboxPinnedProfileId = profile.id,
                    singboxSelectionId = SINGBOX_PROFILE_ID_PREFIX + profile.id,
                    singboxExcludedCountriesByGroup = mapOf(source.id to setOf("DE")),
                )
                preferencesStore.save(selected)
                repeat(2) {
                    val store = DesktopSubscriptionStore()
                    val migrated = DesktopSingboxPresets.seedMissing(store.load(), second, store.loadPresetKeys())
                    store.save(migrated)
                    val reopened = DesktopSubscriptionStore().load()
                    assertEquals(2, reopened.size)
                    assertEquals(refreshed.copy(url = "https://new.example/list"), reopened.first())
                    assertEquals("https://extra.example/list", reopened.last().url)
                    assertTrue(reopened.last().profiles.isEmpty())
                    val settings = DesktopPreferencesStore().load()
                    assertEquals(source.id, settings.singboxAutoGroupId)
                    assertEquals(profile.id, settings.singboxPinnedProfileId)
                    assertEquals(selected.singboxSelectionId, settings.singboxSelectionId)
                    assertEquals(selected.singboxExcludedCountriesByGroup, settings.singboxExcludedCountriesByGroup)
                }
            }
        }
    }

    @Test
    fun `bundled startup retains refreshed group profiles and selection`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                onboarding = false
                assertTrue(seedBundledSingboxSubscriptions())
                val group = subscriptionGroups[1]
                val config = """
                    {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
                     "outbounds":[{"type":"socks","server":"node.example","server_port":443}]}
                """.trimIndent()
                val profile =
                    DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(group.id, config), "Node", config)
                val updated = group.copy(
                    lastUpdated = 123, lastAttemptAt = 124, serverCount = 1, profiles = listOf(profile),
                )
                val original = subscriptionGroups.first()
                val retained = original.copy(
                    url = "https://retired.example", lastUpdated = 125, serverCount = 1,
                    profiles = listOf(profile.copy(id = DesktopSubscriptionStore.profileId(original.id, config))),
                )
                assertFalse(DesktopSingboxPresets.groups.any { it.url == retained.url })
                val localId = DesktopSubscriptionStore.newGroupId()
                val local = DesktopSubscriptionGroup(
                    id = localId, name = "Local", url = "", autoUpdate = false,
                    userOrder = subscriptionGroups.size,
                    profiles = listOf(profile.copy(id = DesktopSubscriptionStore.profileId(localId, config))),
                )
                subscriptionGroups = listOf(retained, updated) + subscriptionGroups.drop(2) + local
                subscriptionStore.save(subscriptionGroups)
                userPreferences = userPreferences.copy(
                    singboxSelectionId = SINGBOX_PROFILE_ID_PREFIX + profile.id,
                    singboxPinnedProfileId = profile.id,
                )
                preferencesStore.save(userPreferences)
                val selection = SINGBOX_PROFILE_ID_PREFIX + profile.id
                val expectedGroups = DesktopSubscriptionStore().load()
                assertEquals(listOf(retained, updated), expectedGroups.take(2))
                assertEquals(local, expectedGroups.last())
                assertEquals(profile.id, userPreferences.singboxPinnedProfileId)
                assertEquals(selection, userPreferences.singboxSelectionId)
                assertEquals(profile.id, preferencesStore.load().singboxPinnedProfileId)
                assertEquals(selection, preferencesStore.load().singboxSelectionId)
                subscriptionGroups = DesktopSubscriptionStore().load()

                assertTrue(seedBundledSingboxSubscriptions())

                assertEquals(expectedGroups, subscriptionGroups)
                assertEquals(expectedGroups, subscriptionStore.load())
                assertEquals(profile.id, userPreferences.singboxPinnedProfileId)
                assertEquals(selection, userPreferences.singboxSelectionId)
                assertEquals(profile.id, preferencesStore.load().singboxPinnedProfileId)
                assertEquals(selection, preferencesStore.load().singboxSelectionId)
            }
        }
    }
}
