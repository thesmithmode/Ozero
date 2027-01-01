package ru.ozero.app.ui.splittunnel

import androidx.lifecycle.viewModelScope
import androidx.room.Room
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.commonvpn.TunnelController
import ru.ozero.corestorage.OzeroDatabase
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.settings.SplitTunnelMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SplitTunnelSingleRuleRoomTest {
    @Test
    fun queuedUncheckKeepsTheReplacementRuleFromARestore() = runTest {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OzeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            checkRestoreDuringUncheck(db.appSplitRuleDao())
        } finally {
            db.close()
            Dispatchers.resetMain()
        }
    }

    private suspend fun TestScope.checkRestoreDuringUncheck(dao: AppSplitRuleDao) {
        val settings = SplitTunnelTestSettings()
        val name = "com.user.foo"
        val original = AppSplitRule(name)
        val replaced = original.copy(isExcluded = true)
        val untouched = AppSplitRule("other.package")
        settings.setSplitMode(SplitTunnelMode.ALLOWLIST)
        dao.replaceAll(listOf(original, untouched))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        suspend fun beforeWrite(write: suspend () -> Unit) {
            entered.complete(Unit)
            release.await()
            write()
            done.complete(Unit)
        }
        val delayed = object : AppSplitRuleDao by dao {
            override suspend fun delete(packageName: String) = beforeWrite { dao.delete(packageName) }
            override suspend fun deleteForModeAndPackages(isExcluded: Boolean, packageNames: List<String>) =
                beforeWrite { dao.deleteForModeAndPackages(isExcluded, packageNames) }
        }
        val model = SplitTunnelViewModel(
            SplitTunnelTestApps(listOf(InstalledApp(name, "Foo", isSystem = false))),
            delayed, settings, TunnelController(),
        )
        try {
            val displayed = model.uiState.filterIsInstance<SplitTunnelUiState.Content>().first {
                it.apps.single().included
            }
            assertTrue(displayed.apps.single().included)
            model.onToggleApp(name, checked = false)
            entered.await()
            dao.replaceAll(listOf(replaced, untouched))
            release.complete(Unit)
            done.await()
            assertEquals(setOf(replaced, untouched), dao.observeAll().first().toSet())
        } finally {
            model.viewModelScope.cancel()
            advanceUntilIdle()
        }
    }
}
