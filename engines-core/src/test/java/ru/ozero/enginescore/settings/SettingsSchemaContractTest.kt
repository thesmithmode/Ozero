package ru.ozero.enginescore.settings

import androidx.datastore.preferences.core.Preferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SettingsSchemaContractTest {
    @Test
    fun `persisted preference keys retain their names and types`() {
        val booleanKeys: Set<Preferences.Key<*>> = setOf(
            SettingsKeys.IPV6_ENABLED,
            SettingsKeys.AUTO_START,
            SettingsKeys.OPERA_AUTO_ENABLED,
            SettingsKeys.BATTERY_PROMPT_SHOWN,
            SettingsKeys.ONBOARDING_COMPLETED,
            SettingsKeys.BYDPI_DEFAULT_ACCEPTED,
            SettingsKeys.BYDPI_USE_UI_MODE,
            SettingsKeys.URNETWORK_ENABLED,
            SettingsKeys.KILLSWITCH_ENABLED,
            SettingsKeys.ALWAYS_ON_BANNER_DISMISSED,
        )
        val longKeys: Set<Preferences.Key<*>> = setOf(SettingsKeys.BYDPI_LAST_PROBE_AT)
        val stringKeys: Set<Preferences.Key<*>> = setOf(
            SettingsKeys.SPLIT_MODE,
            SettingsKeys.TRAFFIC_MODE,
            SettingsKeys.MANUAL_ENGINE,
            SettingsKeys.ENGINE_AUTO_PRIORITY,
            SettingsKeys.OPERA_REGION,
            SettingsKeys.OPERA_SELECTION,
            SettingsKeys.OPERA_SERVER_ADDRESS,
            SettingsKeys.GFVPN_OPTIONS,
            SettingsKeys.BYDPI_WINNING_ARGS,
            SettingsKeys.BYDPI_UI_SETTINGS_JSON,
            SettingsKeys.URNETWORK_JWT,
            SettingsKeys.URNETWORK_COUNTRY_CODE,
            SettingsKeys.CUSTOM_DNS_SERVERS,
            SettingsKeys.HOSTS_MODE,
            SettingsKeys.HOSTS_LIST,
            SettingsKeys.UI_LOCALE_TAG,
            SettingsKeys.APP_MODE,
        )

        assertEquals("ozero_settings", SettingsKeys.DATASTORE_NAME)
        assertEquals(
            setOf(
                "ipv6_enabled", "auto_start", "opera_auto_enabled", "battery_prompt_shown",
                "onboarding_completed", "bydpi_default_accepted", "bydpi_use_ui_mode", "urnetwork_enabled",
                "killswitch_enabled", "always_on_banner_dismissed",
            ),
            booleanKeys.map { it.name }.toSet(),
        )
        assertEquals(setOf("bydpi_last_probe_at"), longKeys.map { it.name }.toSet())
        assertEquals(
            setOf(
                "split_mode", "traffic_mode", "manual_engine", "engine_auto_priority", "opera_region",
                "opera_selection", "opera_server_address", "gfvpn_options", "bydpi_winning_args",
                "bydpi_ui_settings_json", "urnetwork_jwt", "urnetwork_country_code", "custom_dns_servers",
                "hosts_mode", "hosts_list", "ui_locale_tag", "app_mode",
            ),
            stringKeys.map { it.name }.toSet(),
        )
        assertTrue((booleanKeys + longKeys + stringKeys).size == 28)
    }

    @Test
    fun `settings model publishes complete product defaults`() {
        assertEquals(SplitTunnelMode.ALL, SettingsModel.DEFAULT_SPLIT_MODE)
        assertEquals(false, SettingsModel.DEFAULT_IPV6_ENABLED)
        assertEquals(false, SettingsModel.DEFAULT_AUTO_START)
        assertEquals(TrafficMode.TUN, SettingsModel.DEFAULT_TRAFFIC_MODE)
        assertEquals(null, SettingsModel.DEFAULT_MANUAL_ENGINE)
        assertEquals(
            listOf(
                ru.ozero.enginescore.EngineId.WARP,
                ru.ozero.enginescore.EngineId.URNETWORK,
                ru.ozero.enginescore.EngineId.BYEDPI,
                ru.ozero.enginescore.EngineId.MASTERDNS,
                ru.ozero.enginescore.EngineId.SINGBOX,
                ru.ozero.enginescore.EngineId.FPTN,
                ru.ozero.enginescore.EngineId.MASQUE,
                ru.ozero.enginescore.EngineId.GFVPN,
            ),
            SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY,
        )
        assertEquals(false, SettingsModel.DEFAULT_URNETWORK_ENABLED)
        assertEquals(null, SettingsModel.DEFAULT_URNETWORK_JWT)
        assertEquals(null, SettingsModel.DEFAULT_URNETWORK_COUNTRY_CODE)
        assertEquals(null, SettingsModel.DEFAULT_BYEDPI_WINNING_ARGS)
        assertEquals(false, SettingsModel.DEFAULT_BYEDPI_DEFAULT_ACCEPTED)
        assertEquals(true, SettingsModel.DEFAULT_BYEDPI_USE_UI_MODE)
        assertEquals(ByeDpiUiSettings.DEFAULT, SettingsModel.DEFAULT_BYEDPI_UI_SETTINGS)
        assertEquals(emptyList<String>(), SettingsModel.DEFAULT_CUSTOM_DNS_SERVERS)
        assertEquals(HostsMode.DISABLED, SettingsModel.DEFAULT_HOSTS_MODE)
        assertEquals(emptyList<String>(), SettingsModel.DEFAULT_HOSTS)
        assertEquals(null, SettingsModel.DEFAULT_UI_LOCALE_TAG)
        assertEquals(AppMode.SIMPLE, SettingsModel.DEFAULT_APP_MODE)
        assertEquals(false, SettingsModel.DEFAULT_KILLSWITCH_ENABLED)
        assertEquals(false, SettingsModel.DEFAULT_ALWAYS_ON_BANNER_DISMISSED)
        assertEquals(
            setOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "id", "de", "ja"),
            SettingsModel.SUPPORTED_LOCALES.toSet(),
        )
    }
}
