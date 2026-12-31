package ru.ozero.desktop

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainSubscriptionActionsTest : MainDesktopActionFixture() {
    private val first = cachedSource("Primary")
    private val second = cachedSource("Secondary", 1)
    private val groups = listOf(first, second)

    @Test
    fun `unknown and busy sources cannot start a second request or change storage`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = groups
            saveSingboxProfileSelection()
            refreshSubscription("missing", null)
            assertFalse(editSubscription("missing", "new", second.url))
            assertEquals("Источник больше не доступен.", subscriptionError)
            subscriptionError = null
            removeSubscription("missing")
            allowInsecureTlsRetry(second.copy(id = "missing"))
            assertNull(refreshingSubscriptionId)
            refreshingSubscriptionId = first.id
            refreshSubscription(second.id, null)
            refreshAllSubscriptions()
            addSubscription("Duplicate", first.url)
            editSubscription(second.id, "Changed", first.url)
            removeSubscription(second.id)
            assertEquals(first.id, refreshingSubscriptionId)
            assertEquals(groups, subscriptionGroups)
            assertNull(subscriptionError)
            assertFalse(Files.exists(DesktopPaths.current.subscriptions()))
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
        }
    }

    @Test
    fun `chain reorder persists and rejects stale busy and failed changes`() {
        val third = cachedSource("Third", 2)
        with(desktop) {
            subscriptionGroups = groups + third
            selectSubscriptionProfile(first.profiles.first())
            val secondId = second.profiles.first().id
            val thirdId = third.profiles.first().id
            val original = listOf(secondId, thirdId)
            userPreferences = userPreferences.copy(singboxChainProfileIds = original)
            preferencesStore.save(userPreferences)
            moveSingboxChainMember(secondId, 1)
            assertEquals(original.reversed(), preferencesStore.load().singboxChainProfileIds)
            refreshingSubscriptionId = first.id
            moveSingboxChainMember(secondId, -1)
            assertEquals(original.reversed(), userPreferences.singboxChainProfileIds)
            refreshingSubscriptionId = null
            subscriptionGroups = groups
            moveSingboxChainMember(secondId, -1)
            assertEquals(original.reversed(), userPreferences.singboxChainProfileIds)
            subscriptionGroups = groups + third
            blockWrites(DesktopPaths.current.preferences()) {
                moveSingboxChainMember(secondId, -1)
                assertEquals(original.reversed(), userPreferences.singboxChainProfileIds)
            }
            moveSingboxChainMember(secondId, -1)
            assertEquals(original, preferencesStore.load().singboxChainProfileIds)
        }
    }

    @Test
    fun `connected singbox choices persist for the next start without changing engine`() {
        val third = cachedSource("Third", 2)
        with(desktop) {
            subscriptionGroups = groups + third
            selectSubscriptionProfile(first.profiles.first())
            val engine = userPreferences.effectiveManualEngineId()
            val secondId = second.profiles.first().id
            val thirdId = third.profiles.first().id
            connectionSnapshot = connectionSnapshot.copy(state = State.VERIFIED)
            changeSingboxChainMember(secondId, add = true)
            changeSingboxChainMember(thirdId, add = true)
            moveSingboxChainMember(secondId, 1)
            assertEquals(listOf(thirdId, secondId), preferencesStore.load().singboxChainProfileIds)
            changeSingboxChainMember(secondId, add = false)
            assertEquals(listOf(thirdId), preferencesStore.load().singboxChainProfileIds)
            selectSubscriptionProfile(second.profiles.first())
            assertEquals(secondId, preferencesStore.load().selectedSingboxSubscriptionId())
            pinSingboxProfile(second.profiles.first(), true)
            assertEquals(secondId, preferencesStore.load().singboxPinnedProfileId)
            unpinSingboxProfile(secondId)
            assertNull(preferencesStore.load().singboxPinnedProfileId)
            selectAutomaticSingbox(first.id)
            assertEquals(first.id, preferencesStore.load().singboxAutoGroupId)
            selectAutomaticSingbox()
            assertEquals(true, preferencesStore.load().singboxAutoSelect)
            assertEquals(engine, userPreferences.effectiveManualEngineId())
            assertEquals(State.VERIFIED, connectionSnapshot.state)
        }
    }

    @Test
    fun `removing the active automatic subscription falls back to remaining profiles and forgets only its filter`() {
        val first = autoSubscription("first.example")
        val second = autoSubscription("second.example", order = 1)
        val initial = listOf(first, second)
        with(desktop) {
            subscriptionStore.save(initial)
            subscriptionGroups = initial
            setSingboxExcludedCountries(first.id, setOf("DE"))
            setSingboxExcludedCountries(second.id, setOf("JP"))
            selectAutomaticSingbox(first.id)
            val selection = userPreferences.singboxSelectionId
            assertEquals(first.id, preferencesStore.load().singboxAutoGroupId)
            assertEquals(first.profiles.size, singboxAutomaticPlan.getOrThrow().candidateCount)

            removeSubscription(first.id)

            val saved = preferencesStore.load()
            assertEquals(listOf(second.copy(userOrder = 0)), subscriptionStore.load())
            assertEquals(listOf(second.copy(userOrder = 0)), subscriptionGroups)
            assertEquals(second.profiles.size, singboxAutomaticPlan.getOrThrow().candidateCount)
            assertTrue(saved.singboxAutoSelect)
            assertEquals(selection, saved.singboxSelectionId)
            assertNull(saved.singboxAutoGroupId)
            assertEquals(mapOf(second.id to setOf("JP")), saved.singboxExcludedCountriesByGroup)
            assertEquals(saved, userPreferences)
        }
    }

    @Test
    fun `removing unrelated and remembered automatic groups keeps other policy and current manual pin`() {
        val first = autoSubscription("first.example")
        val second = autoSubscription("second.example", order = 1)
        val third = autoSubscription("third.example", order = 2)
        val initial = listOf(first, second, third)
        with(desktop) {
            subscriptionStore.save(initial)
            subscriptionGroups = initial
            setSingboxExcludedCountries(first.id, setOf("DE"))
            setSingboxExcludedCountries(second.id, setOf("JP"))
            setSingboxExcludedCountries(third.id, setOf("FR"))
            selectAutomaticSingbox(first.id)

            removeSubscription(second.id)
            val automatic = preferencesStore.load()
            assertEquals(first.id, automatic.singboxAutoGroupId)
            assertEquals(
                mapOf(first.id to setOf("DE"), third.id to setOf("FR")),
                automatic.singboxExcludedCountriesByGroup,
            )
            assertEquals(first.profiles.size, singboxAutomaticPlan.getOrThrow().candidateCount)

            val current = third.profiles.first()
            pinSingboxProfile(current, true)
            assertEquals(first.id, preferencesStore.load().singboxAutoGroupId)
            removeSubscription(first.id)

            val manual = preferencesStore.load()
            assertFalse(manual.singboxAutoSelect)
            assertEquals(current.id, manual.selectedSingboxSubscriptionId())
            assertEquals(current.id, manual.singboxPinnedProfileId)
            assertNull(manual.singboxAutoGroupId)
            assertEquals(mapOf(third.id to setOf("FR")), manual.singboxExcludedCountriesByGroup)
            assertEquals(listOf(third.copy(userOrder = 0)), subscriptionStore.load())
            assertEquals(manual, userPreferences)
        }
    }

    @Test
    fun `unpin write failure keeps selection without a new message and permits retry`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = groups
            val selected = first.profiles.first()
            pinSingboxProfile(selected, true)
            val before = userPreferences
            blockWrites(DesktopPaths.current.preferences()) {
                unpinSingboxProfile(selected.id)
                assertEquals(before, userPreferences)
                assertNull(profileSaveError)
            }
            assertEquals(before, preferencesStore.load())
            unpinSingboxProfile(selected.id)
            assertNull(profileSaveError)
            assertEquals(before.copy(singboxPinnedProfileId = null), userPreferences)
            assertEquals(userPreferences, preferencesStore.load())

            pinSingboxProfile(selected, true)
            profileSaveErrorMessage.setResource("desktop_action_chain_save")
            unpinSingboxProfile(selected.id)
            assertEquals(DesktopStrings.get("desktop_action_chain_save", "ru"), profileSaveError)
            assertEquals(before.copy(singboxPinnedProfileId = null), preferencesStore.load())
        }
    }

    @Test
    fun `moves respect boundaries and leave order unchanged after a failed write`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = groups
            moveSubscription("missing", 1)
            moveSubscription(first.id, -1)
            moveSubscription(second.id, 1)
            assertFalse(Files.exists(DesktopPaths.current.subscriptions()))
            moveSubscription(first.id, 1)
            val reordered = listOf(second.copy(userOrder = 0), first.copy(userOrder = 1))
            assertEquals(reordered, subscriptionGroups)
            assertEquals(reordered, subscriptionStore.load())
            blockWrites(DesktopPaths.current.subscriptions()) {
                moveSubscription(first.id, -1)
                assertEquals("Не удалось изменить порядок подписок.", subscriptionError)
                assertEquals(reordered, subscriptionGroups)
            }
            assertEquals(reordered, subscriptionStore.load())
        }
    }

    @Test
    fun `stale TLS consent cannot weaken a replaced or currently valid subscription`() {
        with(desktop) {
            val failed = second.copy(lastRefreshErrorCode = "tls_certificate")
            subscriptionGroups = listOf(first, failed)
            subscriptionStore.save(subscriptionGroups)
            val initial = subscriptionGroups
            allowInsecureTlsRetry(failed.copy(url = "https://other.example/list"))
            allowInsecureTlsRetry(first)
            refreshSubscription(failed.id, true)
            refreshSubscriptionBatch(listOf(failed.copy(allowInsecureTls = true)), "stale")
            assertNull(refreshingSubscriptionId)
            assertEquals(initial, subscriptionGroups)
            assertEquals(initial, subscriptionStore.load())
        }
    }

    @Test
    fun `catalog writes cannot race a refresh or restore and never overwrite an unavailable store`() {
        with(desktop) {
            val insecure = first.copy(allowInsecureTls = true)
            val failed = second.copy(lastRefreshErrorCode = "tls_certificate")
            subscriptionGroups = listOf(insecure, failed)
            subscriptionStore.save(subscriptionGroups)
            val initial = subscriptionGroups
            fun staleActions() {
                allowInsecureTlsRetry(failed)
                disableInsecureTls(insecure.id)
                toggleSubscriptionAutoUpdate(insecure.id, true)
                moveSubscription(insecure.id, 1)
                removeSubscription(failed.id)
                assertEquals(initial, subscriptionGroups)
                assertEquals(initial, subscriptionStore.load())
            }
            refreshingSubscriptionId = insecure.id
            staleActions()
            assertEquals(insecure.id, refreshingSubscriptionId)
            refreshingSubscriptionId = null
            desktopBackupRestoring = true
            staleActions()
            desktopBackupRestoring = false
            subscriptionStoreAvailable = false
            staleActions()
            subscriptionStoreAvailable = true
            disableInsecureTls(insecure.id)
            assertEquals(listOf(first, failed), subscriptionStore.load())
            toggleSubscriptionAutoUpdate(first.id, true)
            assertEquals(listOf(first.copy(autoUpdate = true), failed), subscriptionStore.load())
        }
    }

    @Test
    fun `changing a profile requires a completely idle connection and a parseable profile`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val idle = connectionSnapshot
            val selected = first.profiles.first()
            val transitions = listOf(
                idle.copy(state = State.STARTING),
                idle.copy(operationPending = true),
                idle.copy(disconnecting = true),
            )
            for (busy in transitions) {
                subscriptionError = null
                connectionSnapshot = busy
                selectSubscriptionProfile(selected)
                assertEquals("Отключите sing-box перед сменой сервера подписки.", subscriptionError)
                assertNull(profile)
            }
            connectionSnapshot = idle
            val malformed = selected.copy(profileJson = "{}")
            subscriptionGroups = listOf(first.copy(profiles = listOf(malformed)))
            selectSubscriptionProfile(malformed)
            assertEquals("Этот сервер подписки не поддерживается desktop.", subscriptionError)
            assertNull(profile)
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
        }
    }

    @Test
    fun `a removed selected endpoint cannot reconnect even if its preference cannot be cleared`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = groups
            subscriptionStore.save(groups)
            val removed = first.profiles.first()
            selectSubscriptionProfile(removed)
            assertEquals(removed.profileJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
            val before = preferencesStore.load()
            blockWrites(DesktopPaths.current.preferences()) { removeSubscription(first.id) }
            // Removing the first group compacts the remaining user order to zero.
            val remaining = listOf(second.copy(userOrder = 0))
            assertEquals(remaining, subscriptionGroups)
            assertEquals(remaining, subscriptionStore.load())
            assertEquals(before, preferencesStore.load())
            assertNull(profile)
            assertEquals(true, resolveConfiguredSingbox().isFailure)
            selectSubscriptionProfile(removed)
            assertEquals("Сервер подписки изменился или удалён. Выберите его заново.", subscriptionError)
            assertNull(profile)
            assertEquals(before, preferencesStore.load())
            selectSubscriptionProfile(second.profiles.first())
            assertNull(subscriptionError)
            assertEquals(second.profiles.first().profileJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
        }
    }

    @Test
    fun `a stale server row cannot change the selection during a refresh or restore`() {
        with(desktop) {
            subscriptionGroups = groups
            val target = first.profiles.first()
            refreshingSubscriptionId = first.id
            selectSubscriptionProfile(target)
            refreshingSubscriptionId = null
            desktopBackupRestoring = true
            selectSubscriptionProfile(target)
            desktopBackupRestoring = false
            subscriptionStoreAvailable = false
            selectSubscriptionProfile(target)
            assertNull(profile)
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
            subscriptionStoreAvailable = true
            selectSubscriptionProfile(target)
            assertEquals(target.profileJson, profile?.sourceJson)
            assertEquals(target.id, selectedSubscriptionProfileId)
        }
    }

    @Test
    fun `removing another source only drops the wrappers owned by it`() {
        with(desktop) {
            subscriptionGroups = groups
            val primary = first.profiles.first()
            val retained = first.profiles.last().id
            val wrappers = listOf(retained, second.profiles.first().id)
            userPreferences = userPreferences.copy(singboxChainProfileIds = wrappers)
            selectSubscriptionProfile(primary)
            val current = checkNotNull(profile)
            removeSubscription(second.id)
            assertSame(current, profile)
            assertEquals(primary.id, selectedSubscriptionProfileId)
            assertEquals(listOf(retained), preferencesStore.load().singboxChainProfileIds)
            assertEquals(listOf(first), subscriptionStore.load())
        }
    }

    @Test
    fun `removing a source without a selection does not write new preferences`() {
        with(desktop) {
            subscriptionGroups = groups
            removeSubscription(second.id)
            assertEquals(listOf(first), subscriptionStore.load())
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
        }
    }

    @Test
    fun `a tunnel starting while the file picker is open cannot replace the selected profile`() {
        with(desktop) {
            val before = SingboxDesktopProfile.parse(first.profiles.first().profileJson)
            val after = first.profiles.last()
            profile = before
            val file = home.resolve("candidate.json")
            Files.writeString(file, after.profileJson)
            val idle = proxyConnectionSnapshot
            var picks = 0
            ui = DesktopAppUiOverrides(
                chooseSingboxProfileFile = {
                    picks++
                    proxyConnectionSnapshot = idle.copy(state = State.STARTING, operationPending = true)
                    file.toFile()
                },
            )
            importSingboxProfile()
            assertSame(before, profile)
            assertEquals(1, picks)
            importSingboxProfile()
            assertEquals(1, picks)
            saveSingboxProfileSelection()
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
            proxyConnectionSnapshot = idle
            ui = DesktopAppUiOverrides(chooseSingboxProfileFile = { file.toFile() })
            importSingboxProfile()
            awaitUi { singboxProfileImportJob?.isCompleted == true }
            assertEquals(after.profileJson, profile?.sourceJson)
            saveSingboxProfileSelection()
            assertEquals(profileId, preferencesStore.load().singboxSelectionId)
        }
    }

    @Test
    fun `saved preview is rejected when another profile is already active or the saved file disappears`() {
        val candidate = SingboxDesktopProfile.parse(first.profiles.first().profileJson)
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            singboxProfileStore.save(candidate)
            val initialPreferences = userPreferences
            profile = candidate
            saveSavedSingboxPreview(candidate)
            assertEquals("Выбор профиля изменился. Выберите профиль заново.", profileSaveError)
            assertSame(candidate, profile)
            assertEquals(initialPreferences, userPreferences)

            profile = null
            singboxProfileStore.save(null)
            saveSavedSingboxPreview(candidate)
            assertEquals("Сохранённый локальный профиль изменился или недоступен.", profileSaveError)
            assertNull(profile)
            assertEquals(initialPreferences, userPreferences)
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
        }
    }
}
