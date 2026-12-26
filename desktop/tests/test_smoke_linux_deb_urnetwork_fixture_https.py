import runpy
import socket
from pathlib import Path
import unittest


smoke = runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_urnetwork_fixture_https.py")))


def ipv4(source="10.88.0.2", destination="203.0.113.20"):
    packet = bytearray(20)
    packet[0] = 0x45
    packet[2:4] = len(packet).to_bytes(2, "big")
    packet[12:16] = socket.inet_aton(source)
    packet[16:20] = socket.inet_aton(destination)
    return bytes(packet)


class UrnetworkFixtureHttpsTest(unittest.TestCase):
    def test_helper_location_is_strictly_allowlisted(self):
        safe = smoke["safe_helper_location"]
        self.assertTrue(safe("validate_singbox_parent_lease:123"))
        self.assertTrue(safe("unavailable"))
        for value in ("secret:123", "run_ip:0", "run_ip:100001", "run_ip:1:extra", "run_ip:１"):
            self.assertFalse(safe(value))

    def test_fixture_accepts_only_complete_packets_for_the_expected_direction(self):
        matches = smoke["packet_matches"]
        packet = ipv4()
        self.assertTrue(matches(packet, "10.88.0.2", "203.0.113.20"))
        self.assertFalse(matches(packet, "203.0.113.20", "10.88.0.2"))
        self.assertFalse(matches(ipv4(source="192.0.2.1"), "10.88.0.2", "203.0.113.20"))
        self.assertFalse(matches(packet[:-1], "10.88.0.2", "203.0.113.20"))
        self.assertFalse(matches(b"\x60" + packet[1:], "10.88.0.2", "203.0.113.20"))
        self.assertFalse(matches(b"\x44" + packet[1:], "10.88.0.2", "203.0.113.20"))

    def test_physical_https_is_dropped_independently_of_fixture_peer(self):
        rules = smoke["rules"]()
        self.assertIn('oifname "lab0"', rules)
        self.assertIn("ip daddr 203.0.113.20 tcp dport 443 counter name direct drop", rules)


if __name__ == "__main__":
    unittest.main()
