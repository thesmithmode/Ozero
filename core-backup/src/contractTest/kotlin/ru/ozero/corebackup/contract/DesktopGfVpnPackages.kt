package ru.ozero.corebackup.contract

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.corebackup.DesktopBackupEnvelope
import ru.ozero.corebackup.DesktopBackupFormat
import ru.ozero.enginescore.DesktopByeDpiPortableSettings
import ru.ozero.enginescore.DesktopByeDpiSection
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalPack
import ru.ozero.enginescore.settings.planCyberportalImport

internal fun desktopPackArchive(password: CharArray, malformed: Boolean = false): ByteArray {
    val origin = CyberportalCatalog.ORIGIN
    val urls = JSONArray(
        listOf("$origin/CP-002", "$origin/CP-007", "$origin:443/CP-002", "https://other.invalid/CP-009"),
    )
    if (malformed) urls.put(17)
    val root = JSONObject(
        """{"version":13,"categories":["GFVPN"],"preferences":{},"warpProfiles":[],"singboxProfile":null,
           "masqueProfile":null,"fptnToken":null,"masterDns":{"configToml":"","resolvers":[]},"subscriptionGroups":[],
           "localSingboxProfile":null,"masqueTransport":"AUTO","routingPolicy":null,
           "gfVpn":{"version":1,"manualLinks":"secret-fixture","backendSpec":"","backendApiKey":"secret-fixture",
           "selection":"secret-fixture","lastRefreshMs":0,"cachedLinks":[]}}""",
    )
    val byeDpi = DesktopByeDpiSection.portableJson(DesktopByeDpiPortableSettings())
    byeDpi.remove("version")
    root.put("byeDpiSettings", byeDpi)
    root.getJSONObject("gfVpn").put("subscriptionUrls", urls)
    return DesktopBackupEnvelope.encrypt(root.toString().encodeToByteArray(), 13, password)
}

/** Connects the desktop archive reader to the Android catalogue input without a password dialog. */
internal fun desktopPacks(bytes: ByteArray, password: CharArray): List<CyberportalPack> {
    val (root, version) = DesktopBackupFormat.decryptRoot(bytes, password)
    if (version < DesktopBackupFormat.GFVPN_VERSION) return emptyList()
    val categories = DesktopBackupFormat.categories(root, partial = true, supportsGfVpn = true)
    val section = DesktopBackupFormat.gfVpnSection(root, version, "GFVPN" in categories) ?: return emptyList()
    val urls = section.getJSONArray("subscriptionUrls")
    val packs = (0 until urls.length()).mapNotNull { index ->
        val id = CyberportalCatalog.packId(urls.getString(index)) ?: return@mapNotNull null
        CyberportalPack(id, id, "${CyberportalCatalog.ORIGIN}/$id")
    }
    return planCyberportalImport(packs, emptyList())
}
