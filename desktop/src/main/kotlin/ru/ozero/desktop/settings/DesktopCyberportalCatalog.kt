package ru.ozero.desktop.settings

import java.net.URI
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalPack
import ru.ozero.enginescore.settings.planCyberportalImport
import ru.ozero.singboxsubscription.parser.CyberportalHttp

internal class DesktopCyberportalCatalog(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    private val http = CyberportalHttp(client, CyberportalCatalog.CATALOG_URL)

    suspend fun fetch(): List<CyberportalPack> {
        val body = http.get(URI(CyberportalCatalog.CATALOG_URL), true)
        return CyberportalCatalog { _, _ -> body }.fetch()
    }

    suspend fun groups(existing: List<DesktopSubscriptionGroup>): List<DesktopSubscriptionGroup> =
        merge(existing, fetch())

    fun merge(
        existing: List<DesktopSubscriptionGroup>,
        packs: List<CyberportalPack>,
        existingAtStart: Collection<String> = emptyList(),
    ): List<DesktopSubscriptionGroup> {
        var order = (existing.maxOfOrNull { it.userOrder } ?: -1) + 1
        return existing + planCyberportalImport(packs, existing.map { it.url }, existingAtStart).map { pack ->
            DesktopSubscriptionGroup(DesktopSubscriptionStore.newGroupId(), pack.label, pack.url, userOrder = order++)
        }
    }
}
