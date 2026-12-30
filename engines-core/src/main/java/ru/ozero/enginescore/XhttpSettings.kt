package ru.ozero.enginescore

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

class XhttpSettings private constructor(
    val mode: String,
    val noGRPCHeader: Boolean?,
    val noSSEHeader: Boolean?,
    val xPaddingObfsMode: Boolean?,
) {
    companion object {
        private val modes = setOf("auto", "packet-up", "stream-up", "stream-one")
        private val inlineKeys = setOf(
            "xPaddingBytes", "xPaddingObfsMode", "xPaddingKey", "xPaddingHeader", "xPaddingPlacement", "xPaddingMethod",
            "sessionIDPlacement", "sessionIDKey", "sessionIDTable", "sessionIDLength", "seqPlacement", "seqKey",
            "uplinkDataPlacement", "uplinkDataKey", "uplinkHTTPMethod", "uplinkChunkSize", "scMaxEachPostBytes",
            "scMinPostsIntervalMs", "scMaxBufferedPosts", "scStreamUpServerSecs", "serverMaxHeaderBytes",
            "noSSEHeader", "noGRPCHeader", "xmux", "downloadSettings", "headers", "sessionPlacement", "sessionKey",
        )

        fun requireNoInline(keys: Set<String>) {
            require(keys.none { it in inlineKeys }) { "Некорректные или неподдерживаемые параметры XHTTP" }
        }

        fun requireStrictJson(input: String) {
            try {
                JsonReader(StringReader(input)).use { reader ->
                    reader.strictness = Strictness.STRICT
                    reader.skipValue()
                    require(reader.peek() == JsonToken.END_DOCUMENT)
                }
            } catch (_: Exception) {
                throw IllegalArgumentException("Некорректные или неподдерживаемые параметры XHTTP")
            }
        }

        fun parse(mode: String?, extra: String?): XhttpSettings {
            val validatedMode = mode.orEmpty().ifEmpty { "auto" }
            require(validatedMode in modes) { "Некорректный режим XHTTP" }
            val input = extra.orEmpty().trim()
            if (input.isEmpty() || input == "null") return XhttpSettings(validatedMode, null, null, null)
            val values = try {
                JsonReader(StringReader(input)).use { reader ->
                    reader.strictness = Strictness.STRICT
                    reader.beginObject()
                    val parsed = mutableMapOf<String, Boolean>()
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        require(key in setOf("noGRPCHeader", "noSSEHeader", "xPaddingObfsMode"))
                        require(key !in parsed && reader.peek() == JsonToken.BOOLEAN)
                        parsed[key] = reader.nextBoolean()
                    }
                    reader.endObject()
                    require(reader.peek() == JsonToken.END_DOCUMENT)
                    parsed
                }
            } catch (_: Exception) {
                throw IllegalArgumentException("Некорректные или неподдерживаемые параметры XHTTP")
            }
            return XhttpSettings(
                validatedMode,
                values["noGRPCHeader"],
                values["noSSEHeader"],
                values["xPaddingObfsMode"],
            )
        }
    }
}
