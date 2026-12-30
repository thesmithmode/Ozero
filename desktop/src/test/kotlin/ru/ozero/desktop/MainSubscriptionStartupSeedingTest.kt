package ru.ozero.desktop

import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopSingboxPresets
import ru.ozero.desktop.settings.DesktopSingboxPresetGroup
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore

internal class MainSubscriptionPresetRestoreTest : MainDesktopActionFixture() {
    override fun createSubscriptionClient(): ru.ozero.desktop.settings.DesktopSubscriptionClient {
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("offline") }.build()
        return ru.ozero.desktop.settings.DesktopSubscriptionClient(client, client)
    }

    @Test
    fun `explicit restore migrates a mirror while a manually added source stays unmarked`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                val old = "https://old.example/sub"
                val current = "https://new.example/sub"
                val preset = DesktopSingboxPresetGroup("Preset", old, "singbox", "one")
                val actions = singboxSubscriptionActions()
                assertTrue(actions.onAddSubscription("Manual", "https://manual.example/sub"))
                cancelSubscriptionRefresh?.invoke()
                assertEquals(null, subscriptionStore.load().single().builtinPresetKey)
                assertTrue(actions.onRestoreSubscription(preset))
                cancelSubscriptionRefresh?.invoke()
                val restored = subscriptionStore.load().last()
                assertEquals("builtin:singbox:one", restored.builtinPresetKey)
                val moved = preset.copy(url = current, previousUrls = listOf(old))
                assertEquals(
                    listOf(restored.copy(url = current)),
                    DesktopSingboxPresets.seedMissing(listOf(restored), listOf(moved)),
                )
                val manual = subscriptionStore.load().first().copy(url = old)
                assertEquals(listOf(manual), DesktopSingboxPresets.seedMissing(listOf(manual), listOf(moved)))
            }
        }
    }
}

