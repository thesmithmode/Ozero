"""Independent marker contract tests for the pinned installed FPTN NAT peer."""
from contextlib import redirect_stdout
import io
import json
import unittest
from unittest.mock import Mock, patch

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
    values = dict(physical_http=10, tunnel_http=8, tunnel_dns=2, unexpected_http=0, unexpected_dns=0,
                  tunnel_syn=4, tunnel_ack=4, peer_synack=4, peer_rst=0)
    values.update(changes)
    return {"nftables": [{"counter": {
        "family": "inet", "table": lab.INGRESS_TABLE, "name": name, "packets": packets,
    }} for name, packets in values.items()]}


def peer_command(*arguments):
    command = list(arguments)
    if "/proc/net/snmp" in command:
        return "Tcp: InSegs OutSegs RetransSegs InErrs OutRsts InCsumErrors\nTcp: 101 202 3 4 5 6"
    if "/proc/net/netstat" in command:
        return "TcpExt: PAWSActive PAWSEstab ListenOverflows ListenDrops TCPReqQFullDrop\nTcpExt: 7 8 9 10 11"
    if any(argument.endswith("/sysctl") for argument in command):
        return "1\n0\n1\n0\n1\n"
    return json.dumps(counters())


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

    def test_peer_proc_counters_normalize_only_whitelisted_aggregates(self):
        result = lab.parse_proc_net_counters(
            "Tcp: InSegs OutSegs RetransSegs InErrs OutRsts InCsumErrors\nTcp: 101 202 3 4 5 6",
            "TcpExt: PAWSActive PAWSEstab ListenOverflows ListenDrops TCPReqQFullDrop\n"
            "TcpExt: 7 8 9 10 11",
            "1\n0\n1\n0\n1\n",
        )
        self.assertEqual(result["tcp_in_segments"], 101)
        self.assertEqual(result["tcp_retrans_segments"], 3)
        self.assertEqual(result["tcp_in_checksum_errors"], 6)
        self.assertEqual(result["tcp_listen_overflows"], 9)
        self.assertEqual(result["tcp_req_queue_full_drops"], 11)
        self.assertEqual(result["rp_filter_all"], 1)
        self.assertEqual(result["rp_filter_fptn0"], 1)
        self.assertIsNone(result["tcp_req_queue_full_cookies"])
        self.assertNotIn("InSegs", result)

    def test_peer_proc_counter_parser_rejects_malformed_values_and_filters(self):
        for snmp, netstat, filters in (
            ("Tcp: InErrs\nTcp: private", "TcpExt: ListenDrops\nTcpExt: 0", "0 0 0 0 0"),
            ("Tcp: InErrs\nTcp: 1", "TcpExt: ListenDrops\nTcpExt: 0", "0 0 0 0"),
            ("Tcp: InErrs InErrs\nTcp: 0 1", "TcpExt: ListenDrops\nTcpExt: 0", "0 0 0 0 0"),
        ):
            with self.subTest(snmp=snmp, filters=filters), self.assertRaises(ValueError):
                lab.parse_proc_net_counters(snmp, netstat, filters)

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

    def test_failed_partial_cycle_keeps_synthetic_transcript_and_actual_ingress_counts(self):
        child = Mock()
        partial = transcript()[:7]
        child.communicate.return_value = ("\n".join(partial) + "\n", None)
        counts = counters(tunnel_http=3, tunnel_dns=1, tunnel_syn=5, peer_synack=2, peer_rst=1)
        output = io.StringIO()
        def response(*command):
            if "/usr/sbin/nft" in command:
                return json.dumps(counts)
            return peer_command(*command)

        with patch.object(lab.lab, "stop_process"), patch.object(lab.lab, "command", side_effect=response), redirect_stdout(output):
            lab.failed_peer_evidence("synthetic-peer", child)
        child.communicate.assert_called_once_with(timeout=5)
        self.assertIn("OZERO_FPTN_FAILURE_PEER_MARKER_TRANSCRIPT=" + ",".join(partial), output.getvalue())
        self.assertIn('"tunnel_http": 3', output.getvalue())
        self.assertIn('"tunnel_dns": 1', output.getvalue())
        self.assertIn('"tunnel_syn": 5', output.getvalue())
        self.assertIn('"peer_synack": 2', output.getvalue())
        self.assertIn('"peer_rst": 1', output.getvalue())
        self.assertIn('"tcp_in_checksum_errors": 6', output.getvalue())
        self.assertIn('"rp_filter_fptn0": 1', output.getvalue())

    def test_failure_diagnostics_never_emit_unvalidated_output_or_command_errors(self):
        for payload in ("sensitive-invalid-output", "x" * 8193, "\n".join([PHYSICAL] * 65)):
            with self.subTest(payload_length=len(payload)):
                child = Mock()
                child.communicate.return_value = (payload, None)
                output = io.StringIO()
                with patch.object(lab.lab, "stop_process"), patch.object(lab.lab, "command", side_effect=RuntimeError("private details")), redirect_stdout(output):
                    lab.failed_peer_evidence("synthetic-peer", child)
                self.assertEqual(output.getvalue().splitlines(), [
                    "OZERO_FPTN_FAILURE_PEER_MARKER_TRANSCRIPT=UNAVAILABLE",
                    "OZERO_FPTN_FAILURE_PEER_TCP_DIAGNOSTICS=UNAVAILABLE",
                    "OZERO_FPTN_FAILURE_PEER_INGRESS_COUNTS=UNAVAILABLE",
                ])

    def test_cycle_stages_require_both_complete_ordered_connections(self):
        prefix = "OZERO_INSTALLED_FPTN_CYCLE_"
        stages = ("CLASSIFIER_READY", "NUMERIC_HTTP_STARTED", "NUMERIC_HTTP_OK",
                  "FAKEIP_DNS_STARTED", "FAKEIP_DNS_OK", "FAKEIP_HTTP_STARTED", "FAKEIP_HTTP_OK")
        ordered = [f"{prefix}{cycle}_{stage}" for cycle in (1, 2) for stage in stages]
        lab.verify_cycle_stages(ordered)
        for invalid in (ordered[:-1], ordered[7:] + ordered[:7], ordered + [ordered[-1]]):
            with self.assertRaises(RuntimeError):
                lab.verify_cycle_stages(invalid)

    def test_ingress_observer_uses_real_tun_and_physical_interface(self):
        rules = lab.marker_ingress_rules()
        self.assertEqual((18080, 18081), lab.HTTP_PORTS)
        self.assertIn('iifname "fptn0" ip saddr 172.20.0.0/16 ip daddr 203.0.113.10', rules)
        self.assertIn('iifname "lab1" ip saddr 192.0.2.129 ip daddr 203.0.113.10', rules)
        self.assertIn("tcp dport { 18080, 18081 }", rules)
        self.assertIn("tcp sport { 18080, 18081 }", rules)
        self.assertIn('counter name unexpected_http', rules)
        self.assertIn('counter name unexpected_dns', rules)
        self.assertIn('counter name tunnel_syn', rules)
        self.assertIn('counter name tunnel_ack', rules)
        self.assertIn('oifname "fptn0"', rules)
        self.assertIn('counter name peer_synack', rules)
        self.assertIn('counter name peer_rst', rules)


if __name__ == "__main__":
    unittest.main()
