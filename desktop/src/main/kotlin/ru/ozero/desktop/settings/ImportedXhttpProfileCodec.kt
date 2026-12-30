package ru.ozero.desktop.settings

import org.json.JSONObject
import ru.ozero.desktop.engines.gfvpn.ImportedXhttpXrayConfig
import ru.ozero.enginescore.XhttpSettings
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.VLESSBean

internal object ImportedXhttpProfileCodec {
    fun identity(encoded: String): String {
        val bean = decode(encoded)
        val values = PortableProfileJson.encode(bean).getJSONObject("values")
        values.remove("name")
        val settings = XhttpSettings.parse(bean.splithttpMode, bean.splithttpExtra)
        if (settings.mode == "auto") {
            values.remove("splithttpMode")
        } else {
            values.put("splithttpMode", settings.mode)
        }
        val extra = listOfNotNull(
            settings.noGRPCHeader?.let { "\"noGRPCHeader\":$it" },
            settings.noSSEHeader?.let { "\"noSSEHeader\":$it" },
            settings.xPaddingObfsMode?.let { "\"xPaddingObfsMode\":$it" },
        )
        if (extra.isEmpty()) {
            values.remove("splithttpExtra")
        } else {
            values.put("splithttpExtra", extra.joinToString(",", "{", "}"))
        }
        return values.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
            "${JSONObject.quote(key)}:${JSONObject.valueToString(values.get(key))}"
        }
    }

    fun encode(bean: VLESSBean): String {
        ImportedXhttpXrayConfig.node(bean)
        val encoded = PortableProfileJson.encode(bean).toString()
        decode(encoded)
        return encoded
    }

    fun decode(encoded: String): VLESSBean {
        require(encoded.toByteArray(Charsets.UTF_8).size <= DesktopSubscriptionStore.MAX_PROFILE_BYTES) {
            "Imported XHTTP profile exceeds the size limit"
        }
        return try {
            XhttpSettings.requireStrictJson(encoded)
            val json = JSONObject(encoded)
            require(json.keys().asSequence().toSet() == setOf("kind", "values"))
            val bean = PortableProfileJson.decode(json) as? VLESSBean
                ?: throw IllegalArgumentException("Invalid imported XHTTP profile")
            ImportedXhttpXrayConfig.node(bean)
            bean
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid imported XHTTP profile")
        }
    }
}
