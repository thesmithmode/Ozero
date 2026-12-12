package ru.ozero.app.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import ru.ozero.commonvpn.TunnelController
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.io.IOException
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import javax.net.ssl.SSLSession
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

@Isolated
class SubscriptionClientRecoveryTest {
    @Test
    fun updaterBuildsIndependentTrustPoliciesWithoutOpeningAConnection() {
        // A host JDK has no AndroidCAStore. Supply an empty JKS via its real provider.
        val jks = KeyStore.getInstance("JKS").provider.getService("KeyStore", "JKS")
        val provider = object : Provider("OzeroTestCA", 1.0, "In-memory Android CA store for unit tests") {
            init {
                val owner = this
                putService(object : Service(owner, "KeyStore", "AndroidCAStore", jks.className, null, null) {
                    override fun newInstance(parameter: Any?): Any = jks.newInstance(parameter)
                })
            }
        }
        check(Security.addProvider(provider) > 0)
        try {
            val system = SubscriptionTrustClientFactory.createSystem()
            val filtered = SubscriptionTrustClientFactory.create()
            val relaxed = SubscriptionTrustClientFactory.createInsecure()
            for (client in listOf(system, filtered, relaxed)) {
                assertEquals(10_000, client.connectTimeoutMillis)
                assertEquals(15_000, client.readTimeoutMillis)
                assertEquals(30_000, client.callTimeoutMillis)
                assertEquals(0, client.dispatcher.runningCallsCount())
            }
            assertEquals(
                listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT),
                filtered.connectionSpecs,
            )
            assertNotSame(filtered.sslSocketFactory, system.sslSocketFactory)
            assertNotSame(filtered.hostnameVerifier, relaxed.hostnameVerifier)
            assertEquals(system.hostnameVerifier, filtered.hostnameVerifier)
            assertTrue(relaxed.hostnameVerifier.verify("example.invalid", mockk<SSLSession>()))
            val insecureTrust = requireNotNull(relaxed.x509TrustManager)
            assertTrue(insecureTrust.acceptedIssuers.isEmpty())
            insecureTrust.checkClientTrusted(emptyArray(), "RSA")
            insecureTrust.checkServerTrusted(emptyArray(), "RSA")
            val settings = mockk<DataStore<Preferences>>()
            coEvery { settings.updateData(any()) } throws IOException("settings unavailable")
            val groups = mockk<SubscriptionGroupDao>()
            val updater = SingboxModule.provideRawUpdater(mockk(), groups, mockk(), settings, TunnelController())
            val result = runBlocking { updater.refresh(SubscriptionGroup(id = 9, name = "offline")) }
            val failure = assertIs<IOException>(result.exceptionOrNull())
            assertEquals("Subscription selection reconciliation pending", failure.message)
            assertEquals("settings unavailable", failure.cause?.message)
            coVerify(exactly = 0) { groups.getById(any()) }
        } finally {
            Security.removeProvider(provider.name)
        }
    }
}
