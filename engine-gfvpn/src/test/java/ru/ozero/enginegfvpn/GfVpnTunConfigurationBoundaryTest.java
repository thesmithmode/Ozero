package ru.ozero.enginegfvpn;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GfVpnTunConfigurationBoundaryTest {
    @Test void acceptsBothPortBoundariesAndRejectsAboveTheSocketPortRange() {
        assertTrue(GfVpnTun.yaml(1, "u", "p").contains("port: 1\n"));
        assertTrue(GfVpnTun.yaml(65535, "u", "p").contains("port: 65535\n"));
        assertThrows(IllegalArgumentException.class, () -> GfVpnTun.yaml(65536, "u", "p"));
    }

    @Test void validatesCredentialsByUtf8ByteLengthAndAllowsTheExactLimit() {
        String exactLimit = "é".repeat(127) + "a"; // 255 UTF-8 bytes
        String yaml = GfVpnTun.yaml(1080, exactLimit, "p");
        assertTrue(yaml.contains("username: '" + exactLimit + "'\n"));

        String tooLong = "é".repeat(128); // 256 UTF-8 bytes, despite only 128 characters
        assertThrows(IllegalArgumentException.class, () -> GfVpnTun.yaml(1080, tooLong, "p"));
        assertThrows(IllegalArgumentException.class, () -> GfVpnTun.yaml(1080, "u", tooLong));
    }

    @Test void rejectsNullAndControlCharactersInEitherCredential() {
        assertThrows(IllegalArgumentException.class, () -> GfVpnTun.yaml(1080, null, "p"));
        assertThrows(IllegalArgumentException.class, () -> GfVpnTun.yaml(1080, "u", null));
        assertThrows(IllegalArgumentException.class, () -> GfVpnTun.yaml(1080, "u\u0000x", "p"));
        assertThrows(IllegalArgumentException.class, () -> GfVpnTun.yaml(1080, "u", "p\u007fx"));
        assertThrows(IllegalArgumentException.class, () -> GfVpnTun.yaml(1080, "u\u2028x", "p"));
        assertThrows(IllegalArgumentException.class, () -> GfVpnTun.yaml(1080, "u", "p\u2029x"));
    }

    @Test void mappedDnsUsesAnIpv4NetworkAndMatchingPrefixMask() {
        String mapped = GfVpnTun.yaml(1080, "u", "p", true);
        assertTrue(mapped.contains("address: '198.18.0.2'\n"));
        assertTrue(mapped.contains("network: '198.19.0.0'\n"));
        assertEquals(16, GfVpnTun.MAP_DNS_PREFIX);
        assertTrue(mapped.contains("netmask: '255.255.0.0'\n"));
    }
}
