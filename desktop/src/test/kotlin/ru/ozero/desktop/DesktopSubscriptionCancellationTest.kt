package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.desktop.settings.DesktopSubscriptionClient

internal class DesktopSubscriptionCancellationTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `cancelled refresh preserves the catalog and only releases its own busy marker`(
        batch: Boolean,
        replaced: Boolean,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("Offline")
                .body("invalid replacement".toResponseBody())
                .build()
        }.build()
        val client = DesktopSubscriptionClient(transport, transport)
        val field = DesktopAppState::class.java.getDeclaredField("subscriptionClient")
        field.isAccessible = true
        field.set(desktop, client)
        val source = cachedSource("Source")
        val other = cachedSource("Other", 1)
        with(desktop) {
            subscriptionGroups = listOf(source, other)
            subscriptionStore.save(subscriptionGroups)
            selectSubscriptionProfile(source.profiles.first())
            val preferences = userPreferences
            val selected = profile
            if (batch) {
                refreshAllSubscriptions()
            } else {
                refreshSubscription(source.id, false)
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    if (replaced) refreshingSubscriptionId = "replacement"
                    coroutineScope.cancel()
                }
            } finally {
                coroutineScope.cancel()
                release.countDown()
                runBlocking { coroutineScope.coroutineContext.job.join() }
            }
            assertEquals(if (replaced) "replacement" else null, refreshingSubscriptionId)
            assertEquals(listOf(source, other), subscriptionGroups)
            assertEquals(listOf(source, other), subscriptionStore.load())
            assertEquals(preferences, userPreferences)
            assertEquals(preferences, preferencesStore.load())
            assertEquals(selected, profile)
            assertNull(subscriptionError)
        }
    }
}
