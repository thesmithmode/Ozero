package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.singboxChainTestViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import java.text.DateFormat
import java.util.Date

abstract class SingboxProfilesComposeFixture {
    @get:Rule
    val compose = createComposeRule()

    protected val app get() = ApplicationProvider.getApplicationContext<Application>()
    protected val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
    protected val chainModel = singboxChainTestViewModel()
    protected val group = SubscriptionGroup(id = 8, name = "Routes", subscriptionUrl = "https://example.org/list")
    protected val state = MutableStateFlow(SingboxSettingsUiState(groups = listOf(group)))

    protected fun render(initial: SingboxSettingsUiState = state.value) {
        state.value = initial
        every { model.state } returns state
        every { model.onSetExcludedCountries(any(), any()) } answers { kotlinx.coroutines.CompletableDeferred(true) }
        compose.setContent {
            OzeroTheme {
                SingboxEngineSettingsScreen(onBack = {}, viewModel = model, chainViewModel = chainModel)
            }
        }
    }

    protected fun update(change: SingboxSettingsUiState.() -> SingboxSettingsUiState) {
        compose.runOnIdle { state.value = state.value.change() }
        compose.waitForIdle()
    }

    protected fun profile(id: Long, name: String, latency: Int = -1, error: String? = null) =
        ProxyProfile(id, group.id, name, byteArrayOf(), 0, latencyMs = latency, probeError = error)

    protected fun text(id: Int) = compose.onNodeWithText(app.getString(id))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w720dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxProfilesComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun missingPinnedProfileDoesNotMarkReplacementAsSelectedOrPinned() {
        val target = profile(11, "Berlin")
        render(
            state.value.copy(
                expandedGroupId = group.id, allProfiles = listOf(target),
                groupProfiles = mapOf(group.id to listOf(target)), selectedProfileId = target.id,
                pinnedProfileId = target.id, pinnedProfile = null,
            ),
        )
        val row = compose.onNodeWithText("Berlin")
        row.assertIsNotSelected()
        compose.onNodeWithTag("singbox-profile-menu-${target.id}").performClick()
        text(R.string.saved_strategy_pin).assertExists().performClick()
        verify(exactly = 1) { model.onPinProfile(target) }
        update { copy(pinnedProfile = target) }
        row.assertIsSelected()
        compose.onNodeWithTag("singbox-profile-menu-${target.id}").performClick()
        text(R.string.saved_strategy_unpin).assertExists().performClick()
        verify(exactly = 1) { model.onUnpinProfile(target.id) }
    }

