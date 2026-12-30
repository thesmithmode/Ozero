package ru.ozero.singboxfmt

import org.json.JSONObject

/** Manual proxy settings. Never include these values in logs. */
class LocalProxyBean : ManualProfileBean() {
    var protocol: String = ""
    var propagationChannelId: String = ""
    var sponsorId: String = ""
    var targetServerEntry: String = ""
    var egressRegion: String = ""

    fun isValid(): Boolean = serverAddress == "127.0.0.1" &&
        serverPort in 1..65535 &&
        when (protocol) {
            "tor" -> validTorSettings()
            "psiphon" -> validPsiphonSettings()
            else -> false
        }

    private fun validTorSettings(): Boolean = propagationChannelId.isEmpty() &&
        sponsorId.isEmpty() &&
        targetServerEntry.isEmpty() &&
        egressRegion.isEmpty()

    private fun validPsiphonSettings(): Boolean = listOf(propagationChannelId, sponsorId).all {
        it.isNotBlank() && it.length <= 65536 && it.none(Char::isISOControl)
    } &&
        targetServerEntry.length in 32..65536 &&
        targetServerEntry.length % 2 == 0 &&
        targetServerEntry.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
        (egressRegion.isEmpty() || Regex("[A-Z]{2}").matches(egressRegion))

    fun toJson(): String {
        require(isValid()) { "Invalid local proxy profile" }
        val json = JSONObject().put("type", protocol)
        if (protocol == "tor") {
            json.put("port", serverPort)
        } else {
            json.put("PropagationChannelId", propagationChannelId)
                .put("SponsorId", sponsorId).put("TargetServerEntry", targetServerEntry)
            if (egressRegion.isNotEmpty()) json.put("EgressRegion", egressRegion)
        }
        return json.toString()
    }

    companion object {
        fun fromJson(text: String): LocalProxyBean? = runCatching {
            require(text.length <= 128 * 1024)
            val json = JSONObject(text)
            val protocol = requireNotNull(json.get("type") as? String)
            val allowed = when (protocol) {
                "tor" -> setOf("type", "port", "host")
                "psiphon" -> setOf("type", "PropagationChannelId", "SponsorId", "TargetServerEntry", "EgressRegion")
                else -> error("Unsupported local proxy")
            }
            require(json.keys().asSequence().all { it in allowed })
            LocalProxyBean().apply {
                this.protocol = protocol
                if (protocol == "tor") {
                    serverAddress = if (json.has("host")) requireNotNull(json.get("host") as? String) else "127.0.0.1"
                    val port = json.get("port")
                    require(port is Int)
                    serverPort = port
                } else {
                    propagationChannelId = requireNotNull(json.get("PropagationChannelId") as? String)
                    sponsorId = requireNotNull(json.get("SponsorId") as? String)
                    targetServerEntry = requireNotNull(json.get("TargetServerEntry") as? String)
                    egressRegion =
                        if (json.has("EgressRegion")) requireNotNull(json.get("EgressRegion") as? String) else ""
                }
                require(isValid())
            }
        }.getOrNull()
    }
}
