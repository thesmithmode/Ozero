"""Independent marker contract tests for the pinned installed FPTN NAT peer."""
from contextlib import redirect_stdout
import io
import unittest

import smoke_linux_deb_fptn_policy as lab


PHYSICAL = "fptn-physical:" + lab.CLIENT
CYCLE_1 = "172.20.255.254"
CYCLE_2 = "172.20.255.253"


def tunnel(address):
    return "fptn-tunnel:" + address


def dns(address):
    return "dns:" + address


def transcript(first=CYCLE_1, second=CYCLE_2):
    return [PHYSICAL, PHYSICAL, tunnel(first), dns(first), tunnel(first),
            PHYSICAL, PHYSICAL, tunnel(second), dns(second), tunnel(second), PHYSICAL]


def counters(**changes):
    values = dict(physical_http=10, tunnel_http=8, tunnel_dns=2, unexpected_http=0, unexpected_dns=0)
    values.update(changes)
    return {"nftables": [{"counter": {
        "family": "inet", "table": lab.INGRESS_TABLE, "name": name, "packets": packets,
    }} for name, packets in values.items()]}


class FptnMarkerEvidenceTest(unittest.TestCase):
    def setUp(self):
        output = redirect_stdout(io.StringIO())
        output.__enter__()
        self.addCleanup(output.__exit__, None, None, None)

    def test_two_actual_peer_nat_sessions_are_not_client_local_tun_addresses(self):
        lab.verify_marker_transcript(transcript())
        # Upstream may recycle the same peer-side session address after Stop.
        lab.verify_marker_transcript(transcript(second=CYCLE_1))
        self.assertEqual(lab.marker_source(lab.CLIENT), ("fptn-physical", lab.CLIENT))
        for invalid in ("10.0.0.1", "172.20.0.0", "172.20.0.1", "172.20.255.255",
                        "172.21.0.1", "192.0.2.130", "127.0.0.1"):
            with self.subTest(invalid=invalid), self.assertRaises(RuntimeError):
                lab.marker_source(invalid)

    def test_does_not_accept_physical_leak_wrong_session_or_missing_cycle_dns(self):
        valid = transcript()
        invalid = [
            valid[:3] + [dns(lab.CLIENT)] + valid[4:],
            valid[:8] + [dns(CYCLE_1)] + valid[9:],
            valid[:8] + valid[9:],
            valid[:2] + [PHYSICAL] + valid[3:],
            valid + [tunnel(CYCLE_2)],
            valid[:8] + [dns("172.20.0.1")] + valid[9:],
            valid[:2] + [dns(CYCLE_1)] + valid[2:8] + valid[9:],
            [dns(CYCLE_1)] + valid,
            [*valid[:2], tunnel("10.0.0.1"), *valid[3:]],
        ]
        for records in invalid:
            with self.subTest(records=records), self.assertRaises(RuntimeError):
                lab.verify_marker_transcript(records)

    def test_independent_kernel_ingress_counters_are_required(self):
        lab.verify_marker_ingress_counters(counters())
        for changes in ({"physical_http": 4}, {"tunnel_http": 3}, {"tunnel_dns": 1},
                        {"unexpected_http": 1}, {"unexpected_dns": 1},
                        {"physical_http": True}, {"tunnel_http": -1}):
            with self.subTest(changes=changes), self.assertRaises(RuntimeError):
                lab.verify_marker_ingress_counters(counters(**changes))

    def test_foreign_duplicate_or_missing_counter_cannot_pass(self):
        for variant in ("foreign", "duplicate", "missing"):
            record = counters()
            if variant == "foreign":
                record["nftables"][0]["counter"]["table"] = "foreign"
            elif variant == "duplicate":
                record["nftables"].append(record["nftables"][0])
            else:
                record["nftables"].pop()
            with self.subTest(variant=variant), self.assertRaises(RuntimeError):
                lab.verify_marker_ingress_counters(record)

    def test_ingress_observer_uses_real_tun_and_physical_interface(self):
        rules = lab.marker_ingress_rules()
        self.assertIn('iifname "fptn0" ip saddr 172.20.0.0/16 ip daddr 203.0.113.10', rules)
        self.assertIn('iifname "lab1" ip saddr 192.0.2.129 ip daddr 203.0.113.10', rules)
        self.assertIn('counter name unexpected_http', rules)
        self.assertIn('counter name unexpected_dns', rules)


if __name__ == "__main__":
    unittest.main()
