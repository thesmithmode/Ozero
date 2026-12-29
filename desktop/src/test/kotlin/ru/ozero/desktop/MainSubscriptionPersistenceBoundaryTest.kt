package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.VLESSBean

internal class MainSubscriptionPersistenceBoundaryTest : MainDesktopActionFixture() {
    private val requests = AtomicInteger()
    private lateinit var client: DesktopSubscriptionClient

    override fun createSubscriptionClient() = client

    @BeforeEach
    fun forbidExternalSubscriptionRequests() {
        val client = OkHttpClient.Builder().addInterceptor {
            requests.incrementAndGet()
            throw IOException("Offline subscription action fixture")
        }.build()
        this.client = DesktopSubscriptionClient(client, client)
        assertSame(this.client, desktop.subscriptionClient)
    }

    @Test
    fun `queued sort action cannot overwrite the preference generation during recovery or restore`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                userPreferences = userPreferences.copy(singboxSortByName = false)
                preferencesStore.save(userPreferences)
                val original = userPreferences
                val bytes = Files.readAllBytes(DesktopPaths.current.preferences())
                val queued = setSubscriptionProfileSortByName
                desktopBackupRestoring = true
                desktopBackupBusy = true
                queued(true)
                assertEquals(original, userPreferences, "Restore must own the preference generation")
                assertArrayEquals(bytes, Files.readAllBytes(DesktopPaths.current.preferences()))
                desktopBackupRestoring = false
                desktopBackupBusy = false
                desktopBackupRecoveryRequired = true
                queued(true)
                assertEquals(original, userPreferences, "Pending recovery must prevent queued preference writes")
                assertArrayEquals(bytes, Files.readAllBytes(DesktopPaths.current.preferences()))
                desktopBackupRecoveryRequired = false
                subscriptionCatalogCommitting = true
                queued(true)
                assertEquals(original, userPreferences)
                assertArrayEquals(bytes, Files.readAllBytes(DesktopPaths.current.preferences()))
                subscriptionCatalogCommitting = false
                queued(true)
                assertEquals(original.copy(singboxSortByName = true), preferencesStore.load())
                assertEquals(preferencesStore.load(), userPreferences)
                assertNull(profileSaveError)
            }
        }
    }

    @Test
    fun `stale source controls cannot turn a local or changed source into a remote refresh`() {
        with(desktop) {
            val local = source("local.example").copy(url = "", autoUpdate = false)
            val remote = source("remote.example").copy(userOrder = 1)
            val initial = listOf(local, remote)
            subscriptionGroups = initial
            subscriptionStore.save(initial)
            SwingUtilities.invokeAndWait {
                assertFalse(editSubscription(local.id, "Replace", "https://new.example/list"))
                toggleSubscriptionAutoUpdate(local.id, true)
                toggleSubscriptionAutoUpdate(remote.id, remote.autoUpdate)
                disableInsecureTls(remote.id)
                disableInsecureTls("missing")
                toggleSubscriptionAutoUpdate("missing", true)
                refreshSubscription(local.id, null)
                refreshSubscriptionBatch(listOf(local, remote.copy(name = "Stale")), "stale")
                assertNull(refreshingSubscriptionId)
                assertEquals(initial, subscriptionGroups)
                assertEquals(initial, subscriptionStore.load())
                assertTrue(editSubscription(local.id, "  Renamed local  ", ""))
                assertEquals(listOf(local.copy(name = "Renamed local"), remote), subscriptionStore.load())
                assertEquals(subscriptionStore.load(), subscriptionGroups)
                assertNull(refreshingSubscriptionId)
            }
            assertEquals(0, requests.get())
        }
    }

    @Test
    fun `failed durable source addition never publishes a source or starts its request`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val original = listOf(source("stable.example"))
            subscriptionGroups = original
            subscriptionStore.save(original)
            SwingUtilities.invokeAndWait {
                singboxProbeRunning = true
                assertFalse(addSubscription("Blocked", "https://new.example/list"))
                singboxProbeRunning = false
                blockWrites(DesktopPaths.current.subscriptions()) {
                    assertFalse(addSubscription("Failed", "https://new.example/list"))
                    assertEquals(original, subscriptionGroups)
                    assertNull(refreshingSubscriptionId)
                    assertEquals("Не удалось сохранить подписку. Проверьте название и URL.", addSubscriptionError)
                }
                assertEquals(original, subscriptionStore.load())
            }
            assertEquals(0, requests.get())
        }
    }

    @Test
    fun `failed automatic selection retains the exact local profile and retry commits both destinations`() {
        with(desktop) {
            val group = source("cached.example")
            val local = SingboxDesktopProfile.parse(source("local.example").profiles.single().profileJson)
            subscriptionGroups = listOf(group)
            subscriptionStore.save(subscriptionGroups)
            SwingUtilities.invokeAndWait {
                profile = local
                saveSingboxProfileSelection()
                val original = userPreferences
                assertEquals(local.sourceJson, singboxProfileStore.load()?.sourceJson)
                assertEquals(local.desktopSelectionId(), original.singboxSelectionId)
                subscriptionStoreAvailable = false
                selectAutomaticSingbox()
                subscriptionStoreAvailable = true
                desktopBackupRestoring = true
                selectAutomaticSingbox()
                desktopBackupRestoring = false
                blockWrites(DesktopPaths.current.preferences()) {
                    selectAutomaticSingbox()
                    assertEquals(original, userPreferences)
                    assertEquals(local.sourceJson, profile?.sourceJson)
                    assertEquals(local.sourceJson, singboxProfileStore.load()?.sourceJson)
                }
                assertEquals(original, preferencesStore.load())
                selectAutomaticSingbox()
                assertTrue(userPreferences.singboxAutoSelect)
                assertEquals(SINGBOX_AUTOMATIC_SELECTION_ID, userPreferences.singboxSelectionId)
                assertEquals(userPreferences, preferencesStore.load())
                assertNull(profile)
                assertNull(singboxProfileStore.load())
                assertTrue(singboxConfiguredForStart)
            }
            assertEquals(0, requests.get())
        }
    }

    @Test
    fun `selecting a local profile clears the previous automatic pin`() {
        with(desktop) {
            val local = SingboxDesktopProfile.parse(source("local.example").profiles.single().profileJson)
            SwingUtilities.invokeAndWait {
                profile = local
                userPreferences = userPreferences.copy(singboxPinnedProfileId = "old-profile")
                saveSingboxProfileSelection()
                assertEquals(local.desktopSelectionId(), preferencesStore.load().singboxSelectionId)
                assertNull(preferencesStore.load().singboxPinnedProfileId)
            }
        }
    }

    @Test
    fun `automatic mode refuses a chain that consumes the only remaining candidate`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val group = source("only.example")
            subscriptionGroups = listOf(group)
            subscriptionStore.save(subscriptionGroups)
            SwingUtilities.invokeAndWait {
                selectAutomaticSingbox()
                val before = userPreferences
                assertTrue(singboxConfiguredForStart)
                changeSingboxChainMember(group.profiles.single().id, add = true)
                assertEquals(before, userPreferences)
                assertEquals(before, preferencesStore.load())
                assertEquals(
                    "После добавления узла цепочки нет доступного маршрута для авто-выбора.",
                    profileSaveError,
                )
                assertTrue(singboxConfiguredForStart)
            }
        }
    }

    @Test
    fun `saved local preview cannot override current automatic selection or an active restore`() {
        with(desktop) {
            val local = SingboxDesktopProfile.parse(source("local.example").profiles.single().profileJson)
            singboxProfileStore.save(local)
            SwingUtilities.invokeAndWait {
                profile = null
                userPreferences = userPreferences.copy(
                    lastEngineId = SINGBOX_ENGINE_ID,
                    singboxSelectionId = SINGBOX_AUTOMATIC_SELECTION_ID,
                    singboxAutoSelect = true,
                )
                preferencesStore.save(userPreferences)
                val before = userPreferences
                assertTrue(hasSelectedSingboxSubscription)
                assertFalse(canPreviewSavedSingbox(local))
                saveSavedSingboxPreview(local)
                assertNull(profile)
                assertEquals(before, preferencesStore.load())
                desktopBackupRestoring = true
                saveSavedSingboxPreview(local)
                desktopBackupRestoring = false
                assertEquals(before, preferencesStore.load())
                assertEquals(local.sourceJson, singboxProfileStore.load()?.sourceJson)

                userPreferences = before.copy(
                    singboxSelectionId = local.desktopSelectionId(), singboxAutoSelect = false,
                )
                preferencesStore.save(userPreferences)
                assertFalse(hasSelectedSingboxSubscription)
                assertTrue(canPreviewSavedSingbox(local))
                saveSavedSingboxPreview(local)
                assertEquals(local.sourceJson, profile?.sourceJson)
                assertEquals(local.desktopSelectionId(), preferencesStore.load().singboxSelectionId)
            }
        }
    }

    private fun source(host: String): DesktopSubscriptionGroup {
        val id = DesktopSubscriptionStore.newGroupId()
        val bean = VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-123456789abc"
            serverAddress = host
            serverPort = 443
            type = "tcp"
            security = "none"
        }
        val json = ConfigBuilder.buildProfileChainProxyConfig(bean, emptyList(), 10818, ipv6Enabled = false)
        return DesktopSubscriptionGroup(
            id = id,
            name = host,
            url = "https://$host/list",
            autoUpdate = false,
            serverCount = 1,
            profiles = listOf(DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(id, json), host, json)),
        )
    }
}