    @Test
    fun `unnamed and named unavailable steps stay removable when the catalogue is empty`() {
        render(
            state.value.copy(
                chainProfileIds = listOf(99L, 2L),
                unavailableChainNames = mapOf(2L to "Berlin"),
            ),
        )
        compose.onNodeWithText("Berlin").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.singbox_chain_step, 1)).assertIsDisplayed()
        compose.onNodeWithText("99").assertDoesNotExist()
        compose.onNodeWithTag("singbox_chain_add").assertIsNotEnabled()
        val remove = compose.onAllNodesWithContentDescription(app.getString(R.string.singbox_chain_remove))
        remove.assertCountEquals(2)
        remove[0].performClick()
        verify(exactly = 1) { model.onChainProfileRemove(99L) }
        remove[1].performClick()
        verify(exactly = 1) { model.onChainProfileRemove(2L) }
    }

    @Test
    fun `chain shows missing entries and excludes active profile while offering unused profiles`() {
        val active = profile(1, "Active")
        val first = profile(2, "First")
        val second = profile(3, "Second")
        val spare = profile(4, "Spare")
        render(
            state.value.copy(
                allProfiles = listOf(active, first, second, spare),
                selectedProfileId = active.id,
                chainProfileIds = listOf(99L, active.id, first.id, second.id),
            ),
        )

        compose.onNodeWithText(app.getString(R.string.singbox_current_server, active.name)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.singbox_chain_step, 1)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.singbox_chain_step, 2)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.singbox_chain_step, 3)).assertIsDisplayed()
        val remove = compose.onAllNodesWithContentDescription(app.getString(R.string.singbox_chain_remove))
        remove.assertCountEquals(3)
        remove[2].performClick()
        verify(exactly = 1) { model.onChainProfileRemove(second.id) }

        val add = compose.onNodeWithTag("singbox_chain_add")
        add.assertIsEnabled().performClick()
        compose.onNodeWithText(active.name).assertDoesNotExist()
        compose.onAllNodesWithText(first.name).assertCountEquals(1)
        compose.onNodeWithText(spare.name).assertIsDisplayed()
        text(R.string.singbox_cancel).performClick()
        verify(exactly = 0) { model.onChainProfileAdd(any()) }
        add.performClick()
        compose.onNodeWithText(spare.name).performClick()
        verify(exactly = 1) { model.onChainProfileAdd(spare) }

        update { copy(chainProfileIds = listOf(first.id, second.id, spare.id)) }
        add.assertIsNotEnabled()
        update { copy(chainProfileIds = emptyList(), isAutoSelectMode = true) }
        text(R.string.singbox_chain_empty).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.singbox_current_server, active.name)).assertDoesNotExist()
        compose.onNodeWithTag("singbox_auto_mode_item").performClick()
        verify { model.onSetAutoSelect(true) }
    }

    @Test
    @Config(qualifiers = "w360dp-h1100dp")
    fun groupAutoManualSelectionAndPinOptionsDispatchThroughAndroidAdapter() {
        val target = profile(11, "Berlin")
        render(
            state.value.copy(
                expandedGroupId = group.id, allProfiles = listOf(target),
                groupProfiles = mapOf(group.id to listOf(target)),
            ),
        )
        compose.onNodeWithTag("singbox-group-auto-${group.id}").performClick()
        verify(exactly = 1) { model.onSelectAutoGroup(group.id) }
        compose.onNodeWithText("Berlin").performClick()
        verify(exactly = 1) { model.onProfileSelect(target) }
        compose.onNodeWithTag("singbox-profile-menu-${target.id}").performClick()
        text(R.string.saved_strategy_pin).performClick()
        verify(exactly = 1) { model.onPinProfile(target) }
        update { copy(pinnedProfileId = target.id, pinnedProfile = target) }
        compose.onNodeWithTag("singbox-profile-menu-${target.id}").performClick()
        text(R.string.saved_strategy_unpin).performClick()
        verify(exactly = 1) { model.onUnpinProfile(target.id) }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp")
    fun groupControlsRemainReachableOnCompactAndroidScreen() {
        val target = profile(11, "Berlin")
        render(
            state.value.copy(
                expandedGroupId = group.id, allProfiles = listOf(target),
                groupProfiles = mapOf(group.id to listOf(target)),
            ),
        )
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("singbox-group-auto-${group.id}"))
        compose.onNodeWithTag("singbox-group-auto-${group.id}").performClick()
        verify(exactly = 1) { model.onSelectAutoGroup(group.id) }
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("singbox-profile-menu-${target.id}"))
        compose.onNodeWithText("Berlin").performClick()
        verify(exactly = 1) { model.onProfileSelect(target) }
        compose.onNodeWithTag("singbox-profile-menu-${target.id}").performClick()
        text(R.string.saved_strategy_pin).performClick()
        verify(exactly = 1) { model.onPinProfile(target) }
    }

    @Test
    @Config(qualifiers = "w360dp-h1100dp")
    fun expandedGroupCanPinAProfileOutsideTheGlobalWindow() {
        val target = profile(2001, "Berlin")
        render(
            state.value.copy(
                expandedGroupId = group.id,
                allProfiles = listOf(profile(1, "Elsewhere")),
                groupProfiles = mapOf(group.id to listOf(target)),
            ),
        )
        compose.onNodeWithTag("singbox-profile-menu-${target.id}").performClick()
        text(R.string.saved_strategy_pin).performClick()
        verify(exactly = 1) { model.onPinProfile(target) }
    }

    @Test
    fun autoRowFollowsGroupPresenceEvenWithMissingPin() {
        render(state.value.copy(groups = emptyList(), pinnedProfileId = 99L, selectedProfileId = 99L))
        compose.onNodeWithTag("singbox_auto_mode_item").assertDoesNotExist()
        compose.onNodeWithTag("singbox_auto_divider").assertDoesNotExist()
        compose.onNodeWithTag("singbox_more_button").assertDoesNotExist()
        update { copy(groups = listOf(group)) }
        compose.onNodeWithTag("singbox_auto_mode_item").assertExists()
        compose.onNodeWithTag("singbox_auto_divider").assertExists()
    }

    @Test
    @Config(qualifiers = "w360dp-h1100dp")
    fun missingPinnedProfileCanBeUnpinnedThroughAndroidOptions() {
        state.value = state.value.copy(pinnedProfileId = 99L, selectedProfileId = 99L)
        every { model.state } returns state
        val advanced = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            OzeroTheme {
                if (advanced.value) {
                    SingboxAdvancedSettingsScreen(onBack = { advanced.value = false }, viewModel = model)
                } else {
                    SingboxEngineSettingsScreen(
                        onBack = {}, onOpenAdvanced = { advanced.value = true },
                        viewModel = model, chainViewModel = chainModel,
                    )
                }
            }
        }
        compose.onNodeWithTag("singbox_advanced_settings_button").performClick()
        compose.onNodeWithTag("singbox_advanced_more_button").performClick()
        text(R.string.saved_strategy_unpin).performClick()
        verify(exactly = 1) { model.onUnpinProfile(99L) }
    }

    @Test
    @Config(qualifiers = "w360dp-h1100dp")
    fun countryOptionsSaveOneCompleteSetThroughAndroidAdapter() {
        val profiles = listOf(profile(11, "🇩🇪 Berlin"), profile(12, "🇫🇷 Paris"))
        render(
            state.value.copy(
                expandedGroupId = group.id, allProfiles = profiles,
                groupProfiles = mapOf(group.id to profiles), excludedCountriesByGroup = mapOf(group.id to setOf("DE")),
            ),
        )
        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("singbox-country-FR").assertIsOff().performClick().assertIsOn()
        text(R.string.singbox_save_button).performClick()
        verify(exactly = 1) { model.onSetExcludedCountries(group.id, setOf("FR")) }
    }

    @Test
    fun staleCountryExclusionCanBeClearedAfterDiscardingAnEdit() {
        render(state.value.copy(excludedCountriesByGroup = mapOf(group.id to setOf("DE"))))
        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().performClick().assertIsOff()
        text(R.string.singbox_cancel).performClick()
        verify(exactly = 0) { model.onSetExcludedCountries(any(), any()) }

        compose.onNodeWithTag("singbox-group-menu-${group.id}").performClick()
        text(R.string.singbox_exclude_countries).performClick()
        compose.onNodeWithTag("singbox-country-DE").assertIsOn().performClick().assertIsOff()
        text(R.string.singbox_save_button).performClick()
        verify(exactly = 1) { model.onSetExcludedCountries(group.id, emptySet()) }
    }

    @Test
    fun `expanded profiles hide stale latency during a probe and dispatch the original profile`() {
        val target = profile(1, "West | SNI: edge.example | Fast", 37)
        val pending = profile(2, "Queued", 89)
        val profiles = listOf(target, pending, profile(3, "New"))
        render(
            state.value.copy(
                expandedGroupId = group.id,
                groupProfiles = mapOf(group.id to profiles),
                selectedProfileId = pending.id,
                testingProfileIds = setOf(target.id),
                pendingProfileIds = setOf(pending.id),
            ),
        )
        compose.onNodeWithText("37 ms").assertDoesNotExist()
        compose.onNodeWithText("89 ms").assertDoesNotExist()
        text(R.string.singbox_latency_untested).assertIsDisplayed()
        compose.onNodeWithText("West · Fast").assertIsDisplayed()
        compose.onNodeWithText("edge.example").performClick()
        verify { model.onProfileSelect(target) }

        update { copy(testingProfileIds = emptySet(), pendingProfileIds = emptySet()) }
        compose.onNodeWithText("37 ms").assertIsDisplayed()
        compose.onNodeWithText("89 ms").assertIsDisplayed()
        compose.onNodeWithText(group.name).performClick()
        verify { model.onGroupExpand(group.id) }
        update { copy(expandedGroupId = null) }
        compose.onNodeWithText("edge.example").assertDoesNotExist()
    }

    @Test
    fun `failed probes distinguish protocol timeout busy and certificate errors from generic failures`() {
        val cases = listOf(
            SingboxProbeService.PROBE_ERROR_UNSUPPORTED to R.string.singbox_latency_unsupported,
            SingboxProbeService.PROBE_ERROR_TIMEOUT to R.string.singbox_latency_timeout,
            SingboxProbeService.PROBE_ERROR_RUNTIME_BUSY to R.string.singbox_latency_runtime_busy,
            SingboxProbeService.PROBE_ERROR_TLS to R.string.singbox_latency_tls,
            SingboxProbeService.PROBE_ERROR_FAILED to R.string.singbox_latency_failed,
            null to R.string.singbox_latency_failed,
        )
        val profiles = cases.mapIndexed { index, (error, _) ->
            profile(index + 1L, "Route $index", SingboxProbeService.LATENCY_FAILED, error)
        }
        render(state.value.copy(expandedGroupId = group.id, groupProfiles = mapOf(group.id to profiles)))

        cases.groupingBy { it.second }.eachCount().forEach { (resource, count) ->
            compose.onAllNodesWithText(app.getString(resource)).assertCountEquals(count)
        }
        text(R.string.singbox_no_profiles_hint).assertDoesNotExist()
    }

    @Test
    fun `subscription errors retain previous update details while the active failure takes precedence`() {
        val timestamp = 1_700_000_000_000L
        val updated = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timestamp))
        val cases = listOf(
            SubscriptionRefreshErrorCode.TLS_CERTIFICATE to R.string.singbox_refresh_error_tls_certificate,
            SubscriptionRefreshErrorCode.DNS to R.string.singbox_refresh_error_dns,
            SubscriptionRefreshErrorCode.TIMEOUT to R.string.singbox_refresh_error_timeout,
            SubscriptionRefreshErrorCode.HTTP to R.string.singbox_refresh_error_http,
            SubscriptionRefreshErrorCode.NO_PROFILES to R.string.singbox_refresh_error_no_profiles,
            SubscriptionRefreshErrorCode.BODY_TOO_LARGE to R.string.singbox_refresh_error_body_too_large,
            SubscriptionRefreshErrorCode.INVALID_URL to R.string.singbox_refresh_error_invalid_url,
            SubscriptionRefreshErrorCode.NETWORK to R.string.singbox_refresh_error_network,
            "other" to R.string.singbox_refresh_error_unknown,
        )
        val groups = cases.mapIndexed { index, (code, _) ->
            group.copy(
                id = index + 1L,
                name = "List $index",
                lastUpdated = timestamp,
                lastServerCount = index,
                lastRefreshErrorCode = code
            )
        }
        render(state.value.copy(groups = groups, expandedGroupId = 1, groupRefreshErrors = mapOf(1L to "dns")))
        cases.forEachIndexed { index, (_, resource) ->
            compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("singbox-group-auto-${groups[index].id}"))
            compose.onNodeWithText(
                app.getString(
                    R.string.singbox_group_status_error_after_update,
                    updated,
                    index,
                    app.getString(resource)
                ),
            ).assertExists()
        }
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("singbox-group-auto-1"))
        compose.onNodeWithText(
            app.getString(R.string.singbox_refresh_error, app.getString(R.string.singbox_refresh_error_dns)),
        ).assertExists()
        text(R.string.singbox_no_profiles_hint).assertDoesNotExist()
        update {
            copy(groups = listOf(groups.first().copy(lastRefreshErrorCode = null)), groupRefreshErrors = emptyMap())
        }
        compose.onNodeWithText(app.getString(R.string.singbox_group_status_updated, updated, 0)).assertExists()
        text(R.string.singbox_no_profiles_hint).assertIsDisplayed()
    }

    @Test
    fun `group refresh and probe cancellation are separate and deletion needs confirmation`() {
        render(state.value.copy(expandedGroupId = group.id))
        text(R.string.singbox_group_status_never).assertExists()
        compose.onNodeWithContentDescription(app.getString(R.string.singbox_group_refresh)).performClick()
        verify { model.onRefresh(group.id) }
        compose.onNode(hasText(app.getString(R.string.singbox_group_ping)) and hasParent(hasText(group.name)))
            .performClick()
        verify { model.onPing(group.id) }
        update { copy(isRefreshing = setOf(group.id)) }
        text(R.string.singbox_no_profiles_hint).assertDoesNotExist()
        compose.onNodeWithTag("singbox_cancel_refresh_button").performClick()
        verify { model.onCancel(refresh = true) }
        update { copy(isRefreshing = emptySet(), isPinging = setOf(group.id)) }
        compose.onNodeWithTag("singbox_cancel_ping_button").performClick()
        verify { model.onCancel(ping = true) }
        update { copy(isPinging = emptySet()) }
        val delete = compose.onNodeWithTag("singbox_delete_group_${group.id}")
        delete.performClick()
        compose.onNodeWithText(app.getString(R.string.singbox_group_delete_confirm_message, group.name))
            .assertIsDisplayed()
        text(R.string.singbox_cancel).performClick()
        verify(exactly = 0) { model.onDeleteGroup(any()) }
        delete.performClick()
        text(R.string.singbox_group_delete).performClick()
        verify(exactly = 1) { model.onDeleteGroup(group) }
        text(R.string.singbox_group_delete_confirm_title).assertDoesNotExist()
    }

    @Test
    fun `bulk probes and insecure refresh use distinct confirmation paths`() {
        render()
        val ping = compose.onNodeWithTag("singbox_ping_all_button")
        ping.performClick()
        text(R.string.singbox_probe_all_privacy_message).assertIsDisplayed()
        text(R.string.singbox_cancel).performClick()
        verify(exactly = 0) { model.onPing() }
        ping.performClick()
        compose.onNode(
            hasText(app.getString(R.string.singbox_probe_all_privacy_confirm)) and hasAnyAncestor(isDialog()),
        ).performClick()
        verify(exactly = 1) { model.onPing() }
        compose.onNodeWithTag("singbox_refresh_all_button").performClick()
        verify { model.onRefresh() }

        update { copy(pendingInsecureRefreshGroupId = group.id) }
        text(R.string.singbox_insecure_retry_message).assertIsDisplayed()
        text(R.string.singbox_cancel).performClick()
        verify { model.onConfirmInsecureRefresh(false) }
        verify(exactly = 0) { model.onConfirmInsecureRefresh(true) }
        text(R.string.singbox_insecure_retry_confirm).performClick()
        verify(exactly = 1) { model.onConfirmInsecureRefresh(true) }
    }

    @Test
    fun restoredChainCanBeReorderedBeforeGroupsFinishLoading() {
        val first = profile(11, "First")
        val middle = profile(12, "Middle")
        val last = profile(13, "Last")
        val ids = listOf(first.id, middle.id, last.id)
        render(
            state.value.copy(
                groups = emptyList(),
                allProfiles = listOf(first, middle, last),
                chainProfileIds = ids,
            ),
        )
        val firstUp = compose.onNodeWithTag("android-singbox-chain-${first.id}-up")
        val middleUp = compose.onNodeWithTag("android-singbox-chain-${middle.id}-up")
        val middleDown = compose.onNodeWithTag("android-singbox-chain-${middle.id}-down")
        val lastDown = compose.onNodeWithTag("android-singbox-chain-${last.id}-down")
        firstUp.assertIsNotEnabled()
        lastDown.assertIsNotEnabled()
        compose.onNodeWithTag("singbox_chain_add").assertIsNotEnabled()
        compose.onAllNodesWithContentDescription(app.getString(R.string.singbox_chain_remove)).assertCountEquals(3)
        middleUp.assertIsEnabled().performClick()
        verify(exactly = 1) { model.onChainProfileMove(middle.id, -1) }
        update { copy(chainProfileIds = listOf(middle.id, first.id, last.id)) }
        middleDown.assertIsEnabled().performClick()
        verify(exactly = 1) { model.onChainProfileMove(middle.id, 1) }
        verify(exactly = 0) { model.onChainProfileRemove(any()) }
        update { copy(chainProfileIds = ids, groups = listOf(group), selectedProfileId = middle.id) }
        compose.onNodeWithText(app.getString(R.string.singbox_current_server, middle.name)).assertExists()
        compose.onNodeWithText(middle.name).assertDoesNotExist()
        compose.onAllNodesWithContentDescription(app.getString(R.string.singbox_chain_remove)).assertCountEquals(2)
    }

    @Test
    fun rowCancellationPrioritizesRefreshThenProbeAndRestoresCachedProfiles() {
        val failed = group.copy(lastRefreshErrorCode = SubscriptionRefreshErrorCode.NETWORK)
        val cached = profile(17, "Cached", 0)
        render(
            state.value.copy(
                groups = listOf(failed),
                expandedGroupId = group.id,
                groupProfiles = mapOf(group.id to listOf(cached)),
                isRefreshing = setOf(group.id),
                isPinging = setOf(group.id),
            ),
        )
        val cancel = compose.onNodeWithTag("singbox-group-cancel-${group.id}")
        val network = app.getString(R.string.singbox_refresh_error_network)
        val error = compose.onNodeWithText(app.getString(R.string.singbox_refresh_error, network))
        error.assertExists()
        cancel.assertIsEnabled().performClick()
        verify(exactly = 1) { model.onCancel(refresh = true) }
        verify(exactly = 0) { model.onCancel(ping = true) }
        update { copy(isRefreshing = emptySet(), pendingProfileIds = setOf(cached.id)) }
        compose.onNodeWithText("0 ms").assertDoesNotExist()
        cancel.assertIsEnabled().performClick()
        verify(exactly = 1) { model.onCancel(ping = true) }
        update {
            copy(
                groups = listOf(group.copy(subscriptionUrl = "")),
                isPinging = emptySet(),
                pendingProfileIds = emptySet(),
            )
        }
        error.assertDoesNotExist()
        compose.onNodeWithContentDescription(app.getString(R.string.singbox_group_refresh)).assertDoesNotExist()
        compose.onNodeWithTag("singbox_refresh_all_button").assertIsNotEnabled()
        compose.onNodeWithTag("singbox_ping_all_button").assertIsEnabled()
        compose.onNodeWithText("0 ms").assertIsDisplayed()
        compose.onNodeWithText(cached.name).performClick()
        verify(exactly = 1) { model.onProfileSelect(cached) }
    }

    @Test
    fun emptySubscriptionHintIsSuppressedDuringRefreshAndRestoredOnlyAfterTheErrorClears() {
        render(state.value.copy(expandedGroupId = group.id))
        val hint = text(R.string.singbox_no_profiles_hint)
        hint.assertExists()
        update { copy(isRefreshing = setOf(group.id)) }
        hint.assertDoesNotExist()
        val failure = compose.onNodeWithText(
            app.getString(R.string.singbox_refresh_error, app.getString(R.string.singbox_refresh_error_http)),
        )
        update {
            copy(isRefreshing = emptySet(), groupRefreshErrors = mapOf(group.id to SubscriptionRefreshErrorCode.HTTP))
        }
        hint.assertDoesNotExist()
        failure.assertExists()
        update { copy(groupRefreshErrors = emptyMap()) }
        failure.assertDoesNotExist()
        hint.assertExists()
        val fresh = profile(12, "Fresh")
        update { copy(groupProfiles = mapOf(group.id to listOf(fresh))) }
        hint.assertDoesNotExist()
        compose.onNodeWithText(fresh.name).assertExists()
    }

    @Test
    fun removingGroupWhileDeleteConfirmationIsOpenDisablesConfirmation() {
        render()
        compose.onNodeWithTag("singbox_delete_group_${group.id}").performClick()
        val confirm = compose.onNode(
            hasText(app.getString(R.string.singbox_group_delete)) and hasAnyAncestor(isDialog()),
        )
        confirm.assertIsEnabled()
        update { copy(groups = emptyList()) }
        confirm.assertIsNotEnabled()
        text(R.string.singbox_cancel).performClick()
        verify(exactly = 0) { model.onDeleteGroup(any()) }
        text(R.string.singbox_group_delete_confirm_title).assertDoesNotExist()
    }

    @Test
    fun returningGroupCanBeDeletedAfterItsConfirmationWasTemporarilyDisabled() {
        render()
        compose.onNodeWithTag("singbox_delete_group_${group.id}").performClick()
        val confirm = compose.onNode(
            hasText(app.getString(R.string.singbox_group_delete)) and hasAnyAncestor(isDialog()),
        )
        update { copy(groups = emptyList()) }
        confirm.assertIsNotEnabled()
        verify(exactly = 0) { model.onDeleteGroup(any()) }
        update { copy(groups = listOf(group)) }
        confirm.assertIsEnabled().performClick()
        verify(exactly = 1) { model.onDeleteGroup(group) }
        text(R.string.singbox_group_delete_confirm_title).assertDoesNotExist()
    }

    @Test
    fun localAndRemoteGroupsKeepIndependentRefreshAndSelectionActions() {
        val local = group.copy(id = 9, name = "Local", subscriptionUrl = "")
        val localProfile = profile(21, "Imported").copy(groupId = local.id)
        render(
            state.value.copy(
                groups = listOf(local, group),
                expandedGroupId = local.id,
                groupProfiles = mapOf(local.id to listOf(localProfile)),
                allProfiles = listOf(localProfile),
                isAutoSelectMode = true,
            ),
        )
        compose.onAllNodesWithContentDescription(app.getString(R.string.singbox_group_refresh))
            .assertCountEquals(1)
        compose.onNodeWithTag("singbox_refresh_all_button").assertIsEnabled().performClick()
        verify(exactly = 1) { model.onRefresh() }
        compose.onNodeWithText(localProfile.name).performClick()
        verify(exactly = 1) { model.onProfileSelect(localProfile) }
        update { copy(isAutoSelectMode = false, selectedProfileId = localProfile.id) }
        compose.onNodeWithText(app.getString(R.string.singbox_current_server, localProfile.name)).assertExists()
        compose.onNodeWithTag("singbox_auto_mode_item").performClick()
        verify(exactly = 1) { model.onSetAutoSelect(true) }
        update { copy(isAutoSelectMode = true) }
        compose.onNodeWithText(app.getString(R.string.singbox_current_server, localProfile.name)).assertDoesNotExist()
    }

    @Test
    fun mainScreenNavigationDispatchesBackAndAdvancedIndependently() {
        var backs = 0
        var advanced = 0
        every { model.state } returns state
        compose.setContent {
            OzeroTheme {
                SingboxEngineSettingsScreen(
                    onBack = { backs++ }, onOpenAdvanced = { advanced++ },
                    viewModel = model, chainViewModel = chainModel,
                )
            }
        }

        compose.onNodeWithTag("singbox_advanced_settings_button").performClick()
        compose.onNodeWithTag("singbox_back_button").performClick()
        compose.runOnIdle {
            org.junit.Assert.assertEquals(1, advanced)
            org.junit.Assert.assertEquals(1, backs)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w720dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxProfilesFormsComposeTest : SingboxProfilesComposeFixture() {
    @Test
    fun `manual import routes name and content separately and explains each validation failure`() {
        render(state.value.copy(showAddManualLinksDialog = true))
        val fields = compose.onAllNodes(hasSetTextAction())
        fields.assertCountEquals(2)
        fields[0].performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("Manual")) }
        fields[1].performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("invalid input")) }
        verify { model.onManualLinksFieldChanged(groupName = "Manual") }
        verify { model.onManualLinksFieldChanged(input = "invalid input") }
        listOf(
            "empty" to R.string.singbox_manual_links_error_empty,
            "unsupported" to R.string.singbox_manual_links_error_unsupported,
            "malformed" to R.string.singbox_manual_links_error_parse,
            "storage" to R.string.singbox_manual_links_error_storage,
        ).forEach { (error, resource) ->
            update { copy(manualLinksError = error) }
            text(resource).assertExists()
        }
        update { copy(savingManualLinks = true, manualLinksError = null, manualLinksInput = "pending input") }
        text(R.string.singbox_manual_links_name_hint).assertIsNotEnabled()
        compose.onNodeWithText("pending input").assertIsNotEnabled()
        text(R.string.singbox_save_button).assertIsNotEnabled()
        text(R.string.singbox_cancel).assertIsEnabled()
        verify(exactly = 0) { model.onConfirmManualLinks() }
        update { copy(savingManualLinks = false) }
        text(R.string.singbox_save_button).performClick()
        verify { model.onConfirmManualLinks() }
        text(R.string.singbox_cancel).performClick()
        verify { model.onShowAddManualLinksDialog(false) }
    }

    @Test
    fun `subscription form distinguishes empty input and forwards field changes to the view model`() {
        render(state.value.copy(showAddGroupDialog = true, addGroupError = "empty"))
        text(R.string.singbox_add_error_empty_fields).assertExists()
        update { copy(addGroupError = "network") }
        text(R.string.singbox_refresh_error_network).assertExists()
        text(R.string.singbox_refresh_error_invalid_url).assertDoesNotExist()
        update { copy(addGroupError = "storage") }
        text(R.string.singbox_manual_links_error_storage).assertExists()
        text(R.string.singbox_refresh_error_network).assertDoesNotExist()
        compose.onNodeWithTag("singbox_add_group_name").performSemanticsAction(SemanticsActions.SetText) {
            it(AnnotatedString("Weekly"))
        }
        compose.onNodeWithTag("singbox_add_group_url").performSemanticsAction(SemanticsActions.SetText) {
            it(AnnotatedString(group.subscriptionUrl))
        }
        verify { model.onAddGroupFieldChanged(name = "Weekly") }
        verify { model.onAddGroupFieldChanged(url = group.subscriptionUrl) }
        update { copy(addGroupError = null, addGroupName = "Weekly", addGroupUrl = group.subscriptionUrl) }
        text(R.string.singbox_add_error_empty_fields).assertDoesNotExist()
        update { copy(savingAddGroup = true) }
        compose.onNodeWithTag("singbox_add_group_confirm").assertIsNotEnabled()
        text(R.string.singbox_cancel).assertIsEnabled()
        verify(exactly = 0) { model.onAddGroupConfirm() }
        update { copy(savingAddGroup = false, addGroupError = "storage") }
        text(R.string.singbox_manual_links_error_storage).assertExists()
        compose.onNodeWithTag("singbox_add_group_confirm").assertIsEnabled().performClick()
        verify(exactly = 1) { model.onAddGroupConfirm() }
    }

    @Test
    fun manualMenuOpensFormAndRetainsCorrectedTextAfterFailedValidation() {
        every { model.onShowAddMenu(any()) } answers {
            state.value = state.value.copy(showAddMenu = firstArg())
        }
        every { model.onShowAddManualLinksDialog(any()) } answers {
            state.value = state.value.copy(showAddMenu = false, showAddManualLinksDialog = firstArg())
        }
        render()
        compose.onNodeWithTag("singbox_add_button").performClick()
        text(R.string.singbox_add_menu_manual).performClick()
        val inputs = compose.onAllNodes(hasSetTextAction())
        inputs.assertCountEquals(2)
        text(R.string.singbox_save_button).performClick()
        update { copy(manualLinksError = "empty") }
        text(R.string.singbox_manual_links_error_empty).assertExists()
        val corrected = "fixture://example.invalid"
        inputs[1].performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString(corrected)) }
        verify { model.onManualLinksFieldChanged(input = corrected) }
        update { copy(manualLinksError = null, manualLinksInput = corrected) }
        text(R.string.singbox_manual_links_error_empty).assertDoesNotExist()
        compose.onNodeWithText(corrected).assertExists()
        text(R.string.singbox_cancel).performClick()
        inputs.assertCountEquals(0)
        verify(exactly = 1) { model.onConfirmManualLinks() }
        verify(exactly = 0) { model.onAddGroupConfirm() }
    }

    @Test
    fun invalidSubscriptionCanBeDismissedWithoutConfirmingOrReopeningTheAddMenu() {
        every { model.onShowAddMenu(any()) } answers {
            state.value = state.value.copy(showAddMenu = firstArg())
        }
        every { model.onAddGroupDialog(any()) } answers {
            state.value = state.value.copy(showAddGroupDialog = firstArg())
        }
        render()
        compose.onNodeWithTag("singbox_add_button").performClick()
        text(R.string.singbox_add_menu_subscription).performClick()
        text(R.string.singbox_add_group_title).assertExists()
        text(R.string.singbox_add_menu_file).assertDoesNotExist()
        update { copy(addGroupName = "Draft", addGroupUrl = "invalid", addGroupError = "invalid_url") }
        text(R.string.singbox_refresh_error_invalid_url).assertExists()
        text(R.string.singbox_add_error_empty_fields).assertDoesNotExist()
        text(R.string.singbox_cancel).performClick()
        text(R.string.singbox_add_group_title).assertDoesNotExist()
        text(R.string.singbox_add_menu_file).assertDoesNotExist()
        verify(exactly = 1) { model.onShowAddMenu(false) }
        verify(exactly = 1) { model.onAddGroupDialog(false) }
        verify(exactly = 0) { model.onAddGroupConfirm() }
    }
}
