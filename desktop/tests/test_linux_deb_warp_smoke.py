"""Non-privileged checks for the WARP lab's isolation and broker input."""

import base64
from pathlib import Path
import runpy
import secrets
from types import SimpleNamespace
import unittest
from unittest import mock

smoke = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp.py"))))
helper = SimpleNamespace(**runpy.run_path(str(Path(__file__).resolve().parents[1] / "linux/ozero-net-helper")))


class WarpLabTest(unittest.TestCase):
    def test_request_is_accepted_by_the_shipped_validator_and_owns_only_local_endpoint_bypass(self):
        private, public = [base64.b64encode(secrets.token_bytes(32)).decode("ascii") for _ in range(2)]
        payload = smoke.request(helper, private, public)
        validated = helper.validate_session_start_payload(payload, 1000)
        plan = validated["plan"]
        self.assertEqual(["192.0.2.2/32"], plan["bypassRoutes"])
        self.assertEqual(["0.0.0.0/1", "128.0.0.0/1"], plan["tunnelRoutes"])
        self.assertEqual(["10.64.0.1"], validated["dnsServers"])
        self.assertTrue("Endpoint = 192.0.2.2:2408" in validated["profile"])
        self.assertTrue(private not in str(plan))

    def test_refuses_missing_or_reused_namespaces_before_any_command(self):
        for pid, inodes in ((42, []), (1, []), (1, [1, 0, 0]), (1, [0, 1, 0]), (1, [0, 0, 1])):
            with self.subTest(pid=pid, inodes=inodes), \
                    mock.patch.object(smoke.os, "getpid", return_value=pid), \
                    mock.patch.object(smoke.os, "close"), \
                    mock.patch.object(smoke.os, "fstat", side_effect=[SimpleNamespace(st_ino=i) for i in inodes]), \
                    mock.patch.object(smoke.os, "stat", return_value=SimpleNamespace(st_ino=1)), \
                    mock.patch.object(smoke.subprocess, "run") as run:
                with self.assertRaisesRegex(RuntimeError, "namespace"):
                    smoke.isolated(1000, list(range(len(inodes))))
                run.assert_not_called()

    def test_refuses_external_interfaces_or_shared_mounts_before_mounting_runtime(self):
        for links, expected in (([(1, "lo"), (2, "eth0")], "Network namespace"),
                                ([(1, "lo")], "Mount propagation")):
            with self.subTest(links=links), mock.patch.object(smoke.os, "getpid", return_value=1), \
                    mock.patch.object(smoke.os, "close"), \
                    mock.patch.object(smoke.os, "fstat", return_value=SimpleNamespace(st_ino=2)), \
                    mock.patch.object(smoke.os, "stat", return_value=SimpleNamespace(st_ino=1)), \
                    mock.patch.object(smoke.socket, "if_nameindex", return_value=links), \
                    mock.patch.object(Path, "read_text", return_value="1 2 0:1 / / rw shared:1 - ext4 /dev/x rw"), \
                    mock.patch.object(smoke.subprocess, "run") as run:
                with self.assertRaisesRegex(RuntimeError, expected):
                    smoke.isolated(1000, [10, 11, 12])
                run.assert_not_called()

    def test_latest_handshake_requires_exactly_the_requested_peer(self):
        for output in ("", "other 100", "wanted 100\nother 200", "wanted"):
            with self.subTest(output=output), mock.patch.object(smoke.subprocess, "run",
                    return_value=SimpleNamespace(stdout=output)):
                with self.assertRaisesRegex(RuntimeError, "identity"):
                    smoke.handshake("lab", "awg", "tun", "wanted")
