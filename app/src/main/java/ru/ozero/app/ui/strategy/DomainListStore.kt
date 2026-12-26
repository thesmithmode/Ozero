package ru.ozero.app.ui.strategy

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

private val DOMAIN_REGEX = Regex(
    "^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?" +
        "(\\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$",
)

internal fun parseDomainListDraft(text: String): List<String> =
    text.lines().map(String::trim).filter(String::isNotEmpty)

internal fun isValidDomainListEntry(domain: String): Boolean =
    domain.length in 1..253 && DOMAIN_REGEX.matches(domain)

internal class InvalidDomainListInputException : IOException("Invalid local domain-list input")

interface DomainListStore {
    data class ManagedLoad(val lists: List<DomainList>, val defaultsSeeded: Boolean)

    fun loadOrSeed(defaults: List<DomainList>): ManagedLoad {
        val stored = load()
        if (stored.isNotEmpty()) return ManagedLoad(stored, defaultsSeeded = false)
        save(defaults)
        return ManagedLoad(defaults, defaultsSeeded = true)
    }

    fun load(): List<DomainList>
    fun loadForBackup(): List<DomainList> = throw IOException("Local domain-list backup read is unavailable")
    fun save(lists: List<DomainList>)
    fun update(transform: (List<DomainList>) -> List<DomainList>): List<DomainList> =
        throw IOException("Local domain-list committed mutation is unavailable")

    fun readCommitted(): List<DomainList>? =
        throw IOException("Local domain-list committed read is unavailable")

    fun prepareBackupWrite(lists: List<DomainList>): PreparedStrategyBackupWrite =
        throw IOException("Local domain-list backup snapshot is unavailable")
}

class FileDomainListStore(
    filesDir: File,
    fileName: String = "domain_lists.json",
) : DomainListStore {

    private val file = File(filesDir, fileName)
    private val backupFile = StrategyBackupFile(file, this)

    @Synchronized
    override fun load(): List<DomainList> {
        if (!file.exists()) return emptyList()
        return runCatching { decode(JSONArray(file.readText()), strict = false) }.getOrDefault(emptyList())
    }

    override fun loadOrSeed(defaults: List<DomainList>): DomainListStore.ManagedLoad =
        backupFile.readOrWriteCommitted { before ->
            val stored = before?.let(::decodeManagementSource).orEmpty()
            if (stored.isNotEmpty()) {
                null to DomainListStore.ManagedLoad(stored, defaultsSeeded = false)
            } else {
                val replacement = if (defaults.isEmpty()) null else serialize(defaults).toByteArray(Charsets.UTF_8)
                replacement to DomainListStore.ManagedLoad(defaults, defaultsSeeded = true)
            }
        }

    private fun decodeManagementSource(bytes: ByteArray): List<DomainList> = try {
        // Management retains the existing readable-row/filter behavior. Only a
        // confirmed empty collection may be seeded; malformed source is not absence.
        decode(decodeStrategyBackupArray(bytes), strict = false)
    } catch (_: Exception) {
        throw IOException("Cannot read local domain lists")
    }

    @Synchronized
    override fun loadForBackup(): List<DomainList> =
        readStrategyBackupArray(file)?.let { decode(it, strict = true) }.orEmpty()

    private fun decode(array: JSONArray, strict: Boolean): List<DomainList> =
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            val domainsArr = o.getJSONArray("domains")
            if (strict) {
                require(o.opt("id") is String && o.opt("name") is String)
                require(!o.has("isActive") || o.opt("isActive") is Boolean)
                require(!o.has("isBuiltIn") || o.opt("isBuiltIn") is Boolean)
                require((0 until domainsArr.length()).all { domainsArr.opt(it) is String })
            }
            val domains = (0 until domainsArr.length()).map { domainsArr.getString(it) }
            if (strict) require(domains.all(::isValidDomainListEntry))
            DomainList(
                id = o.getString("id"),
                name = o.getString("name"),
                domains = domains.filter(::isValidDomainListEntry),
                isActive = o.optBoolean("isActive", true),
                isBuiltIn = o.optBoolean("isBuiltIn", false),
            )
        }

    @Synchronized
    override fun save(lists: List<DomainList>) {
        val payload = serialize(lists)
        backupFile.markInteractiveWrite()
        runCatching { file.writeText(payload) }
    }

    override fun update(transform: (List<DomainList>) -> List<DomainList>): List<DomainList> =
        backupFile.writeCommitted { before ->
            val stored = before?.let(::decodeManagementSource).orEmpty()
            val updated = transform(stored)
            if (updated.any { list -> list.domains.any { !isValidDomainListEntry(it) } }) {
                throw InvalidDomainListInputException()
            }
            val replacement = serialize(updated).toByteArray(Charsets.UTF_8)
            replacement to decode(decodeStrategyBackupArray(replacement), strict = true)
        }

    override fun readCommitted(): List<DomainList>? = backupFile.readOrWriteCommitted { before ->
        null to before?.let(::decodeManagementSource)
    }

    override fun prepareBackupWrite(lists: List<DomainList>): PreparedStrategyBackupWrite =
        backupFile.prepare(serialize(lists).toByteArray(Charsets.UTF_8))

    private fun serialize(lists: List<DomainList>): String {
        val array = JSONArray()
        lists.forEach { l ->
            val domains = JSONArray()
            l.domains.forEach { domains.put(it) }
            array.put(
                JSONObject()
                    .put("id", l.id)
                    .put("name", l.name)
                    .put("domains", domains)
                    .put("isActive", l.isActive)
                    .put("isBuiltIn", l.isBuiltIn),
            )
        }
        return array.toString()
    }
}
