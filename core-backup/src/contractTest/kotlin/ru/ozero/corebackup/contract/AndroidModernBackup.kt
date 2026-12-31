package ru.ozero.corebackup.contract

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.singboxfmt.AnyTlsBean
import ru.ozero.singboxfmt.Hysteria2Bean
import ru.ozero.singboxfmt.ModernTlsBean
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.TuicBean

internal fun androidModernBeans(): List<ModernTlsBean> = listOf(
    Hysteria2Bean().apply {
        name = "HY"
        serverAddress = "hy.example"
        serverPort = 443
        password = "hy-secret"
        sni = "cert.example"
        alpn = "h3"
        obfs = "salamander"
        obfsPassword = "mask"
        upMbps = 12
    },
    TuicBean().apply {
        name = "TUIC"
        serverAddress = "tuic.example"
        serverPort = 8443
        password = "tuic-secret"
        sni = "cert.example"
        alpn = "h3"
        uuid = "12345678-1234-1234-1234-123456789abc"
        congestionControl = "bbr"
        udpRelayMode = "quic"
    },
    AnyTlsBean().apply {
        name = "AnyTLS"
        serverAddress = "any.example"
        serverPort = 443
        password = "any-secret"
        sni = "cert.example"
        alpn = "h2"
        idleSessionTimeout = "45s"
        minIdleSession = 2
    },
)

internal fun androidModernBackupJson(): JSONObject {
    val rows = JSONArray()
    androidModernBeans().forEachIndexed { index, bean ->
        rows.put(
            JSONObject().put("id", index + 7).put("name", bean.name).put("profile", PortableProfileJson.encode(bean)),
        )
    }
    val group = JSONObject().put("id", 42).put("name", "Group").put("url", "https://sub.example/list")
        .put("builtIn", false).put("autoUpdate", false).put("whenConnected", false)
        .put("delay", 60).put("profiles", rows)
    return JSONObject().put("groups", JSONArray().put(group)).put("chain", JSONArray())
        .put("selected", 8).put("pinnedProfile", 8).put("autoGroup", 42)
        .put("autoExcludedCountries", JSONObject())
}
