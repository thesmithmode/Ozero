import argparse
from contextlib import ExitStack
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch, call
from types import SimpleNamespace

import acceptance_linux_deb as acceptance


class AcceptanceContractTest(unittest.TestCase):
    def test_sha_requires_full_lowercase_hex(self):
        self.assertEqual(acceptance.sha_argument("a" * 40), "a" * 40)
        for value in ("a" * 39, "A" * 40, "g" * 40, "a" * 40 + "\n"):
            with self.assertRaises(argparse.ArgumentTypeError):
                acceptance.sha_argument(value)

    def test_refusal_and_retry_share_namespace_and_home(self):
        owner = SimpleNamespace(pw_name="runner")
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            stack.enter_context(patch.object(acceptance.os, "geteuid", return_value=1000))
            stack.enter_context(patch.object(acceptance, "resolver_snapshot", return_value="dns"))
            stack.enter_context(patch.object(acceptance, "namespace_resources", return_value="links"))
            stack.enter_context(patch.object(acceptance, "verify_restored"))
            stack.enter_context(patch.object(acceptance, "remove_policy_fixture"))
            stack.enter_context(patch.object(acceptance.replay, "lease_snapshot", return_value=set()))
            stack.enter_context(patch.object(acceptance.replay, "create_namespace", return_value="isolated"))
            stack.enter_context(patch.object(acceptance.replay, "setup_loopback_namespace"))
            stack.enter_context(patch.object(acceptance.replay, "routing_policy_snapshot", return_value="routes"))
            stack.enter_context(patch.object(acceptance.replay, "install_policy_fixture"))
            cleanup = stack.enter_context(patch.object(acceptance.replay, "cleanup_namespace"))
            phase = stack.enter_context(patch.object(acceptance, "run_phase"))
            root = Path(directory)
            refusal_steps, retry_steps = [], []
            progress = {}
            acceptance.exercise(Path("/launcher"), owner, root, "effective-ipv6", refusal_steps, retry_steps, progress)
            home = root / "home"
            self.assertEqual(phase.call_args_list, [
                call("isolated", Path("/launcher"), owner, home, "effective-ipv6", refusal_steps),
                call("isolated", Path("/launcher"), owner, home, None, retry_steps),
            ])
            self.assertIn({"name": "routing-interfaces-ports-processes-restored", "status": "passed"}, refusal_steps)
            self.assertIn({"name": "resolver-and-leases-restored", "status": "passed"}, refusal_steps)
            self.assertIn({"name": "fixture-removed", "status": "passed"}, refusal_steps)
            self.assertIn({"name": "same-namespace-home-restored", "status": "passed"}, retry_steps)
            cleanup.assert_called_once_with("isolated")

    def test_failure_still_cleans_namespace_and_never_retries(self):
        owner = SimpleNamespace(pw_name="runner")
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            stack.enter_context(patch.object(acceptance.os, "geteuid", return_value=1000))
            stack.enter_context(patch.object(acceptance, "resolver_snapshot", return_value="dns"))
            stack.enter_context(patch.object(acceptance, "namespace_resources", return_value="links"))
            stack.enter_context(patch.object(acceptance.replay, "lease_snapshot", return_value=set()))
            stack.enter_context(patch.object(acceptance.replay, "create_namespace", return_value="isolated"))
            stack.enter_context(patch.object(acceptance.replay, "setup_loopback_namespace"))
            stack.enter_context(patch.object(acceptance.replay, "routing_policy_snapshot", return_value="routes"))
            stack.enter_context(patch.object(acceptance.replay, "install_policy_fixture"))
            cleanup = stack.enter_context(patch.object(acceptance.replay, "cleanup_namespace"))
            phase = stack.enter_context(patch.object(acceptance, "run_phase", side_effect=RuntimeError))
            with self.assertRaises(RuntimeError):
                acceptance.exercise(Path("/launcher"), owner, Path(directory), "effective-ipv4", [], [], {})
            cleanup.assert_called_once_with("isolated")
            self.assertEqual(phase.call_count, 1)

    def test_failure_diagnostics_are_fixed_labels(self):
        self.assertEqual(acceptance.failure_reason(RuntimeError("Installed app did not capture /private/path")),
                         "diagnostic-missing")
        self.assertEqual(acceptance.failure_reason(RuntimeError("secret=private")), "other")

    def test_retry_failure_is_separate_from_refusal_evidence(self):
        owner = SimpleNamespace(pw_name="runner")
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            stack.enter_context(patch.object(acceptance.os, "geteuid", return_value=1000))
            stack.enter_context(patch.object(acceptance, "resolver_snapshot", return_value="dns"))
            stack.enter_context(patch.object(acceptance, "namespace_resources", return_value="links"))
            stack.enter_context(patch.object(acceptance, "verify_restored"))
            stack.enter_context(patch.object(acceptance, "remove_policy_fixture"))
            stack.enter_context(patch.object(acceptance.replay, "lease_snapshot", return_value=set()))
            stack.enter_context(patch.object(acceptance.replay, "create_namespace", return_value="isolated"))
            stack.enter_context(patch.object(acceptance.replay, "setup_loopback_namespace"))
            stack.enter_context(patch.object(acceptance.replay, "routing_policy_snapshot", return_value="routes"))
            stack.enter_context(patch.object(acceptance.replay, "install_policy_fixture"))
            cleanup = stack.enter_context(patch.object(acceptance.replay, "cleanup_namespace"))
            stack.enter_context(patch.object(acceptance, "run_phase", side_effect=[None, RuntimeError("failed")]))
            steps, retry, progress = [], [], {}
            with self.assertRaises(RuntimeError):
                acceptance.exercise(Path("/launcher"), owner, Path(directory), "effective-ipv4", steps, retry, progress)
            self.assertEqual(progress["phase"], "retry-lifecycle")
            self.assertIn({"name": "fixture-removed", "status": "passed"}, steps)
            self.assertEqual(retry, [])
            cleanup.assert_called_once_with("isolated")


if __name__ == "__main__":
    unittest.main()
