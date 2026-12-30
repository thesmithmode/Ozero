package ru.ozero.desktop.engines.gfvpn

import org.json.JSONObject
import ru.ozero.enginescore.XhttpSettings

internal class UnsupportedXhttpSettings(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)
internal class MalformedXhttpLink(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

internal object GfVpnXhttp {
    val networks = setOf("xhttp", "splithttp", "h2", "http")

    fun requireStrictVmessObject(json: JSONObject, input: String) {
        if (json.opt("extra") !is JSONObject) return
        try {
            XhttpSettings.requireStrictJson(input)
        } catch (error: IllegalArgumentException) {
            throw MalformedXhttpLink(error.message.orEmpty(), error)
        }
    }

    fun storageNodes(nodes: List<GfVpnNode>): List<GfVpnNode> = nodes
        .distinctBy { if (it.unsupportedXhttp) it.link else it.key }
        .sortedBy { it.unsupportedXhttp }
        .take(GfVpnShareLinks.MAX_NODES)

    fun fromQuery(query: Map<String, String>, forStorage: Boolean): XhttpSettings? = validate(forStorage) {
        XhttpSettings.requireNoInline(query.keys)
        XhttpSettings.parse(query["mode"], query["extra"])
    }

    fun fromVmess(json: JSONObject, forStorage: Boolean): XhttpSettings? = validate(forStorage) {
        XhttpSettings.requireNoInline(json.keys().asSequence().toSet())
        XhttpSettings.parse(value(json, "mode"), value(json, "extra", true))
    }

    private fun validate(forStorage: Boolean, block: () -> XhttpSettings): XhttpSettings? = try {
        block()
    } catch (error: IllegalArgumentException) {
        if (forStorage) null else throw UnsupportedXhttpSettings(error.message.orEmpty(), error)
    }

    private fun value(json: JSONObject, key: String, allowObject: Boolean = false): String? {
        val value = json.opt(key)
        return when {
            value == null || value == JSONObject.NULL -> null
            value is String -> value
            allowObject && value is JSONObject -> value.toString()
            else -> throw UnsupportedXhttpSettings("Некорректные или неподдерживаемые параметры XHTTP")
        }
    }
}