internal class MainSubscriptionStartupSeedingTest : MainDesktopActionFixture() {
    @Test
    fun `startup seeds Android presets after onboarding and preserves user sources`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                val id = DesktopSubscriptionStore.newGroupId()
                val config = """
                    {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
                     "outbounds":[{"type":"socks","server":"node.example","server_port":443}]}
                """.trimIndent()
                val cached = DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(id, config), "Node", config)
                val custom = DesktopSubscriptionGroup(
                    id = id, name = "Mine", url = "https://custom.example/subscription",
                    autoUpdate = false, serverCount = 1, profiles = listOf(cached),
                )
                userPreferences = userPreferences.copy(
                    lastEngineId = SINGBOX_ENGINE_ID,
                    singboxSelectionId = SINGBOX_PROFILE_ID_PREFIX + cached.id,
                    singboxPinnedProfileId = cached.id,
                )
                preferencesStore.save(userPreferences)
                subscriptionGroups = listOf(custom)
                subscriptionStore.save(subscriptionGroups)
                val previousSelection = userPreferences
                onboarding = true
                assertFalse(seedBundledSingboxSubscriptions())
                assertEquals(listOf(custom), subscriptionStore.load())
                onboarding = false
                assertTrue(seedBundledSingboxSubscriptions())
                val seeded = subscriptionStore.load()
                assertEquals(listOf(custom), seeded.take(1))
                assertEquals(DesktopSingboxPresets.groups.map { it.url }, seeded.drop(1).map { it.url })
                assertEquals(subscriptionGroups, seeded)
                assertEquals(previousSelection, userPreferences)
                assertEquals(previousSelection, preferencesStore.load())
                assertTrue(seeded.drop(1).all { it.autoUpdate && it.lastAttemptAt == 0L })
                assertTrue(seedBundledSingboxSubscriptions())
                assertEquals(seeded, subscriptionStore.load())
            }
        }
    }

    @Test
    fun `an existing customized preset URL is retained and a busy or unavailable store is not overwritten`() =
        runBlocking {
            withContext(Dispatchers.Main) {
                with(desktop) {
                    onboarding = false
                    val preset = DesktopSingboxPresets.groups.first()
                    val custom = DesktopSubscriptionGroup(
                        id = DesktopSubscriptionStore.newGroupId(),
                        name = "Edited preset",
                        url = preset.url,
                        autoUpdate = false,
                    )
                    subscriptionGroups = listOf(custom)
                    subscriptionStore.save(subscriptionGroups)
                    refreshingSubscriptionId = "refresh"
                    assertFalse(seedBundledSingboxSubscriptions())
                    refreshingSubscriptionId = null
                    subscriptionStoreAvailable = false
                    assertFalse(seedBundledSingboxSubscriptions())
                    assertEquals(listOf(custom), subscriptionStore.load())
                    subscriptionStoreAvailable = true
                    assertTrue(seedBundledSingboxSubscriptions())
                    assertEquals(custom, subscriptionStore.load().first())
                    assertEquals(
                        DesktopSingboxPresets.groups.map { it.url }.toSet(),
                        subscriptionStore.load().map { it.url }.toSet(),
                    )
                }
            }
        }

    @Test
    fun `failed initial catalogue write can retry after storage is restored`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                onboarding = false
                val path = DesktopPaths.current.subscriptions()
                Files.createDirectories(path)
                try {
                    assertFalse(seedBundledSingboxSubscriptions())
                    assertTrue(subscriptionGroups.isEmpty())
                    assertTrue(subscriptionError == null)
                    assertTrue(!backgroundRefreshError.value.isNullOrBlank())
                    assertTrue(Files.isDirectory(path))
                } finally {
                    Files.delete(path)
                }
                assertTrue(subscriptionStore.loadPresetKeys().isEmpty())
                assertTrue(seedBundledSingboxSubscriptions())
                assertTrue(backgroundRefreshError.value == null)
                assertEquals(DesktopSingboxPresets.groups.map { it.url }, subscriptionStore.load().map { it.url })
            }
        }
    }

    @Test
    fun `deleted preset stays deleted on repeated startup and can be restored explicitly`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                onboarding = false
                assertTrue(seedBundledSingboxSubscriptions())
                val removed = subscriptionGroups.first()
                removeSubscription(removed.id)
                assertTrue(subscriptionGroups.none { it.id == removed.id })
                repeat(2) {
                    subscriptionGroups = DesktopSubscriptionStore().load()
                    assertTrue(seedBundledSingboxSubscriptions())
                    assertTrue(subscriptionGroups.none { it.url == removed.url })
                }
                assertTrue(DesktopSingboxPresets.missing(subscriptionGroups).any { it.url == removed.url })
                val restored = DesktopSubscriptionGroup(
                    id = DesktopSubscriptionStore.newGroupId(), name = removed.name, url = removed.url,
                    userOrder = subscriptionGroups.size,
                )
                subscriptionStore.save(subscriptionGroups + restored)
                subscriptionGroups = DesktopSubscriptionStore().load()
                assertTrue(seedBundledSingboxSubscriptions())
                assertEquals(1, subscriptionGroups.count { it.url == removed.url })
            }
        }
    }

    @Test
    fun `full catalogue does not mark unadded presets and retries when space is available`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                onboarding = false
                subscriptionGroups = List(DesktopSubscriptionStore.MAX_GROUPS) { index ->
                    DesktopSubscriptionGroup(
                        id = DesktopSubscriptionStore.newGroupId(), name = "Custom $index",
                        url = "https://example.com/$index", userOrder = index,
                    )
                }
                subscriptionStore.save(subscriptionGroups)
                assertTrue(subscriptionStore.loadPresetKeys().isEmpty())
                assertTrue(seedBundledSingboxSubscriptions())
                assertTrue(subscriptionStore.loadPresetKeys().isEmpty())
                removeSubscription(subscriptionGroups.last().id)
                assertTrue(seedBundledSingboxSubscriptions())
                assertEquals(
                    1,
                    subscriptionGroups.count { group ->
                        DesktopSingboxPresets.groups.any { it.url == group.url }
                    },
                )
            }
        }
    }

    @Test
    fun `failed save retains previously added preset markers`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                onboarding = false
                assertTrue(seedBundledSingboxSubscriptions())
                val before = subscriptionStore.loadPresetKeys()
                val invalid = subscriptionGroups.first().copy(url = "ftp://invalid.example")
                assertTrue(runCatching { subscriptionStore.save(listOf(invalid)) }.isFailure)
                assertEquals(before, DesktopSubscriptionStore().loadPresetKeys())
                assertEquals(subscriptionGroups, DesktopSubscriptionStore().load())
            }
        }
    }

    @Test
    fun `full catalogue retains every custom subscription rather than evicting to seed built in sources`() {
        val groups = List(DesktopSubscriptionStore.MAX_GROUPS) { index ->
            DesktopSubscriptionGroup(
                id = DesktopSubscriptionStore.newGroupId(), name = "Custom $index",
                url = "https://example.com/$index", userOrder = index,
            )
        }
        assertEquals(groups, DesktopSingboxPresets.seedMissing(groups))
    }
}
