package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths

@OptIn(ExperimentalTestApi::class)
internal class MainSubscriptionCountryDialogRefreshTest : MainAppContentFixture() {
    @Test
    fun `failed country filter save keeps its draft until cancel or success`() {
        val source = cachedSource("Office")
        val group = source.copy(profiles = listOf(source.profiles.first().copy(name = "🇩🇪 Berlin")))
        val otherSource = cachedSource("Other", 1)
        val other = otherSource.copy(profiles = listOf(otherSource.profiles.first().copy(name = "🇩🇪 Berlin")))
        content(SettingsDestination.Singbox, configure = {
            userPreferences = userPreferences.copy(languageTag = "ru")
            preferencesStore.save(userPreferences)
            subscriptionGroups = listOf(group, other)
            subscriptionStore.save(subscriptionGroups)
        }) { state ->
            click(groupAction(group, "Исключить страны"))
            click(onNodeWithTag("singbox-country-DE"))
            blockWrites(DesktopPaths.current.preferences()) {
                click(onNodeWithText("Сохранить"))
                onNodeWithTag("singbox-country-DE").assertIsOn()
                assertEquals(emptyMap<String, Set<String>>(), state.userPreferences.singboxExcludedCountriesByGroup)
                assertNull(state.profileSaveError)
            }
            onNodeWithTag("singbox-country-DE").assertIsOn()
            click(onNodeWithText("Отмена"))
            click(groupAction(group, "Исключить страны"))
            onNodeWithTag("singbox-country-DE").assertIsOff()
            click(onNodeWithTag("singbox-country-DE"))
            blockWrites(DesktopPaths.current.preferences()) { click(onNodeWithText("Сохранить")) }
            onNodeWithTag("singbox-country-DE").assertIsOn()
            click(onNodeWithText("Отмена"))
            click(groupAction(other, "Исключить страны"))
            onNodeWithTag("singbox-country-DE").assertIsOff()
            click(onNodeWithText("Отмена"))
            click(groupAction(group, "Исключить страны"))
            onNodeWithTag("singbox-country-DE").assertIsOff()
            click(onNodeWithTag("singbox-country-DE"))
            click(onNodeWithText("Сохранить"))
            assertEquals(setOf("DE"), state.preferencesStore.load().singboxExcludedCountriesByGroup[group.id])
            onNodeWithTag("singbox-country-DE").assertDoesNotExist()
            click(groupAction(group, "Исключить страны"))
            onNodeWithTag("singbox-country-DE").assertIsOn()
        }
    }

    @Test
    fun `country draft stays visible and saves when its source becomes available again`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    entered.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                    return MockResponse().setResponseCode(503)
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val source = cachedSource("Office")
            val group = source.copy(
                url = server.url("/catalog").toString(), autoUpdate = false, lastUpdated = 0, lastAttemptAt = 0,
                profiles = listOf(source.profiles.first().copy(name = "🇩🇪 Berlin")),
            )
            try {
                content(SettingsDestination.Singbox, configure = {
                    userPreferences = userPreferences.copy(languageTag = "ru")
                    preferencesStore.save(userPreferences)
                    subscriptionGroups = listOf(group)
                    subscriptionStore.save(subscriptionGroups)
                }) { state ->
                    click(groupAction(group, "Исключить страны"))
                    click(onNodeWithTag("singbox-country-DE"))
                    val save = onNodeWithText("Сохранить")
                    save.assertIsEnabled()
                    runOnIdle { state.refreshSubscription(group.id, null) }
                    awaitState { state.refreshingSubscriptionId == group.id && entered.count == 0L }
                    save.assertIsNotEnabled()
                    onNodeWithTag("singbox-country-DE").assertExists()
                    assertEquals(emptyMap<String, Set<String>>(), state.userPreferences.singboxExcludedCountriesByGroup)
                    assertEquals(state.userPreferences, state.preferencesStore.load())

                    release.countDown()
                    awaitState { state.refreshingSubscriptionId == null }
                    save.assertIsEnabled()
                    click(save)
                    assertEquals(setOf("DE"), state.userPreferences.singboxExcludedCountriesByGroup[group.id])
                    assertEquals(state.userPreferences, state.preferencesStore.load())
                    assertNull(state.profileSaveError)
                    assertEquals(1, server.requestCount)
                }
            } finally {
                release.countDown()
            }
        }
    }
}
