package ru.ozero.app.ui.settings.engines.singbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingboxEngineSettingsViewModelTestingStateTest {

    @Test
    fun `completion ignores unknown duplicate and stale callbacks without clearing a group early`() {
        var current = true
        val state = MutableStateFlow(
            SingboxSettingsUiState(isPinging = setOf(7L), pendingProfileIds = setOf(1L, 2L)),
        )
        val trackerClass = Class.forName("ru.ozero.app.ui.settings.engines.singbox.GroupProbeCompletionTracker")
        val constructor = trackerClass.getDeclaredConstructor(
            List::class.java,
            MutableStateFlow::class.java,
            Function0::class.java,
            Any::class.java,
        ).apply { isAccessible = true }
        val isCurrent: () -> Boolean = { current }
        val tracker = constructor.newInstance(
            listOf(ProxyProfile(1L, 7L, "one", byteArrayOf(1), 0), ProxyProfile(2L, 7L, "two", byteArrayOf(2), 0)),
            state,
            isCurrent,
            Any(),
        )
        val complete = trackerClass.getDeclaredMethod("complete", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }

        complete.invoke(tracker, 99L)
        complete.invoke(tracker, 1L)
        complete.invoke(tracker, 1L)
        assertEquals(setOf(7L), state.value.isPinging)
        assertEquals(setOf(2L), state.value.pendingProfileIds)
        current = false
        complete.invoke(tracker, 2L)
        assertEquals(setOf(7L), state.value.isPinging)
        assertEquals(setOf(2L), state.value.pendingProfileIds)
        current = true
        complete.invoke(tracker, 2L)
        assertTrue(state.value.isPinging.isEmpty())
        assertTrue(state.value.pendingProfileIds.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `overlapping testing callbacks keep spinner visible until all probes finish`() = runTest {
        val state = MutableStateFlow(SingboxSettingsUiState())
        val groups = mockk<SubscriptionGroupDao>()
        val profiles = mockk<ProxyProfileDao>()
        val probe = mockk<SingboxProbeService>()
        val profile = ProxyProfile(42L, 7L, "one", byteArrayOf(1), 0)
        coEvery { profiles.getByGroupId(7L) } returns listOf(profile)
        coEvery { profiles.countByGroupId(7L) } returns 1
        coEvery { profiles.getByGroupIdLimited(7L, any()) } returns listOf(profile)
        coEvery { probe.probeAndAutoSelect(any(), any(), any(), false) } coAnswers {
            val callback = secondArg<(Long, Boolean) -> Unit>()
            callback(42L, true)
            callback(42L, true)
            assertTrue(42L in state.value.testingProfileIds)
            callback(42L, false)
            assertTrue(42L in state.value.testingProfileIds)
            callback(42L, false)
            assertFalse(42L in state.value.testingProfileIds)
        }

        SingboxSettingsProbes(this, state, groups, profiles, probe).onPing(7L)
        advanceUntilIdle()
        coVerify(exactly = 1) { probe.probeAndAutoSelect(listOf(profile), any(), any(), false) }
    }
}
