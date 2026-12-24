"""Check the exact native FPTN scope rule transaction before real installed CI."""
import importlib.util
from pathlib import Path
import unittest
from unittest.mock import Mock, patch

SOURCE = Path(__file__).with_name("native") / "fptn/scoped_startup_smoke.py"
SPEC = importlib.util.spec_from_file_location("fptn_scope_lab", SOURCE)
lab = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(lab)


class FptnScopedStartupSmokeTest(unittest.TestCase):
    def test_scope_is_authorized_only_after_the_independent_deny_gate_and_exact_readback(self):
        network = Mock()
        initial = (1, [None] * 7, "initial")
        scoped = (1, [None] * 9, "scoped")
        with patch.object(lab.ScopedPacketGate, "snapshot", side_effect=[initial, initial, scoped]):
            gate = lab.ScopedPacketGate(network, Mock())
            gate.authorize_scope(1001, "10.77.0.1", 4430, "system.slice/test.scope", 42)
        self.assertEqual(network.nft.call_count, 2)
        initial_script = network.nft.call_args_list[0].kwargs["data"]
        authorization = network.nft.call_args_list[1].kwargs["data"]
        self.assertEqual(initial_script.count("policy drop"), 3)
        self.assertEqual(initial_script.count('oifname "lo" accept'), 2)
        for forbidden in ("skuid", "cgroupv2", "meta mark"):
            self.assertNotIn(forbidden, initial_script)
        self.assertEqual(len(authorization.splitlines()), 2)
        self.assertIn('meta skuid 1001 socket cgroupv2 level 2 "system.slice/test.scope" '
                      f'ip daddr 10.77.0.1 tcp dport 4430 meta mark 0 meta mark set {lab.TAG} accept',
                      authorization)
        self.assertIn(f'oifname "c0" ip daddr 10.77.0.1 tcp dport 4430 meta mark {lab.TAG} meta mark set 0 accept',
                      authorization)
        self.assertNotIn("create table", authorization)
        self.assertNotIn("delete table", authorization)

    def test_changed_owner_or_unexpected_tunnel_cannot_extend_permissions(self):
        network = Mock()
        baseline = (1, [None] * 7, "initial")
        changed = (1, [None] * 7, "changed")
        with patch.object(lab.ScopedPacketGate, "snapshot", side_effect=[baseline, changed]):
            gate = lab.ScopedPacketGate(network, Mock())
            with self.assertRaisesRegex(RuntimeError, "gate changed"):
                gate.authorize_scope(1001, "10.77.0.1", 4430, "system.slice/test.scope", 42)
        with self.assertRaisesRegex(RuntimeError, "Unexpected scoped tunnel"):
            gate.allow_ready_tun("eth0")
        network.nft.assert_called_once()

    def test_revocation_removes_only_exact_non_loopback_handles_and_keeps_deny_table(self):
        network = Mock()
        expected_rules = []
        loopback = [{"match": {"op": "==", "left": {"meta": {"key": "oifname"}}, "right": "lo"}},
                    {"accept": None}]
        for chain, handle in (("output", 11), ("final_egress", 12)):
            expected_rules.append({"rule": {"chain": chain, "handle": handle, "expr": loopback}})
        for chain, handle in (("output", 13), ("final_egress", 14)):
            expected_rules.append({"rule": {"chain": chain, "handle": handle, "expr": [{"accept": None}]}})
        baseline = (1, [None] * 7, "baseline")
        scoped = (1, [{}] * 5 + expected_rules, "scoped")
        with patch.object(lab.ScopedPacketGate, "snapshot",
                          side_effect=[baseline, baseline, scoped, scoped, baseline]):
            gate = lab.ScopedPacketGate(network, Mock())
            gate.authorize_scope(1001, "10.77.0.1", 4430, "system.slice/test.scope", 42)
            gate.revoke_permissions()
        self.assertIsNone(gate.scope)
        self.assertEqual(gate.expected, baseline)
        revocation = network.nft.call_args_list[-1].kwargs["data"]
        self.assertEqual(revocation, f"delete rule inet {lab.TABLE} output handle 13\n"
                                      f"delete rule inet {lab.TABLE} final_egress handle 14\n")
        self.assertNotIn("delete table", revocation)
