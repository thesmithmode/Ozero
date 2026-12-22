package ru.ozero.app.ui.settings.engines.singbox

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.dao.ProxyChainDao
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
        ).apply { isAccessible = true }
        val isCurrent: () -> Boolean = { current }
        val tracker = constructor.newInstance(
            listOf(ProxyProfile(1L, 7L, "one", byteArrayOf(1), 0), ProxyProfile(2L, 7L, "two", byteArrayOf(2), 0)),
            state,
            isCurrent,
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

    @Test
    fun `overlapping testing callbacks keep spinner visible until all probes finish`() = runTest {
        val vm = buildViewModel()
        val invokeTesting = vm.javaClass.getDeclaredMethod(
            "onProfileTestingChanged",
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
            .apply { isAccessible = true }
        val uiStateField = vm.javaClass.getDeclaredField("_uiState")
            .apply { isAccessible = true }
        val uiStateFlow = uiStateField.get(vm) as MutableStateFlow<*>

        invokeTesting.invoke(vm, 0L, 42L, true)
        invokeTesting.invoke(vm, 0L, 42L, true)
        assertTrue((uiStateFlow.value as SingboxSettingsUiState).testingProfileIds.contains(42L))

        invokeTesting.invoke(vm, 0L, 42L, false)
        assertTrue((uiStateFlow.value as SingboxSettingsUiState).testingProfileIds.contains(42L))

        invokeTesting.invoke(vm, 0L, 42L, false)
        assertFalse((uiStateFlow.value as SingboxSettingsUiState).testingProfileIds.contains(42L))
    }

    private fun buildViewModel(): SingboxEngineSettingsViewModel {
        val context = mockk<Context>(relaxed = true)
        val dataStore = flowDataStore(MutableStateFlow(mutablePreferencesOf()))
        val groupDao = mockk<SubscriptionGroupDao>()
        val profileDao = mockk<ProxyProfileDao>()
        val proxyChainDao = mockk<ProxyChainDao>()
        val rawUpdater = mockk<ru.ozero.singboxsubscription.RawUpdater>(relaxed = true)
        val groupSeeder = mockk<ru.ozero.singboxsubscription.GroupSeeder>(relaxed = true)
        val probeService = mockk<SingboxProbeService>(relaxed = true)

        every { groupDao.getAllFlow() } returns emptyFlow()
        every { profileDao.getAllLimitedFlow(2_000) } returns emptyFlow()
        every { proxyChainDao.getAllFlow() } returns emptyFlow()

        return SingboxEngineSettingsViewModel(
            appContext = context,
            dataStore = dataStore,
            groupDao = groupDao,
            profileDao = profileDao,
            proxyChainDao = proxyChainDao,
            rawUpdater = rawUpdater,
            groupSeeder = groupSeeder,
            probeService = probeService,
        )
    }

    private fun flowDataStore(prefsFlow: MutableStateFlow<Preferences>): DataStore<Preferences> =
        object : DataStore<Preferences> {
            override val data: Flow<Preferences> = prefsFlow

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                val updated = transform(prefsFlow.value)
                prefsFlow.value = updated
                return updated
            }
        }
}
