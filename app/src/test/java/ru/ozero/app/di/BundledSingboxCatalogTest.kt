package ru.ozero.app.di

import java.io.File
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BundledSingboxCatalogTest {
    @Test
    fun `catalog keeps zeng2 first and includes each server subscription once`() {
        val file = File("src/main/assets/singbox/preset_groups.json")
        val groups = JSONObject(file.readText()).getJSONArray("groups")
        val urls = (0 until groups.length()).map { groups.getJSONObject(it).getString("url") }
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/zieng2/wl/main/vless_universal.txt",
                "https://raw.githubusercontent.com/hussaroff/lte-universal-checked/main/whitelist.txt",
                "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/" +
                    "Vless-Reality-White-Lists-Rus-Mobile.txt",
                "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/WHITE-CIDR-RU-all.txt",
                "https://raw.githubusercontent.com/NullCoreDeveloper/cyberportal-mirror/master/cp-042.txt",
                "https://raw.githubusercontent.com/flaafix/AetrisVPN/main/AetrisVPN.txt",
                "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_VLESS_RUS.txt",
                "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_VLESS_RUS_mobile.txt",
                "https://raw.githubusercontent.com/whoahaow/rjsxrd/main/githubmirror/bypass/bypass-all.txt",
            ),
            urls,
        )
        assertEquals(urls.size, urls.distinct().size)
        assertEquals("zeng2", groups.getJSONObject(0).getString("name"))
    }
}
