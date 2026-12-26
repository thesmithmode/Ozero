package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopOptions
import ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

internal const val QUICK_PACK_LIMIT = 3

internal fun selectGfVpnQuickPacks(packs: List<GfVpnCyberportalPack>): List<GfVpnCyberportalPack> =
    packs.shuffled().take(QUICK_PACK_LIMIT)

internal fun GfVpnV2Settings.allowsQuickStart(): Boolean =
    selection in GfVpnDesktopOptions.SERVER_MODES &&
        manualLinks.isBlank() &&
        subscriptionUrls.isEmpty() &&
        backendSpec.isBlank() &&
        backendApiKey.isEmpty() &&
        cachedLinks.isEmpty()

/** The button authorizes these specific published packs, never a hidden source or a replacement profile. */
internal fun startGfVpnPacks(
    current: GfVpnV2Settings,
    published: List<GfVpnCyberportalPack>,
    chosen: List<GfVpnCyberportalPack>,
    save: (GfVpnV2Settings) -> Boolean,
    connect: () -> Unit,
) {
    if (!current.allowsQuickStart() || chosen.size !in 1..QUICK_PACK_LIMIT) return
    val urls = chosen.map { it.url }
    if (urls.distinct().size != urls.size || chosen.any { it !in published }) return
    val invalid = chosen.any { pack ->
        !GfVpnPublicSource.isCyberportalPackUrl(pack.url) || pack.url.substringAfterLast('/') != pack.id
    }
    if (invalid) return
    if (save(current.copy(subscriptionUrls = urls))) connect()
}

@Composable
internal fun GfVpnQuickStartOffer(
    packs: List<GfVpnCyberportalPack>,
    russian: Boolean,
    onStart: (List<GfVpnCyberportalPack>) -> Unit,
) {
    val chosen = remember(packs) { selectGfVpnQuickPacks(packs) }
    val ids = chosen.joinToString { it.id }
    Column {
        Text(
            if (russian) {
                "Быстрый старт сохранит подписки $ids и подключит VPN. Подписки обновляются автоматически. " +
                    "Ниже можно добавить один пакет без подключения."
            } else {
                "Quick start saves $ids and connects the VPN. Subscriptions refresh automatically. " +
                    "To add one pack without connecting, choose it below."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        Button(onClick = { onStart(chosen) }, modifier = Modifier.fillMaxWidth().testTag("gfvpn-quick-start")) {
            Text(if (russian) "Добавить и подключить" else "Add and connect")
        }
    }
}
