import contextlib
import errno
import io
import runpy
import socket
import sys
from pathlib import Path
import unittest
from unittest import mock

lab = runpy.run_path(str(Path(__file__).with_name("smoke_resolved_root_guard.py")))


class ResolvedRootGuardFixtureTest(unittest.TestCase):
    def test_physical_log_diagnostic_classifies_known_names_without_exposing_data(self):
        classify = lab["physical_log_change"]
        baseline = "READY\n"
        known = {"old.ozero.test": "PRIOR_QUERY", "current.ozero.test": "CURRENT_QUERY"}
        self.assertEqual(classify(baseline, baseline + "UDP address old.ozero.test\n", known), "PRIOR_QUERY")
        self.assertEqual(classify(baseline, baseline + "UDP address current.ozero.test\n", known), "CURRENT_QUERY")
        self.assertEqual(classify(baseline, baseline + "UDP address secret\n", known), "OTHER")
        self.assertEqual(classify(baseline, "changed secret", known), "NON_APPEND")
        self.assertEqual(classify(baseline, baseline + "DOT address\n", known), "OTHER")
        self.assertEqual(classify(baseline, baseline + "UDP address old.ozero.test\nUDP address secret\n", known),
                         "OTHER,PRIOR_QUERY")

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

    def test_local_forwarder_sender_accepts_only_expected_kernel_reject_or_exact_send(self):
        output = io.StringIO()
        sender = mock.MagicMock()
        sender.__enter__.return_value = sender
        with mock.patch.object(socket, "socket", return_value=sender), mock.patch.object(
            sys, "argv", ["probe", "23456"]
        ), contextlib.redirect_stdout(output):
            sender.sendto.side_effect = PermissionError(errno.EPERM, "blocked")
            exec(lab["LOCAL_FORWARDER_PROBE_CODE"], {})
            sender.sendto.assert_called_once_with(b"probe", ("127.0.0.1", 23456))
            self.assertEqual(output.getvalue(), "DROP_EPERM\n")
            for failure in (PermissionError(errno.EACCES, "unexpected"), OSError(errno.EIO, "unexpected")):
                with self.subTest(failure=failure), self.assertRaises(OSError):
                    sender.sendto.side_effect = failure
                    exec(lab["LOCAL_FORWARDER_PROBE_CODE"], {})
            sender.sendto.side_effect = None
            sender.sendto.return_value = 4
            with self.assertRaisesRegex(RuntimeError, "LOCAL_FORWARDER_INCOMPLETE_SEND"):
                exec(lab["LOCAL_FORWARDER_PROBE_CODE"], {})
            sender.sendto.return_value = 5
            exec(lab["LOCAL_FORWARDER_PROBE_CODE"], {})
            self.assertTrue(output.getvalue().endswith("SEND_ACCEPTED\n"))

    def test_local_forwarder_decoy_proves_no_delivery_even_if_send_reports_success(self):
        verify = lab["verify_local_forwarder_blocked"]
        verify(lambda _: "DROP_EPERM")
        verify(lambda _: "SEND_ACCEPTED")
        with self.assertRaisesRegex(RuntimeError, "LOCAL_FORWARDER_INVALID_SEND_OUTCOME"):
            verify(lambda _: "UNKNOWN")

        def deliver(port):
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sender:
                sender.sendto(b"probe", ("127.0.0.1", port))
            # Even a reported reject cannot hide a packet delivered to the decoy.
            return "DROP_EPERM"

        with self.assertRaisesRegex(RuntimeError, "PRODUCTION_LOCAL_FORWARDER_ESCAPE"):
            verify(deliver)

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
