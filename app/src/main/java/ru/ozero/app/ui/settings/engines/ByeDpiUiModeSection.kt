package ru.ozero.app.ui.settings.engines

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import ru.ozero.app.R
import ru.ozero.enginescore.settings.ByeDpiUiSettings

@Composable
fun ByeDpiUiModeSection(
    settings: ByeDpiUiSettings,
    onChange: (ByeDpiUiSettings) -> Unit,
) {
    SharedByeDpiUiModeSection(settings = settings, labels = androidByeDpiUiLabels(settings), onChange = onChange)
}

@Composable
internal fun androidByeDpiUiLabels(settings: ByeDpiUiSettings): Map<String, String> = mapOf(
    "byedpi_ui_buffer_size" to stringResource(R.string.byedpi_ui_buffer_size),
    "byedpi_ui_buffer_size_hint" to stringResource(R.string.byedpi_ui_buffer_size_hint),
    "byedpi_ui_cat_desync" to stringResource(R.string.byedpi_ui_cat_desync),
    "byedpi_ui_cat_http_desync" to stringResource(R.string.byedpi_ui_cat_http_desync),
    "byedpi_ui_cat_https_desync" to stringResource(R.string.byedpi_ui_cat_https_desync),
    "byedpi_ui_cat_protocols" to stringResource(R.string.byedpi_ui_cat_protocols),
    "byedpi_ui_cat_proxy" to stringResource(R.string.byedpi_ui_cat_proxy),
    "byedpi_ui_cat_udp_desync" to stringResource(R.string.byedpi_ui_cat_udp_desync),
    "byedpi_ui_current_method_fmt" to stringResource(
        R.string.byedpi_ui_current_method_fmt,
        settings.desyncMethod.name,
    ),
    "byedpi_ui_default_ttl" to stringResource(R.string.byedpi_ui_default_ttl),
    "byedpi_ui_default_ttl_hint" to stringResource(R.string.byedpi_ui_default_ttl_hint),
    "byedpi_ui_desync_http" to stringResource(R.string.byedpi_ui_desync_http),
    "byedpi_ui_desync_http_hint" to stringResource(R.string.byedpi_ui_desync_http_hint),
    "byedpi_ui_desync_https" to stringResource(R.string.byedpi_ui_desync_https),
    "byedpi_ui_desync_https_hint" to stringResource(R.string.byedpi_ui_desync_https_hint),
    "byedpi_ui_desync_method" to stringResource(R.string.byedpi_ui_desync_method),
    "byedpi_ui_desync_method_hint" to stringResource(R.string.byedpi_ui_desync_method_hint),
    "byedpi_ui_desync_udp" to stringResource(R.string.byedpi_ui_desync_udp),
    "byedpi_ui_desync_udp_hint" to stringResource(R.string.byedpi_ui_desync_udp_hint),
    "byedpi_ui_domain_mixed" to stringResource(R.string.byedpi_ui_domain_mixed),
    "byedpi_ui_domain_mixed_hint" to stringResource(R.string.byedpi_ui_domain_mixed_hint),
    "byedpi_ui_drop_sack" to stringResource(R.string.byedpi_ui_drop_sack),
    "byedpi_ui_drop_sack_hint" to stringResource(R.string.byedpi_ui_drop_sack_hint),
    "byedpi_ui_fake_offset" to stringResource(R.string.byedpi_ui_fake_offset),
    "byedpi_ui_fake_offset_hint" to stringResource(R.string.byedpi_ui_fake_offset_hint),
    "byedpi_ui_fake_sni" to stringResource(R.string.byedpi_ui_fake_sni),
    "byedpi_ui_fake_sni_hint" to stringResource(R.string.byedpi_ui_fake_sni_hint),
    "byedpi_ui_fake_ttl" to stringResource(R.string.byedpi_ui_fake_ttl),
    "byedpi_ui_fake_ttl_hint" to stringResource(R.string.byedpi_ui_fake_ttl_hint),
    "byedpi_ui_host_mixed" to stringResource(R.string.byedpi_ui_host_mixed),
    "byedpi_ui_host_mixed_hint" to stringResource(R.string.byedpi_ui_host_mixed_hint),
    "byedpi_ui_host_remove_spaces" to stringResource(R.string.byedpi_ui_host_remove_spaces),
    "byedpi_ui_host_remove_spaces_hint" to stringResource(R.string.byedpi_ui_host_remove_spaces_hint),
    "byedpi_ui_http_desync_hint" to stringResource(R.string.byedpi_ui_http_desync_hint),
    "byedpi_ui_https_desync_hint" to stringResource(R.string.byedpi_ui_https_desync_hint),
    "byedpi_ui_max_connections" to stringResource(R.string.byedpi_ui_max_connections),
    "byedpi_ui_max_connections_hint" to stringResource(R.string.byedpi_ui_max_connections_hint),
    "byedpi_ui_no_domain" to stringResource(R.string.byedpi_ui_no_domain),
    "byedpi_ui_no_domain_hint" to stringResource(R.string.byedpi_ui_no_domain_hint),
    "byedpi_ui_oob_char" to stringResource(R.string.byedpi_ui_oob_char),
    "byedpi_ui_oob_char_hint" to stringResource(R.string.byedpi_ui_oob_char_hint),
    "byedpi_ui_protocols_hint" to stringResource(R.string.byedpi_ui_protocols_hint),
    "byedpi_ui_split_at_host" to stringResource(R.string.byedpi_ui_split_at_host),
    "byedpi_ui_split_at_host_hint" to stringResource(R.string.byedpi_ui_split_at_host_hint),
    "byedpi_ui_split_position" to stringResource(R.string.byedpi_ui_split_position),
    "byedpi_ui_split_position_hint" to stringResource(R.string.byedpi_ui_split_position_hint),
    "byedpi_ui_tcp_fast_open" to stringResource(R.string.byedpi_ui_tcp_fast_open),
    "byedpi_ui_tcp_fast_open_hint" to stringResource(R.string.byedpi_ui_tcp_fast_open_hint),
    "byedpi_ui_tls_record_at_sni" to stringResource(R.string.byedpi_ui_tls_record_at_sni),
    "byedpi_ui_tls_record_at_sni_hint" to stringResource(R.string.byedpi_ui_tls_record_at_sni_hint),
    "byedpi_ui_tls_record_position" to stringResource(R.string.byedpi_ui_tls_record_position),
    "byedpi_ui_tls_record_position_hint" to stringResource(R.string.byedpi_ui_tls_record_position_hint),
    "byedpi_ui_tls_record_split" to stringResource(R.string.byedpi_ui_tls_record_split),
    "byedpi_ui_tls_record_split_hint" to stringResource(R.string.byedpi_ui_tls_record_split_hint),
    "byedpi_ui_udp_desync_hint" to stringResource(R.string.byedpi_ui_udp_desync_hint),
    "byedpi_ui_udp_fake_count" to stringResource(R.string.byedpi_ui_udp_fake_count),
    "byedpi_ui_udp_fake_count_hint" to stringResource(R.string.byedpi_ui_udp_fake_count_hint),
)
