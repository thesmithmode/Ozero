package ru.ozero.enginescore

import java.io.IOException
import java.math.BigDecimal
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.enginescore.settings.ByeDpiUiSettings

data class DesktopByeDpiPortableSettings(
    val args: String = "-Kt,h -o1 -e97 -An -Ku -a1 -An",
    val hostsMode: String = "DISABLED",
    val hosts: List<String> = emptyList(),
    val savedStrategies: List<ByeDpiSavedStrategy> = emptyList(),
    val useUiMode: Boolean = false,
    val uiSettings: ByeDpiUiSettings = ByeDpiUiSettings.DEFAULT,
    val dnsServers: List<String> = emptyList(),
)

object DesktopByeDpiSection {
    const val MAX_HOSTS = 256
    const val MAX_FILE_BYTES = 65_536L
    const val MAX_DNS_SERVERS = PortableNetwork.MAX_DNS_SERVERS
    data class Section(val settings: DesktopByeDpiPortableSettings, val hasSavedStrategies: Boolean)

    fun decode(root: JSONObject, version: Int): Section {
        val value = root.optJSONObject("byeDpiSettings")
        val saved = version == DesktopBackupVersions.SAVED_BYEDPI_VERSION ||
            (version >= DesktopBackupVersions.WARP_METADATA_VERSION && value?.has("savedStrategies") == true)
        val ui = version == DesktopBackupVersions.BYEDPI_UI_VERSION ||
            (version >= DesktopBackupVersions.WARP_TRANSPORT_CHOICE_VERSION && value?.has("useUiMode") == true)
        val dns = version == DesktopBackupVersions.BYEDPI_DNS_VERSION ||
            (version >= DesktopBackupVersions.SINGBOX_POLICY_VERSION && value?.has("dnsServers") == true)
        if (ui && !saved) invalid()
        return Section(
            if (version < DesktopBackupVersions.BYEDPI_FORMAT_VERSION) {
                DesktopByeDpiPortableSettings()
            } else {
                decodeValue(value ?: invalid(), saved, ui, dns)
            },
            saved,
        )
    }

    fun decodeStored(root: JSONObject, version: Int): DesktopByeDpiPortableSettings {
        require(version in 1..4)
        val value = JSONObject(root.toString()).apply { remove("version") }
        return decodeValue(value, version >= 2, version >= 3, version == 4, requireSavedEntries = false)
    }

    private fun decodeValue(
        value: JSONObject, saved: Boolean, ui: Boolean, dns: Boolean, requireSavedEntries: Boolean = true,
    ): DesktopByeDpiPortableSettings {
        validateFields(value, saved, ui, dns)
        val hosts = value.getJSONArray("hosts")
        val hostList = (0 until hosts.length()).map { hosts.opt(it) as? String ?: invalid() }
        return try {
            val savedEntries = if (saved) {
                ByeDpiSavedStrategies.decode(value.getJSONArray("savedStrategies")).also {
                    require(!requireSavedEntries || ui || it.isNotEmpty())
                }
            } else {
                emptyList()
            }
            val uiJson = if (ui) value.getJSONObject("uiSettings") else null
            val uiSettings = uiJson?.let { ByeDpiUiSettings.fromJson(it.toString()) } ?: ByeDpiUiSettings.DEFAULT
            require(uiJson == null || matchesUiSettings(uiJson, JSONObject(uiSettings.toJson())))
            val servers = if (dns) decodeDnsServers(value) else emptyList()
            DesktopByeDpiPortableSettings(
                value.getString("args"), value.getString("hostsMode"), hostList, savedEntries,
                if (ui) requireNotNull(value.get("useUiMode") as? Boolean) else false, uiSettings, servers,
            ).also(::portableJson)
        } catch (_: Exception) {
            invalid()
        }
    }

    private fun matchesUiSettings(actual: JSONObject, expected: JSONObject): Boolean {
        val keys = expected.keys().asSequence().toSet()
        return actual.keys().asSequence().toSet() == keys &&
            keys.all { key ->
                val value = actual.get(key)
                val reference = expected.get(key)
                when (reference) {
                    is Number -> value is Number &&
                        BigDecimal(value.toString()).compareTo(BigDecimal(reference.toString())) == 0
                    is String -> value is String && value == reference
                    is Boolean -> value is Boolean && value == reference
                    else -> false
                }
            }
    }

