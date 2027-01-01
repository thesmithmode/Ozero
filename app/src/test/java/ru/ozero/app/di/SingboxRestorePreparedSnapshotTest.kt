package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxRestorePreparedSnapshotTest : SingboxBackupStoreTestFixture() {
    @Test
    fun preparingRestoreDoesNotChangeLiveCatalogUntilApplied() = runBlocking {
        val source = database()
        val group = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "Imported"))
        val first = source.proxyProfileDao().insert(row(group, "First"))
        val second = source.proxyProfileDao().insert(row(group, "Second"))
        source.proxyChainDao().replace(listOf(second, first))
        val sourcePrefs = Prefs()
        sourcePrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = second }
        val archive = requireNotNull(SingboxBackupStore(source, sourcePrefs, context).export())

        val target = database()
        val oldGroup = target.subscriptionGroupDao().insert(SubscriptionGroup(name = "Existing"))
        val old = row(oldGroup, "Existing server")
        val oldId = target.proxyProfileDao().insert(old)
        target.proxyChainDao().replace(listOf(oldId))
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = oldId
            it[SingboxProbeService.BEAN_KEY] = old.beanBlob
        }
        val apply = SingboxBackupStore(target, prefs, context).prepareRestore(archive)
        assertEquals("Existing", target.subscriptionGroupDao().getAll().single().name)
        assertEquals(listOf(oldId), target.proxyChainDao().getAll().map { it.profileId })
        assertEquals(oldId, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertArrayEquals(old.beanBlob, prefs.data.first()[SingboxProbeService.BEAN_KEY])

        apply()
        val restoredGroup = target.subscriptionGroupDao().getAll().single()
        val restored = target.proxyProfileDao().getByGroupId(restoredGroup.id)
        val restoredFirst = restored.single { it.name == "First" }
        val restoredSecond = restored.single { it.name == "Second" }
        assertEquals("Imported", restoredGroup.name)
        assertEquals(listOf(restoredSecond.id, restoredFirst.id), target.proxyChainDao().getAll().map { it.profileId })
        assertEquals(restoredSecond.id, prefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertArrayEquals(restoredSecond.beanBlob, prefs.data.first()[SingboxProbeService.BEAN_KEY])
    }
}
