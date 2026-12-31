package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.prepareDesktopManualSingboxGroup

internal class DesktopLocalGroupRefreshRegressionTest : MainSubscriptionRefreshFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `refresh preserves a large local group in storage`(batch: Boolean) {
        val link = "vless://00000000-0000-4000-8000-000000000000@local.example:443?" +
            "encryption=none&security=tls&sni=local.example#Local"
        val local = prepareDesktopManualSingboxGroup(listOf(source), "Local", List(2_000) { link }.joinToString("\n"))
        with(desktop) {
            subscriptionGroups = listOf(source, local)
            subscriptionStore.save(subscriptionGroups)
            var job: Job? = null
            SwingUtilities.invokeAndWait {
                if (batch) refreshAllSubscriptions() else refreshSubscription(source.id, null)
                job = checkNotNull(subscriptionRefreshJob)
            }
            runBlocking { withTimeout(60_000) { checkNotNull(job).join() } }
            val saved = subscriptionStore.load()
            assertNull(subscriptionError)
            assertEquals("Replacement", saved.single { it.id == source.id }.profiles.single().name)
            assertEquals(local, saved.single { it.id == local.id })
            assertEquals(local, subscriptionGroups.single { it.id == local.id })
        }
    }
}
