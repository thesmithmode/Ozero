package ru.ozero.desktop.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopSubscriptionDetailsLocalizationTest {
    @Test
    fun `desktop singbox labels exist in all languages and format their arguments`() {
        val keys = setOf(
            "local_profile", "local_unavailable", "selected_unavailable", "status", "refresh_all", "refresh_auto",
            "chain_primary", "chain_limit", "chain_missing", "save_subscription", "source_changed", "delete_source",
            "tls_title", "tls_warning", "tls_confirm", "unavailable_node", "details", "move_up", "move_down",
            "auto_disable", "auto_enable", "selection_saved", "save_selected", "export", "export_error", "export_done",
            "export_title", "export_warning", "choose_file", "export_dialog_title", "export_filter",
        ).mapTo(mutableSetOf()) { "desktop_singbox_$it" }
        val qualifiers = mapOf(
            "ru" to "values", "en" to "values-en", "zh-CN" to "values-zh-rCN", "es" to "values-es",
            "ar" to "values-ar", "fr" to "values-fr", "hi" to "values-hi", "pt" to "values-pt",
            "de" to "values-de", "ja" to "values-ja",
        )
        qualifiers.forEach { (tag, qualifier) ->
            val resource = requireNotNull(
                javaClass.classLoader.getResourceAsStream(
                    "ozero-android-strings/$qualifier/strings_desktop_singbox.xml",
                ),
            )
            val entries = resource.use { DesktopStrings.parse(it.readBytes().decodeToString()) }
            assertEquals(keys, entries.keys, tag)
            entries.forEach { (key, value) -> assertTrue(value.isNotBlank(), "$tag: $key") }
            assertEquals(
                String.format(Locale.forLanguageTag(tag), entries.getValue("desktop_singbox_chain_limit"), 4),
                DesktopStrings.get("desktop_singbox_chain_limit", tag, 4),
                tag,
            )
            assertTrue(DesktopStrings.get("desktop_singbox_delete_source", tag, "example").contains("example"), tag)
        }
    }

    @Test
    fun `open catalog details follow the selected language and hide unknown error codes`() = runComposeUiTest {
        var language by mutableStateOf("ru")
        val group = DesktopSubscriptionGroup(
            id = "test", name = "test", url = "invalid", serverCount = 1,
            lastUpdated = 1, lastAttemptAt = 1, lastRefreshErrorCode = "untrusted-private-code",
            bytesRemaining = 17L * 1024 * 1024,
        )
        val editor = SubscriptionEditor()
        setContent {
            CompositionLocalProvider(LocalDesktopLanguageTag provides language) {
                OzeroDesktopTheme {
                    SubscriptionDetails(group, true, editor, SingboxSubscriptionActions())
                }
            }
        }
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
            runOnIdle { language = tag }
            onNodeWithText(DesktopStrings.get("desktop_subscription_source", tag)).assertExists()
            onNodeWithText(DesktopStrings.get("desktop_subscription_cached_warning", tag)).assertExists()
            onNodeWithText(desktopSubscriptionErrorText("untrusted-private-code", tag)).assertExists()
            onNodeWithText("untrusted-private-code", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `catalog labels are translated and numeric fields format for each supported language`() {
        val keys = setOf(
            "desktop_subscription_source", "desktop_subscription_list_limit", "desktop_subscription_server_count",
            "desktop_subscription_updated", "desktop_subscription_cached_warning",
            "desktop_subscription_attempt_success",
            "desktop_subscription_attempt_failure", "desktop_subscription_last_check", "desktop_subscription_expiry",
            "desktop_subscription_no_expiry", "desktop_subscription_tls_retry", "desktop_subscription_tls_disabled",
            "desktop_subscription_quota_left", "desktop_subscription_quota_used",
        )
        val qualifiers = mapOf(
            "ru" to "values", "en" to "values-en", "zh-CN" to "values-zh-rCN", "es" to "values-es",
            "ar" to "values-ar", "fr" to "values-fr", "hi" to "values-hi", "pt" to "values-pt",
            "de" to "values-de", "ja" to "values-ja",
        )
        qualifiers.forEach { (language, qualifier) ->
            val resource = requireNotNull(
                javaClass.classLoader.getResourceAsStream(
                    "ozero-android-strings/$qualifier/strings_desktop_subscription_details.xml",
                ),
            )
            val entries = resource.use { DesktopStrings.parse(it.readBytes().decodeToString()) }
            assertEquals(keys, entries.keys, language)
            entries.forEach { (key, value) -> assertTrue(value.isNotBlank(), "$language: $key") }
            listOf(
                "desktop_subscription_server_count", "desktop_subscription_quota_left",
                "desktop_subscription_quota_used",
            ).forEach { key ->
                assertEquals(
                    String.format(Locale.forLanguageTag(language), entries.getValue(key), 17),
                    DesktopStrings.get(key, language, 17),
                    "$language: $key",
                )
            }
        }
        assertEquals("Servers: 17", DesktopStrings.get("desktop_subscription_server_count", "en", 17))
        assertEquals("Серверов: 17", DesktopStrings.get("desktop_subscription_server_count", "ru", 17))
    }

    @Test
    fun `subscription errors use localized known codes and safely handle unknown input`() {
        val codes = listOf(
            "tls_certificate", "dns", "timeout", "http", "no_profiles", "body_too_large", "invalid_url", "network",
        )
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { language ->
            codes.forEach { code ->
                assertEquals(
                    DesktopStrings.get("singbox_refresh_error_$code", language),
                    desktopSubscriptionErrorText(code, language),
                    "$language: $code",
                )
                val reason = DesktopStrings.get("singbox_refresh_error_$code", language)
                val expected = DesktopStrings.get("singbox_refresh_error", language, reason)
                assertTrue(expected.contains(reason) && expected != reason, language)
                assertEquals(expected, desktopSubscriptionRefreshError(code, language), "$language: $code")
            }
            val untrusted = "unexpected-private-server-data"
            val fallback = desktopSubscriptionErrorText(untrusted, language)
            assertEquals(DesktopStrings.get("singbox_refresh_error_unknown", language), fallback, language)
            assertFalse(fallback.contains(untrusted), language)
        }
    }
}
