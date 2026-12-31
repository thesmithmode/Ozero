package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@EnabledOnOs(OS.LINUX)
class LinuxNetworkCostCommandTest {
    @Test
    fun realCommandBoundaryReadsCurrentNetworkManagerCost(@TempDir directory: Path) {
        val state = directory.resolve("cost")
        val busctl = directory.resolve("busctl")
        Files.writeString(
            busctl,
            """
            #!/bin/sh
            case "$2" in
              call)
                [ "$6/$7/$8" = "GetDeviceByIpIface/s/wlan0" ] || exit 1
                printf '%s\n' 'o "/org/freedesktop/NetworkManager/Devices/7"'
                ;;
              get-property)
                [ "$4" = "/org/freedesktop/NetworkManager/Devices/7" ] || exit 1
                [ "$5/$6" = "org.freedesktop.NetworkManager.Device/Metered" ] || exit 1
                IFS= read -r cost < "${'$'}{0%/*}/cost" || exit 1
                printf 'u %s\n' "${'$'}cost"
                ;;
              *) exit 1 ;;
            esac
            """.trimIndent(),
        )
        assertTrue(busctl.toFile().setExecutable(true, true))
        val interfaceRow = NetworkCostInterface("wlan0", 7, active = true, loopback = false)
        fun read(): Boolean = LinuxNetworkCost(
            interfaces = { listOf(interfaceRow) },
            physical = { it == interfaceRow.name },
            busctl = busctl.toString(),
        ).unmetered()

        Files.writeString(state, "2\n")
        assertTrue(read())
        Files.writeString(state, "1\n")
        assertFalse(read())
        Files.writeString(state, "0\n")
        assertFalse(read())
        Files.writeString(state, "4\n")
        assertTrue(read())
    }
}
