package ru.ozero.app.di

import android.app.Application
import io.mockk.every
import io.mockk.mockkObject
import java.net.SocketException
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginescore.EngineId
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SubscriptionActiveRouteTest : SingboxBackupStoreTestFixture() {
    @Test
    fun lostTunnelCancelsTheOnlyRetryAndKeepsCachedProfiles() {
        val db = database()
        val groups = db.subscriptionGroupDao()
        val profiles = db.proxyProfileDao()
        val controller = TunnelController().apply {
            onProbing()
            onConnecting(EngineId.BYEDPI)
            onEngineStarted(EngineId.BYEDPI, 1080)
        }
        var attempts = 0
        var cancelled = false
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            if (++attempts == 1) throw UnknownHostException()
            controller.onDisconnecting()
            cancelled = chain.call().isCanceled()
            throw SocketException()
        }.build()
        mockkObject(SubscriptionTrustClientFactory) {
            every { SubscriptionTrustClientFactory.createSystem() } returns transport
            every { SubscriptionTrustClientFactory.create() } returns transport
            every { SubscriptionTrustClientFactory.createInsecure() } returns transport
            val updater = SingboxModule.provideRawUpdater(db, groups, profiles, Prefs(), controller)
            runBlocking {
                val group = SubscriptionGroup(name = "Remote", subscriptionUrl = "https://fixture.invalid/list")
                    .let { it.copy(id = groups.insert(it)) }
                profiles.insert(row(group.id, "cached"))
                val before = profiles.getByGroupId(group.id)
                assertTrue(updater.refresh(group).isFailure)
                assertEquals(2, attempts)
                assertTrue(cancelled)
                assertEquals(before, profiles.getByGroupId(group.id))
                assertEquals(group.lastUpdated, groups.getById(group.id)?.lastUpdated)
            }
        }
    }
}
