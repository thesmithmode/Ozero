import runpy
import socket
import struct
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


def ipv6_control(kind, source="fe80::1", destination="ff02::2", hop=255, options=b"", body=b"\0" * 4):
    icmp = bytes([kind, 0, 0, 0]) + body
    protocol = 0 if options else 58
    payload = options + icmp
    return struct.pack("!IHBB16s16s", 6 << 28, len(payload), protocol, hop,
                       socket.inet_pton(socket.AF_INET6, source),
                       socket.inet_pton(socket.AF_INET6, destination)) + payload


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

    def test_only_local_icmpv6_maintenance_is_discarded(self):
        allowed = smoke["local_ipv6_control"]
        self.assertTrue(allowed(ipv6_control(133)))
        mld = b"\x3a\x00\x05\x02\x00\x00\x01\x00"
        self.assertTrue(allowed(ipv6_control(143, destination="ff02::16", hop=1, options=mld)))
        target = socket.inet_pton(socket.AF_INET6, "fd88::2")
        self.assertTrue(allowed(ipv6_control(135, source="::", destination="ff02::1:ff00:2",
                                             body=b"\0" * 4 + target)))
        for packet in (
            ipv6_control(133, source="2001:db8::1"),
            ipv6_control(133, destination="2001:db8::2"),
            ipv6_control(133, hop=1),
            ipv6_control(128),
            ipv6_control(143, destination="ff02::16", hop=1, options=b"\x3a\x00\x7f\x00\0\0\0\0"),
            ipv6_control(135, source="::", destination="ff02::1:ff00:3", body=b"\0" * 4 + target),
            ipv6_control(133)[:-1],
            ipv4(),
        ):
            self.assertFalse(allowed(packet))

    def test_only_allowlisted_pump_categories_can_be_reported(self):
        safe = smoke["safe_peer_error"]
        self.assertTrue(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=unexpected_ipv6"))
        self.assertTrue(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=no_packet_timeout"))
        self.assertTrue(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=peer_ended"))
        self.assertFalse(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=private.example"))
        self.assertFalse(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=sender:192.0.2.1"))
        self.assertFalse(safe("OZERO_URNETWORK_FIXTURE_PUMP_ERROR=io_error\nsecret"))

    def test_physical_https_is_dropped_independently_of_fixture_peer(self):
        rules = smoke["rules"]()
        self.assertIn('oifname "lab0"', rules)
        self.assertIn("ip daddr 203.0.113.20 tcp dport 443 counter name direct drop", rules)


if __name__ == "__main__":
    unittest.main()