    private fun validateFields(value: JSONObject, saved: Boolean, ui: Boolean, dns: Boolean) {
        if (dns && !ui) invalid()
        val fields = setOf("args", "hostsMode", "hosts") + (if (saved) setOf("savedStrategies") else emptySet()) +
            (if (ui) setOf("useUiMode", "uiSettings") else emptySet()) +
            (if (dns) setOf("dnsServers") else emptySet())
        val validTypes = value.opt("args") is String &&
            value.opt("hostsMode") is String &&
            value.opt("hosts") is JSONArray
        if (value.keys().asSequence().toSet() != fields || !validTypes) invalid()
    }

    fun portableJson(settings: DesktopByeDpiPortableSettings): JSONObject {
        require(settings.hostsMode in setOf("DISABLED", "WHITELIST", "BLACKLIST"))
        val hosts = validateHosts(settings.hosts)
        require(settings.hostsMode != "WHITELIST" || hosts.isNotEmpty()) {
            "Для списка разрешённых доменов укажите хотя бы один host."
        }
        require(ByeDpiPortableArguments.parseSavedCommand(settings.args)?.joinToString(" ") == settings.args.trim()) {
            "Сохранённая командная строка ByeDPI некорректна."
        }
        validateDnsServers(settings.dnsServers)
        val hasUi = settings.useUiMode || settings.uiSettings != ByeDpiUiSettings.DEFAULT
        if (hasUi) validateUiSettings(settings.uiSettings)
        val version = when {
            settings.dnsServers.isNotEmpty() -> 4
            hasUi -> 3
            settings.savedStrategies.isNotEmpty() -> 2
            else -> 1
        }
        return JSONObject().put("version", version)
            .put("args", settings.args).put("hostsMode", settings.hostsMode).put("hosts", JSONArray(hosts))
            .apply {
                if (version >= 2) put("savedStrategies", ByeDpiSavedStrategies.encode(settings.savedStrategies))
                if (version >= 3) {
                    put("useUiMode", settings.useUiMode)
                    put("uiSettings", JSONObject(settings.uiSettings.toJson()))
                }
                if (version == 4) put("dnsServers", JSONArray(settings.dnsServers))
            }.also {
                if (it.toString().toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) {
                    throw IOException("ByeDPI settings exceed size limit")
                }
            }
    }

    fun validateHosts(hosts: List<String>): List<String> {
        require(hosts.size <= MAX_HOSTS) { "Слишком много записей hosts для ByeDPI." }
        val normalized = hosts.map { it.trim() }
        require(normalized.all(ByeDpiPortableArguments::isDomain)) { "Список hosts содержит некорректный домен." }
        return normalized.distinct()
    }

    fun validateUiSettings(settings: ByeDpiUiSettings) {
        require(
            settings.maxConnections >= 0 &&
                settings.bufferSize >= 0 &&
                settings.defaultTtl >= 0 &&
                settings.fakeTtl >= 0 &&
                settings.udpFakeCount >= 0,
        ) { "Параметры ByeDPI должны быть неотрицательными." }
        require(ByeDpiUiSettings.fromJson(settings.toJson()) == settings) { "Параметры интерфейса ByeDPI некорректны." }
        if (settings.desyncMethod == ByeDpiUiSettings.DesyncMethod.FAKE && settings.fakeSni.isNotEmpty()) {
            val sni = settings.fakeSni.trim()
            require('.' in sni && ByeDpiPortableArguments.isDomain(sni)) { "Укажите корректное доменное имя fake SNI." }
        }
    }

    fun validateDnsServers(servers: List<String>) {
        require(servers.size <= MAX_DNS_SERVERS && servers.all { parseIpv4(it)?.joinToString(".") == it }) {
            "Не удалось сохранить DNS-сервер."
        }
    }

    fun decodeDnsServers(json: JSONObject): List<String> {
        val servers = json.getJSONArray("dnsServers")
        require(servers.length() in 1..MAX_DNS_SERVERS)
        return List(servers.length()) { servers.getString(it) }
    }

    fun parseIpv4(value: String): List<Int>? = PortableNetwork.parseIpv4(value)

    private fun invalid(): Nothing = throw IOException("Backup ByeDPI settings are invalid")
}
