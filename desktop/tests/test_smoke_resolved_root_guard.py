import runpy
from pathlib import Path
import unittest

lab = runpy.run_path(str(Path(__file__).with_name("smoke_resolved_root_guard.py")))


class ResolvedRootGuardFixtureTest(unittest.TestCase):
    def test_exact_resolver_uid_guard_has_only_protected_dns_exceptions(self):
        rules = lab["resolver_guard"](123)
        self.assertIn("meta skuid 123 jump resolver_egress", rules)
        self.assertEqual(rules.count("th dport 53 return"), 2)
        self.assertIn('meta oifname "ozero-qa" ip daddr 198.51.100.2', rules)
        self.assertIn('meta oifname "ozero-qa" ip6 daddr 2001:db8:20::2', rules)
        self.assertIn('tcp dport 853 counter drop comment "foreign-dot"', rules)
        self.assertIn('counter drop comment "foreign-resolver"', rules)
        self.assertNotIn("meta mark", rules)
        self.assertNotIn("192.0.2.2", rules)
        for uid in (0, -1, True, 2**32 - 1, "123"):
            with self.subTest(uid=uid), self.assertRaises(RuntimeError):
                lab["resolver_guard"](uid)

    def test_only_dns_answer_record_proves_received_peer_response(self):
        packet = lab["query"]("tcp-proof.ozero.test")
        answer, name = lab["dns_response"](packet, lab["ANSWER"])
        self.assertEqual(name, "tcp-proof.ozero.test")
        self.assertTrue(lab["has_ipv4_answer"](answer, lab["ANSWER"]))
        self.assertFalse(lab["has_ipv4_answer"](answer, lab["DECOY"]))
        self.assertFalse(lab["has_ipv4_answer"](answer[:-1], lab["ANSWER"]))
        truncated, _ = lab["dns_response"](packet, lab["ANSWER"], True)
        self.assertFalse(lab["has_ipv4_answer"](truncated, lab["ANSWER"]))
        # The address appearing as arbitrary trailing bytes is insufficient.
        self.assertFalse(lab["has_ipv4_answer"](truncated + answer[-4:], lab["ANSWER"]))
        with self.assertRaises(RuntimeError):
            lab["dns_response"](lab["query"]("unrelated.example"), lab["DECOY"])


if __name__ == "__main__":
    unittest.main()
