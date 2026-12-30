package ru.ozero.app.di

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxBackupStoreCancellationTest : SingboxBackupStoreTestFixture() {
    @Test
    fun cancellationAfterStagingPreferencesRestoresOriginalDatabaseAndSelection() = runBlocking {
        val source = database()
        val importedGroup = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "Imported"))
        val importedId = source.proxyProfileDao().insert(row(importedGroup, "Imported profile"))
        val sourcePrefs = Prefs()
        sourcePrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = importedId }
        val archive = requireNotNull(SingboxBackupStore(source, sourcePrefs, context).export())

        val target = database()
        val originalGroup = target.subscriptionGroupDao().insert(SubscriptionGroup(id = 100, name = "Original"))
        val original = row(originalGroup, "Saved profile").copy(id = 100)
        val originalId = target.proxyProfileDao().insert(original)
        target.proxyChainDao().replace(listOf(originalId))
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = originalId
            it[SingboxProbeService.BEAN_KEY] = original.beanBlob
        }
        val cancelling = object : DataStore<Preferences> by prefs {
            var firstWrite = true
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                currentCoroutineContext().ensureActive()
                val result = prefs.updateData(transform)
                if (firstWrite) {
                    firstWrite = false
                    currentCoroutineContext().cancel(CancellationException("cancelled after preferences were saved"))
                    currentCoroutineContext().ensureActive()
                }
                return result
            }
        }

        val restore = launch { SingboxBackupStore(target, cancelling, context).restore(archive) }
        restore.join()
        assertTrue(restore.isCancelled)
        assertTrue(!cancelling.firstWrite)
        assertEquals(listOf("Original"), target.subscriptionGroupDao().getAll().map { it.name })
        assertEquals(originalId, target.proxyProfileDao().getByGroupId(originalGroup).single().id)
        assertEquals(listOf(originalId), target.proxyChainDao().getAll().map { it.profileId })
        val saved = prefs.data.first()
        assertEquals(originalId, saved[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(original.beanBlob.contentEquals(saved[SingboxProbeService.BEAN_KEY]))
        assertTrue(!SingboxRestoreRecovery(target.restoreCommitDao()).shouldMigrate(saved))
    }
}
