package ru.ozero.corebackup

import java.io.IOException
import org.json.JSONException
import org.json.JSONObject

/** Shared structural contract for the historical desktop archive versions. */
object DesktopBackupFormat {
    const val GFVPN_VERSION = 13
    const val GFVPN_SETTINGS_VERSION = 1
    const val GFVPN_MAX_BYTES = 4 * 1024 * 1024

    private val legacy = setOf("version", "appMode", "preferences", "warpProfiles", "singboxProfile")
    private val masque = legacy + "masqueProfile"
    private val root = masque + setOf("fptnToken", "masterDns")
    private val subscription = root + "subscriptionGroups"
    private val byedpi = subscription + "byeDpiSettings"
    private val schemas: Map<Int, Set<Set<String>>> = run {
        val current = byedpi - "appMode"
        val partial = current + "categories"
        val local = current + "localSingboxProfile"
        val partialLocal = partial + "localSingboxProfile"
        val transport = partialLocal + "masqueTransport"
        val routing = transport + "routingPolicy"
        val gfVpn = routing + "gfVpn"
        mapOf(
            1 to setOf(legacy),
            2 to setOf(masque),
            3 to setOf(masque + "fptnToken", masque + "masterDns"),
            4 to setOf(root),
            5 to setOf(subscription),
            6 to setOf(byedpi),
            7 to setOf(current),
            8 to setOf(partial),
            9 to setOf(local),
            10 to setOf(partialLocal),
            11 to setOf(transport),
            12 to setOf(routing),
            13 to setOf(gfVpn),
            14 to setOf(gfVpn),
            15 to setOf(gfVpn),
            16 to setOf(gfVpn),
            17 to setOf(gfVpn),
            18 to setOf(gfVpn),
            19 to setOf(gfVpn),
            20 to setOf(gfVpn),
            21 to setOf(gfVpn),
            22 to setOf(gfVpn),
        )
    }

    fun supportsVersion(version: Int): Boolean = version in schemas

    fun categories(root: JSONObject, partial: Boolean, supportsGfVpn: Boolean): Set<String> {
        if (!partial) {
            return buildSet {
                add("CORE")
                if (root.has("masqueProfile")) add("MASQUE")
                if (root.has("byeDpiSettings")) add("BYEDPI")
            }
        }
        val names = root.optJSONArray("categories") ?: throw IOException("Backup categories are invalid")
        val categoryNames = (0 until names.length()).map { names.opt(it) }
        val known = setOf("CORE", "MASQUE", "BYEDPI", "GFVPN")
        val invalidCount = categoryNames.size !in 1..known.size + 1
        val invalidTypes = categoryNames.any { it !is String }
        val duplicateNames = categoryNames.distinct().size != categoryNames.size
        val unknownNames = categoryNames.any {
            it is String && ((it == "GFVPN" && !supportsGfVpn) || (it != "MASTER_DNS" && it !in known))
        }
        val invalidShape = invalidCount || invalidTypes || duplicateNames
        if (invalidShape || unknownNames) throw IOException("Backup categories are invalid")
        return categoryNames.filterIsInstance<String>().filter { it in known }.toSet()
            .also { if (it.isEmpty()) throw IOException("Backup categories are invalid") }
    }

    fun validateRoot(root: JSONObject, archiveVersion: Int): Int {
        val version = (root.opt("version") as? Number)?.toString()?.toIntOrNull() ?: -1
        val schema = schemas[version] ?: throw IOException("Backup data format is not supported")
        val invalidLegacyMode = version < 7 &&
            (root.optString("appMode") !in setOf("SIMPLE", "EXPERT") || root.opt("appMode") !is String)
        val invalidSchema = root.keys().asSequence().toSet() !in schema || version != archiveVersion
        if (invalidSchema || invalidLegacyMode) {
            throw IOException("Backup data format is not supported")
        }
        return version
    }

    fun decryptRoot(bytes: ByteArray, password: CharArray): Pair<JSONObject, Int> {
        val opened = DesktopBackupEnvelope.decrypt(bytes, password, supportsVersion = ::supportsVersion)
        return try {
            val root = JSONObject(opened.plaintext.toString(Charsets.UTF_8))
            root to validateRoot(root, opened.version)
        } catch (_: JSONException) {
            throw IOException("Backup data is invalid")
        } finally {
            opened.plaintext.fill(0)
        }
    }

    fun gfVpnSection(root: JSONObject, version: Int, selected: Boolean): JSONObject? {
        if (version < GFVPN_VERSION) return null
        if (!selected && (version == GFVPN_VERSION || root.opt("gfVpn") != JSONObject.NULL)) {
            throw IOException("Missing gfVPN category")
        }
        return when (val item = root.opt("gfVpn")) {
            JSONObject.NULL -> null
            is JSONObject -> item.also(::validateGfVpn)
            else -> throw IOException("Invalid gfVPN archive section")
        }
    }

    fun validateGfVpn(json: JSONObject) {
        val fields = setOf(
            "version", "manualLinks", "subscriptionUrls", "backendSpec", "backendApiKey",
            "selection", "lastRefreshMs", "cachedLinks"
        )
        val strings = listOf("manualLinks", "backendSpec", "backendApiKey", "selection")
        val urls = json.optJSONArray("subscriptionUrls")
        val links = json.optJSONArray("cachedLinks")
        val timestamp = (json.opt("lastRefreshMs") as? Number)?.toString()?.toLongOrNull()
        val valid = json.toString().toByteArray(Charsets.UTF_8).size <= GFVPN_MAX_BYTES &&
            json.keys().asSequence().toSet() == fields &&
            json.opt("version") == GFVPN_SETTINGS_VERSION &&
            timestamp != null &&
            timestamp >= 0 &&
            strings.all { json.opt(it) is String } &&
            urls != null &&
            links != null &&
            (0 until urls.length()).all { urls.opt(it) is String } &&
            (0 until links.length()).all { index ->
                val entry = links.optJSONObject(index) ?: return@all false
                entry.keys().asSequence().all { it in setOf("link", "source", "country") } &&
                    entry.opt("link") is String &&
                    entry.opt("source") is String &&
                    (!entry.has("country") || entry.opt("country") is String)
            }
        if (!valid) {
            throw IOException("Некорректная секция gfVPN в резервной копии")
        }
    }
}
