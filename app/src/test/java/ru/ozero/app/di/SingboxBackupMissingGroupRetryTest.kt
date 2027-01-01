package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxBackupMissingGroupRetryTest : SingboxBackupStoreTestFixture() {
    @Test
    fun missingAutomaticGroupDoesNotExportOtherGroupUntilSelectionIsCorrected() = runBlocking {
        val db = database()
        val surviving = db.subscriptionGroupDao().insert(SubscriptionGroup(name = "Surviving"))
        val profile = db.proxyProfileDao().insert(row(surviving, "Server"))
        val prefs = Prefs()
        val store = SingboxBackupStore(db, prefs, context)
        prefs.edit { it[SINGBOX_AUTO_GROUP_KEY] = surviving + 1000L }

        val failure = runCatching { store.export() }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals(surviving + 1000L, prefs.data.first()[SINGBOX_AUTO_GROUP_KEY])
        assertEquals("Server", db.proxyProfileDao().getById(profile)?.name)

        prefs.edit { it[SINGBOX_AUTO_GROUP_KEY] = surviving }
        val archive = requireNotNull(store.export())
        val json = JSONObject(archive.json)
        assertEquals(surviving, json.getLong("autoGroup"))
        assertNotNull(db.proxyProfileDao().getById(profile))
    }
}
