package ru.ozero.app.ui.backup

import android.app.Application
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.di.SingboxBackupStore
import ru.ozero.app.di.SingboxBackupStoreTestFixture
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ManualProfileBackupStoreTest : SingboxBackupStoreTestFixture() {
    @Test
    fun manualProfilesAndSelectionSurviveAndroidStoreRestore() = runBlocking {
        val beans: List<AbstractBean> = listOf(
            LocalProxyBean().apply {
                protocol = "tor"
                name = "Tor"
                serverPort = 9050
            },
            LocalProxyBean().apply {
                protocol = "psiphon"
                name = "Psiphon"
                propagationChannelId = "channel"
                sponsorId = "sponsor"
                targetServerEntry = "ab".repeat(16)
                egressRegion = "US"
            },
        ) + listOf("openconnect", "ikev2").map { type ->
            EnterpriseVpnBean().apply {
                protocol = type
                name = type
                serverAddress = "8.8.8.8"
                serverPort = if (type == "ikev2") 500 else 443
                serverName = "vpn.example.org"
                username = "fixture-user"
                password = "fixture-password"
                healthCheckUrl = "https://health.example.org/generate_204"
            }
        }
        val source = database()
        val group = source.subscriptionGroupDao().insert(SubscriptionGroup(name = "Manual", autoUpdate = false))
        val ids = beans.map { bean ->
            source.proxyProfileDao().insert(
                ProxyProfile(
                    groupId = group, name = bean.name, protocolType = RawUpdater.protocolTypeOf(bean),
                    beanBlob = KryoSerializer.serialize(bean),
                ),
            )
        }
        val sourcePrefs = Prefs()
        sourcePrefs.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = ids.last() }
        val archive = requireNotNull(SingboxBackupStore(source, sourcePrefs, context).export())
        val destination = database()
        val destinationPrefs = Prefs()
        SingboxBackupStore(destination, destinationPrefs, context).restore(archive)
        val restoredGroup = destination.subscriptionGroupDao().getAll().single { it.name == "Manual" }
        val restored = destination.proxyProfileDao().getByGroupId(restoredGroup.id)
        assertEquals(
            beans.map { PortableProfileJson.encode(it).toString() },
            restored.map {
                PortableProfileJson.encode(KryoSerializer.deserialize<AbstractBean>(it.beanBlob)).toString()
            },
        )
        assertEquals(restored.last().id, destinationPrefs.data.first()[SingboxProbeService.SELECTED_PROFILE_KEY])
    }
}
