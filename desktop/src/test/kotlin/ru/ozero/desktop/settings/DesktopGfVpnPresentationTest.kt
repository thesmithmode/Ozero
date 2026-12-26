package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.gfVpnCountryItems
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.vpn.core.DesktopVpnController
import java.util.Locale

class DesktopGfVpnPresentationTest {
    private val nodes = GfVpnShareLinks.parseAll(
        listOf(
            "trojan://pw@de.example:443#🇩🇪 Berlin",
            "hy2://pw@nl.example:443#🇳🇱 Amsterdam",
            "trojan://pw@x.example:443#Plain",
        ).joinToString(separator = "\n"),
    )

    @Test
    fun countryPresentationKeepsKeysAndSortsRussiaBeforeGroupSize() {
        val countries = gfVpnCountryItems(
            listOf(
                "DE" to listOf("de-1" to "A", "de-2" to "B", "de-3" to "C"),
                "RU" to listOf("ru-1" to "D"),
                "NL" to listOf("nl-1" to "E", "nl-2" to "F"),
            ),
            Locale.forLanguageTag("ru"),
        )
        assertEquals(listOf("RU", "DE", "NL"), countries.map { it.code })
        assertEquals("🇷🇺", countries.first().flag)
        assertEquals("Россия", countries.first().name)
        assertEquals(listOf("ru-1" to "D"), countries.first().choices)
    }

    @Test
    fun onlyOwnedEarlyStartOffersCancellation() {
        val waiting = desktopGfVpnPresentation(DesktopVpnController.State.STARTING, "en")
        val owned = desktopGfVpnPresentation(DesktopVpnController.State.STARTING, "en", canCancelStart = true)
        assertNull(waiting.connectAction)
        assertEquals(false, owned.connectAction)
        assertEquals("Cancel", owned.label)
    }

    @Test
    fun presentationCoversEveryConnectionState() {
        val expected = mapOf(
            DesktopVpnController.State.STOPPED to DesktopGfVpnPresentation("Отключено", true, "Подключить gfVPN"),
            DesktopVpnController.State.STARTING to DesktopGfVpnPresentation("Подключение…", null, "Подключение…"),
            DesktopVpnController.State.ACTIVE_UNVERIFIED to
                DesktopGfVpnPresentation("Проверка подключения…", false, "Отключить gfVPN"),
            DesktopVpnController.State.VERIFIED to
                DesktopGfVpnPresentation("Подключено; внешний трафик проверен", false, "Отключить gfVPN"),
            DesktopVpnController.State.STOPPING to DesktopGfVpnPresentation("Отключение…", null, "Отключение…"),
            DesktopVpnController.State.FAILED to
                DesktopGfVpnPresentation("Ошибка соединения", false, "Завершить отключение"),
        )
        DesktopVpnController.State.entries.forEach { assertEquals(expected[it], desktopGfVpnPresentation(it), it.name) }
    }

    @Test
    fun latencyLabelsDistinguishMeasuredUnreachableAndUdpNodes() {
        val (tcp, udp, plain) = nodes
        val latencies = mapOf(
            tcp.key to 42L,
            udp.key to GfVpnTcpLatencyProbe.UDP_UNMEASURED,
            plain.key to null,
        )
        assertEquals("42 мс", desktopGfVpnLatencyLabel(tcp, latencies))
        assertEquals("UDP", desktopGfVpnLatencyLabel(udp, latencies))
        assertEquals("недоступен", desktopGfVpnLatencyLabel(plain, latencies))
        assertNull(desktopGfVpnLatencyLabel(tcp, emptyMap()))
        assertEquals("9999 мс", desktopGfVpnLatencyLabel(tcp, mapOf(tcp.key to GfVpnTcpLatencyProbe.UDP_UNMEASURED)))
    }

}
