package ru.ozero.desktop.engines.urnetwork

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class UrnetworkDesktopEgressMetadataMatrixTest {
    @Test
    fun `control plane endpoint requires canonical bounded ascii dns names and ip literals`() {
        listOf(
            "API.bringyour.com",
            "api..bringyour.com",
            "-api.bringyour.com",
            "api-.bringyour.com",
            "api_bringyour.com",
            "api.éxample",
            "a".repeat(64) + ".example",
            "a".repeat(254),
        ).forEach { hostname ->
            assertThrows(IllegalArgumentException::class.java) {
                UrnetworkControlPlaneEndpoint(hostname, "198.51.100.10")
            }
        }

        listOf("198.051.100.10", "example.test", "2001:0db8::1", "127.0.0.1/32").forEach { address ->
            assertThrows(IllegalArgumentException::class.java) {
                UrnetworkControlPlaneEndpoint("api.example", address)
            }
        }

        val longest = UrnetworkControlPlaneEndpoint(
            "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(61),
            "2001:db8::1",
        )
        assertEquals("2001:db8::1/128", longest.bypassRoute)
    }

    @Test
    fun `metadata enforces exact address order canonical form mtu interface lease id and required hosts`() {
        val valid = validValues()
        assertEquals(listOf("198.51.100.9/32", "2001:db8::9/128"), create(valid).bypassRoutes)

        listOf(
            valid.copy(interfaceName = "eth0"),
            valid.copy(interfaceName = "OZERO-URNET"),
            valid.copy(mtu = 1499),
            valid.copy(addresses = listOf("fd88::2/128", "10.88.0.2/32")),
            valid.copy(addresses = listOf("10.88.0.2/32", "fd88::2/127")),
            valid.copy(parentHelperLeaseId = "not-a-uuid"),
            valid.copy(parentHelperLeaseId = "00000000-0000-0000-0000-00000000000A"),
            valid.copy(controlPlaneEndpoints = emptyList()),
            valid.copy(controlPlaneEndpoints = listOf(valid.controlPlaneEndpoints.first())),
            valid.copy(controlPlaneEndpoints = valid.controlPlaneEndpoints + valid.controlPlaneEndpoints.first()),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                create(invalid)
            }
        }
    }

    @Test
    fun `metadata canonicalizes duplicate control plane routes and bounds unique route count`() {
        val endpoints = listOf(
            UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.9"),
            UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::9"),
            UrnetworkControlPlaneEndpoint("extra.bringyour.com", "2001:db8::9"),
            UrnetworkControlPlaneEndpoint("extra.bringyour.com", "2001:db8::10"),
        )
        assertEquals(
            listOf(
                "198.51.100.9/32",
                "2001:db8::10/128",
                "2001:db8::9/128",
            ),
            UrnetworkDesktopEgressMetadata(
                "ozero-urnet",
                listOf("10.88.0.2/32", "fd88::2/128"),
                1500,
                endpoints,
            ).bypassRoutes,
        )

        val repeatedRoutes = listOf(
            UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.9"),
            UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::9"),
            UrnetworkControlPlaneEndpoint("extra.bringyour.com", "198.51.100.9"),
            UrnetworkControlPlaneEndpoint("connect.bringyour.com", "198.51.100.9"),
        )
        assertEquals(
            listOf("198.51.100.9/32", "2001:db8::9/128"),
            UrnetworkDesktopEgressMetadata(
                "ozero-urnet",
                listOf("10.88.0.2/32", "fd88::2/128"),
                1500,
                repeatedRoutes,
            ).bypassRoutes,
        )

        val tooManyRoutes = buildList {
            add(UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.9"))
            add(UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::9"))
            repeat(RoutePlan.MAX_PLAN_ENTRIES - 1) { index ->
                add(
                    UrnetworkControlPlaneEndpoint(
                        "node-$index.example",
                        "198.18.${index / 256}.${index % 256}",
                    ),
                )
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopEgressMetadata(
                "ozero-urnet",
                listOf("10.88.0.2/32", "fd88::2/128"),
                1500,
                tooManyRoutes,
            )
        }
    }

    private fun validValues() = MetadataValues(
        interfaceName = "ozero-urnet",
        addresses = listOf("10.88.0.2/32", "fd88::2/128"),
        mtu = 1500,
        controlPlaneEndpoints = listOf(
            UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.9"),
            UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::9"),
        ),
        parentHelperLeaseId = "00000000-0000-0000-0000-000000000001",
    )

    private fun create(values: MetadataValues) = UrnetworkDesktopEgressMetadata(
        values.interfaceName,
        values.addresses,
        values.mtu,
        values.controlPlaneEndpoints,
        values.parentHelperLeaseId,
    )

    private data class MetadataValues(
        val interfaceName: String,
        val addresses: List<String>,
        val mtu: Int,
        val controlPlaneEndpoints: List<UrnetworkControlPlaneEndpoint>,
        val parentHelperLeaseId: String?,
    )
}
