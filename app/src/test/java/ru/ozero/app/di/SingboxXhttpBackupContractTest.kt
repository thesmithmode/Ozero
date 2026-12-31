package ru.ozero.app.di

import android.app.Application
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.corebackup.contract.androidModernBackupJson
import ru.ozero.corebackup.contract.androidModernBeans
import ru.ozero.corebackup.contract.androidXhttpBackupJson
import ru.ozero.corebackup.contract.androidXhttpBean
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SingboxXhttpBackupContractTest : SingboxBackupStoreTestFixture() {
    @Test
    fun exportedXhttpMatchesDesktopContract() = runBlocking {
        val db = database()
        db.subscriptionGroupDao().insert(
            SubscriptionGroup(
                id = 42, name = "Group", subscriptionUrl = "https://sub.example/list",
                autoUpdate = false, autoUpdateDelay = 60,
            ),
        )
        val bean = androidXhttpBean()
        db.proxyProfileDao().insert(
            ProxyProfile(
                id = 7, groupId = 42, name = "Node", beanBlob = KryoSerializer.serialize(bean),
                protocolType = RawUpdater.protocolTypeOf(bean),
            ),
        )
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = 7L
            it[SINGBOX_PINNED_PROFILE_KEY] = 7L
            it[SINGBOX_AUTO_GROUP_KEY] = 42L
        }
        reconcileSubscriptionSelection(prefs, db.proxyProfileDao())

        val exported = JSONObject(requireNotNull(SingboxBackupStore(db, prefs, context).export()).json)
        assertEquals(normalize(androidXhttpBackupJson()), normalize(exported))
    }

    @Test
    fun modernProfilesExportAndRestoreWithTheirGroupAndSelection() = runBlocking {
        val source = database()
        source.subscriptionGroupDao().insert(
            SubscriptionGroup(
                id = 42, name = "Group", subscriptionUrl = "https://sub.example/list",
                autoUpdate = false, autoUpdateDelay = 60,
            ),
        )
        androidModernBeans().forEachIndexed { index, bean ->
            source.proxyProfileDao().insert(
                ProxyProfile(
                    id = index.toLong() + 7, groupId = 42, name = bean.name,
                    beanBlob = KryoSerializer.serialize(bean), protocolType = RawUpdater.protocolTypeOf(bean),
                ),
            )
        }
        val prefs = Prefs()
        prefs.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = 8L
            it[SINGBOX_PINNED_PROFILE_KEY] = 8L
            it[SINGBOX_AUTO_GROUP_KEY] = 42L
        }
        reconcileSubscriptionSelection(prefs, source.proxyProfileDao())
        val archive = requireNotNull(SingboxBackupStore(source, prefs, context).export())
        assertEquals(normalize(androidModernBackupJson()), normalize(JSONObject(archive.json)))

        val destination = database()
        val restoredPrefs = Prefs()
        SingboxBackupStore(destination, restoredPrefs, context).restore(archive)
        val group = destination.subscriptionGroupDao().getAll().single()
        assertEquals("Group", group.name)
        assertEquals("https://sub.example/list", group.subscriptionUrl)
        assertEquals(false, group.autoUpdate)
        assertEquals(60, group.autoUpdateDelay)
        val rows = destination.proxyProfileDao().getByGroupId(group.id).associateBy { it.name }
        assertEquals(setOf("HY", "TUIC", "AnyTLS"), rows.keys)
        androidModernBeans().forEach { expected ->
            val row = requireNotNull(rows[expected.name])
            assertEquals(RawUpdater.protocolTypeOf(expected), row.protocolType)
            val bean = KryoSerializer.deserialize<ru.ozero.singboxfmt.AbstractBean>(row.beanBlob)
            assertEquals(normalize(PortableProfileJson.encode(expected)), normalize(PortableProfileJson.encode(bean)))
        }
        val selected = requireNotNull(rows["TUIC"])
        assertEquals(selected.id, restoredPrefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertEquals(selected.id, restoredPrefs.data.first()[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(group.id, restoredPrefs.data.first()[SINGBOX_AUTO_GROUP_KEY])
    }

    private fun normalize(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { normalize(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { normalize(value.get(it)) }
        is Number -> value.toString().toBigDecimal().stripTrailingZeros()
        else -> value
    }
}
