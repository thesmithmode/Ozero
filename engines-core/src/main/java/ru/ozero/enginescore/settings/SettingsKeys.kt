package ru.ozero.enginescore.settings

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey

object SettingsKeys {
    const val DATASTORE_NAME: String = "ozero_settings"

    val SPLIT_MODE = stringPreferencesKey("split_mode")
    val IPV6_ENABLED = booleanPreferencesKey("ipv6_enabled")
    val ENGINE_CONFIRMATION_REQUIRED = booleanPreferencesKey("engine_confirmation_required")
    val AUTO_START = booleanPreferencesKey("auto_start")
    val TRAFFIC_MODE = stringPreferencesKey("traffic_mode")
    val MANUAL_ENGINE = stringPreferencesKey("manual_engine")
    val WARP_TRANSPORT = stringPreferencesKey("warp_transport")
    val ENGINE_AUTO_PRIORITY = stringPreferencesKey("engine_auto_priority")
    val SINGBOX_USE_BYEDPI_UPSTREAM = booleanPreferencesKey("singbox_use_byedpi_upstream")
    val OPERA_AUTO_ENABLED = booleanPreferencesKey("opera_auto_enabled")
    val OPERA_REGION = stringPreferencesKey("opera_region")
    val OPERA_SELECTION = stringPreferencesKey("opera_selection")
    val OPERA_SERVER_ADDRESS = stringPreferencesKey("opera_server_address")
    val GFVPN_OPTIONS = stringPreferencesKey("gfvpn_options")
    val ROUTING_CONFIG_JSON = stringPreferencesKey("routing_config_json")

    val BATTERY_PROMPT_SHOWN = booleanPreferencesKey("battery_prompt_shown")

    val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")

    val BYDPI_WINNING_ARGS = stringPreferencesKey("bydpi_winning_args")
    val BYDPI_LAST_PROBE_AT = longPreferencesKey("bydpi_last_probe_at")
    val BYDPI_DEFAULT_ACCEPTED = booleanPreferencesKey("bydpi_default_accepted")
    val BYDPI_USE_UI_MODE = booleanPreferencesKey("bydpi_use_ui_mode")
    val BYDPI_UI_SETTINGS_JSON = stringPreferencesKey("bydpi_ui_settings_json")

    val URNETWORK_ENABLED = booleanPreferencesKey("urnetwork_enabled")
    val URNETWORK_JWT = stringPreferencesKey("urnetwork_jwt")
    val URNETWORK_COUNTRY_CODE = stringPreferencesKey("urnetwork_country_code")

    val CUSTOM_DNS_SERVERS = stringPreferencesKey("custom_dns_servers")

    val HOSTS_MODE = stringPreferencesKey("hosts_mode")
    val HOSTS_LIST = stringPreferencesKey("hosts_list")

    val UI_LOCALE_TAG = stringPreferencesKey("ui_locale_tag")

    val APP_MODE = stringPreferencesKey("app_mode")

    val KILLSWITCH_ENABLED = booleanPreferencesKey("killswitch_enabled")
    val ALWAYS_ON_BANNER_DISMISSED = booleanPreferencesKey("always_on_banner_dismissed")
}
