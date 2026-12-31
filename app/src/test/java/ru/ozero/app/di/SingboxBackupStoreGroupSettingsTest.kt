package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxBackupStoreGroupSettingsTest : SingboxBackupStoreTestFixture() {
    @Test
    fun subscriptionRefreshSettingsAndSelectionSurviveRestore() = runBlocking {
        val source = database()
        val groups = listOf(true, false).mapIndexed { index, autoUpdate ->
            source.subscriptionGroupDao().insert(
                SubscriptionGroup(
                    name = "Subscription $index",
                    subscriptionUrl = "https://fixture.invalid/list$index",
                    autoUpdate = autoUpdate,
                    autoUpdateDelay = 90,
                    updateWhenConnectedOnly = true,
                    allowInsecureTls = true,
                    userOrder = index,
                ),
            )
        }
        val selected = source.proxyProfileDao().insert(row(groups.first(), "Selected"))
        val sourcePrefs = Prefs()
        sourcePrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = selected }
        val backup = requireNotNull(SingboxBackupStore(source, sourcePrefs, context).export())
        val archivedGroups = JSONObject(backup.json).getJSONArray("groups")
        assertEquals(2, archivedGroups.length())
        val archivedByName = (0 until archivedGroups.length()).map { archivedGroups.getJSONObject(it) }
            .associateBy { it.getString("name") }
        assertTrue(archivedByName.getValue("Subscription 0").getBoolean("autoUpdate"))
        assertFalse(archivedByName.getValue("Subscription 1").getBoolean("autoUpdate"))

        val target = database()
        val old = target.subscriptionGroupDao().insert(SubscriptionGroup(id = 100, name = "Old"))
        target.proxyProfileDao().insert(row(old, "Old").copy(id = 100))
        val prefs = Prefs()
        SingboxBackupStore(target, prefs, context).restore(backup)

        val restoredGroups = target.subscriptionGroupDao().getAll()
        assertEquals(2, restoredGroups.size)
        listOf(true, false).forEachIndexed { index, autoUpdate ->
            val restored = restoredGroups.single { it.name == "Subscription $index" }
            assertEquals("https://fixture.invalid/list$index", restored.subscriptionUrl)
            assertEquals(autoUpdate, restored.autoUpdate)
            assertEquals(90, restored.autoUpdateDelay)
            assertTrue(restored.updateWhenConnectedOnly)
            assertFalse(restored.allowInsecureTls)
        }
        val restoredGroup = restoredGroups.single { it.name == "Subscription 0" }
        val restoredProfile = target.proxyProfileDao().getByGroupId(restoredGroup.id).single()
        assertEquals("Selected", restoredProfile.name)
        val values = prefs.data.first()
        assertEquals(restoredProfile.id, values[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(restoredProfile.beanBlob.contentEquals(values[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun deletingAnEmptyRetiredBuiltinKeepsAutomaticModeExportable() = runBlocking {
        for (selectedIsRetired in listOf(true, false)) {
            val db = database()
            val groups = db.subscriptionGroupDao()
            val removed = groups.insert(
                SubscriptionGroup(name = "Retired", subscriptionUrl = "https://retired.example", isBuiltin = true),
            )
            val kept = groups.insert(SubscriptionGroup(name = "Manual"))
            val prefs = Prefs()
            prefs.edit {
                it[SingboxProbeService.SELECTED_PROFILE_KEY] = SingboxEngine.SELECTED_AUTO
                it[SINGBOX_AUTO_GROUP_KEY] = if (selectedIsRetired) removed else kept
                it[singboxExcludedCountriesKey(removed)] = setOf("DE")
                it[singboxExcludedCountriesKey(kept)] = setOf("US")
            }

            SingboxModule.provideGroupSeeder(groups, prefs, context).seedPresets(emptyList())

            val backup = JSONObject(requireNotNull(SingboxBackupStore(db, prefs, context).export()).json)
            val saved = prefs.data.first()
            if (selectedIsRetired) {
                assertFalse(backup.has("autoGroup"))
            } else {
                assertEquals(kept, backup.getLong("autoGroup"))
            }
            val archivedExclusions = backup.getJSONObject("autoExcludedCountries")
            assertFalse(archivedExclusions.has(removed.toString()))
            assertEquals("US", archivedExclusions.getJSONArray(kept.toString()).getString(0))
            assertEquals(if (selectedIsRetired) null else kept, saved[SINGBOX_AUTO_GROUP_KEY])
            assertEquals(SingboxEngine.SELECTED_AUTO, saved[SingboxProbeService.SELECTED_PROFILE_KEY])
            assertNull(saved[singboxExcludedCountriesKey(removed)])
            assertEquals(setOf("US"), saved[singboxExcludedCountriesKey(kept)])
            assertEquals(listOf(kept), groups.getAll().map { it.id })
        }
    }
}
