package ru.ozero.desktop

import java.util.stream.Stream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.desktop.settings.DesktopEngineOption

class DesktopHomeEngineSettingsNavigationMatrixTest {
    @ParameterizedTest(name = "{0} opens {1}")
    @MethodSource("engineSettingsRoutes")
    fun `home engine settings callback opens the matching page and back returns home`(
        engineId: String,
        destinationName: String?,
    ) {
        val navigation = DesktopAppNavigationState()

        navigation.openHomeEngineSettings(engineId)

        if (destinationName == null) {
            assertEquals(DesktopTab.Home, navigation.selectedTabState.value)
            assertEquals(null, navigation.settingsDestinationState.value)
        } else {
            assertEquals(DesktopTab.Settings, navigation.selectedTabState.value)
            assertEquals(destinationName, navigation.settingsDestinationState.value?.name)

            navigation.back()

            assertEquals(DesktopTab.Home, navigation.selectedTabState.value)
            assertEquals(null, navigation.settingsDestinationState.value)
        }
    }

    @ParameterizedTest(name = "{0} is preserved when there is no settings route")
    @MethodSource("unknownEngineIds")
    fun `unknown home engine callback leaves current route unchanged`(engineId: String) {
        val navigation = DesktopAppNavigationState().apply { openTab(DesktopTab.Servers) }

        navigation.openHomeEngineSettings(engineId)

        assertEquals(DesktopTab.Servers, navigation.selectedTabState.value)
        assertEquals(null, navigation.settingsDestinationState.value)
    }

    private companion object {
        @JvmStatic
        fun engineSettingsRoutes(): Stream<Arguments> = Stream.of(
            Arguments.of(DesktopEngineOption.BYEDPI.name, SettingsDestination.ByeDpi.name),
            Arguments.of(DesktopEngineOption.URNETWORK.name, SettingsDestination.Urnetwork.name),
            Arguments.of(DesktopEngineOption.WARP.name, SettingsDestination.Warp.name),
            Arguments.of(DesktopEngineOption.MASTERDNS.name, SettingsDestination.MasterDns.name),
            Arguments.of(DesktopEngineOption.SINGBOX.name, SettingsDestination.Singbox.name),
            Arguments.of(DesktopEngineOption.FPTN.name, SettingsDestination.Fptn.name),
            Arguments.of(DesktopEngineOption.OPERA.name, SettingsDestination.Opera.name),
            Arguments.of(DesktopEngineOption.TGWSS.name, SettingsDestination.TelegramWss.name),
            Arguments.of(DesktopEngineOption.MASQUE.name, SettingsDestination.Masque.name),
            Arguments.of(DesktopEngineOption.GFVPN.name, SettingsDestination.GfVpn.name),
        )

        @JvmStatic
        fun unknownEngineIds(): Stream<Arguments> = Stream.of(
            Arguments.of(""),
            Arguments.of("unknown"),
            Arguments.of("warp"),
        )
    }
}
