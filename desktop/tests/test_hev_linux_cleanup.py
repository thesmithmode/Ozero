import importlib.machinery
import importlib.util
from pathlib import Path
import subprocess
import unittest
from unittest import mock


SMOKE_PATH = Path(__file__).with_name("smoke_linux_tunnel_traffic.py")
LOADER = importlib.machinery.SourceFileLoader("hev_linux_traffic_smoke", str(SMOKE_PATH))
SPEC = importlib.util.spec_from_loader(LOADER.name, LOADER)
SMOKE = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(SMOKE)


class HevLinuxCleanupTest(unittest.TestCase):
    def test_route_cleanup_accepts_kernel_removal_with_disappeared_tun(self):
        for prefix, family in (("203.0.113.7/32", "-4"), ("2001:db8::7/128", "-6")):
            with self.subTest(prefix=prefix):
                deletion = subprocess.CompletedProcess(
                    args=[],
                    returncode=1,
                    stdout="",
                    stderr='Cannot find device "ozero-v6"',
                )
                no_routes = subprocess.CompletedProcess(args=[], returncode=0, stdout="[]", stderr="")

                with mock.patch.object(SMOKE, "run", side_effect=[deletion, no_routes]) as run:
                    SMOKE.remove_test_route("ip", prefix)

                self.assertEqual(run.call_count, 2)
                self.assertEqual(
                    run.call_args_list[0].args[0],
                    ["ip", family, "route", "del", prefix, "dev", SMOKE.INTERFACE],
                )
                self.assertEqual(
                    run.call_args_list[1].args[0],
                    ["ip", "-j", family, "route", "show", "exact", prefix],
                )

    def test_route_cleanup_fails_when_owned_route_remains(self):
        deletion = subprocess.CompletedProcess(args=[], returncode=2, stdout="", stderr="Operation not permitted")
        owned_route = subprocess.CompletedProcess(
            args=[],
            returncode=0,
            stdout='[{"dst":"203.0.113.7","dev":"ozero-v6"}]',
            stderr="",
        )

        with mock.patch.object(SMOKE, "run", side_effect=[deletion, owned_route]):
            with self.assertRaisesRegex(RuntimeError, "A test IPv4 or IPv6 route could not be removed"):
                SMOKE.remove_test_route("ip", "203.0.113.7/32")

    def test_route_cleanup_preserves_route_added_by_another_interface(self):
        deletion = subprocess.CompletedProcess(args=[], returncode=0, stdout="", stderr="")
        foreign_route = subprocess.CompletedProcess(
            args=[],
            returncode=0,
            stdout='[{"dst":"203.0.113.7","dev":"eth0"}]',
            stderr="",
        )

        with mock.patch.object(SMOKE, "run", side_effect=[deletion, foreign_route]) as run:
            SMOKE.remove_test_route("ip", "203.0.113.7/32")

        self.assertEqual(run.call_count, 2)
        self.assertEqual(run.call_args_list[0].args[0][-2:], ["dev", SMOKE.INTERFACE])

    def test_route_cleanup_fails_when_route_state_cannot_be_verified(self):
        deletion = subprocess.CompletedProcess(args=[], returncode=1, stdout="", stderr="route not found")
        failed_query = subprocess.CompletedProcess(args=[], returncode=2, stdout="", stderr="invalid JSON")

        with mock.patch.object(SMOKE, "run", side_effect=[deletion, failed_query]):
            with self.assertRaisesRegex(RuntimeError, "route state could not be verified"):
                SMOKE.remove_test_route("ip", "203.0.113.7/32")


if __name__ == "__main__":
    unittest.main()
