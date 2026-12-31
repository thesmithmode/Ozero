package ru.ozero.corebackup.contract

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.V2RayFmt

internal fun androidXhttpBean() = V2RayFmt.parseVLESS(
    "vless://00000000-0000-4000-8000-000000000000@node.example:443" +
        "?type=xhttp&mode=packet-up&host=front.example&path=%2Fr%3Fx%3D1" +
        "&extra=%7B%22noSSEHeader%22%3Atrue%7D" +
        "&security=reality&sni=sni.example&fp=firefox&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=ab",
)

internal fun androidXhttpBackupJson(): JSONObject {
    val bean = androidXhttpBean()
    val row = JSONObject().put("id", 7).put("name", "Node").put("profile", PortableProfileJson.encode(bean))
    val group = JSONObject().put("id", 42).put("name", "Group").put("url", "https://sub.example/list")
        .put("builtIn", false).put("autoUpdate", false).put("whenConnected", false)
        .put("delay", 60).put("profiles", JSONArray().put(row))
    return JSONObject().put("groups", JSONArray().put(group)).put("chain", JSONArray())
        .put("selected", 7).put("pinnedProfile", 7).put("autoGroup", 42)
        .put("autoExcludedCountries", JSONObject())
}
