import io
import json
from contextlib import ExitStack
from types import SimpleNamespace
import unittest
from unittest import mock

from helper_source_module import load_helper_with_sources

helper = load_helper_with_sources(module_name="ozero_karing_receipt_boundaries")
ROUTE = {"interface": "tun0", "interfaceIndex": 7, "owner": "karing"}
OWNER = (123, 1000, "karingService", 42)
TARGET = "/opt/karing/karingService"
DIRECTORY = SimpleNamespace(st_mode=helper.stat.S_IFDIR | 0o755, st_dev=4, st_ino=9)


class KaringReceiptBoundariesTest(unittest.TestCase):
    def test_receipt_rejects_identity_changes_and_unavailable_evidence(self):
        cases = {
            "route_missing": {"karing_preflight_route": {"return_value": {}}},
            "foreign_uid": {"tunnel_fd_owners": {"return_value": [(123, 1001, "karingService", 42)]}},
            "foreign_name": {"tunnel_fd_owners": {"return_value": [(123, 1000, "other", 42)]}},
            "unverified": {"karing_executable_verified": {"return_value": False}},
            "relative_executable": {"readlink": {"return_value": "karingService"}},
            "resolved_path_changed": {"realpath": {"return_value": "/other/karingService"}},
            "not_directory": {"stat": {"return_value": SimpleNamespace(st_mode=helper.stat.S_IFREG)}},
            "inspection_failed": {"readlink": {"side_effect": OSError("private detail")}},
            "verification_changed": {"karing_executable_verified": {"side_effect": [True, False]}},
            "executable_changed": {"readlink": {"side_effect": [TARGET, "/other/karingService"]}},
            "directory_changed": {"stat": {"side_effect": [DIRECTORY, SimpleNamespace(
                st_mode=helper.stat.S_IFDIR | 0o755, st_dev=4, st_ino=10)]}},
            "route_changed": {"karing_preflight_route": {"side_effect": [ROUTE, dict(ROUTE, interfaceIndex=8)]}},
        }
        defaults = {
            "karing_preflight_route": (helper, {"return_value": ROUTE}),
            "tunnel_fd_owners": (helper, {"return_value": [OWNER]}),
            "karing_executable_verified": (helper, {"return_value": True}),
            "readlink": (helper.os, {"return_value": TARGET}),
            "realpath": (helper.os.path, {"return_value": TARGET}),
            "stat": (helper.os, {"return_value": DIRECTORY}),
        }
        for case, overrides in cases.items():
            with self.subTest(case=case), ExitStack() as stack:
                for name, (target, options) in defaults.items():
                    stack.enter_context(mock.patch.object(target, name, **overrides.get(name, options)))
                self.assertEqual({}, helper.karing_installation_receipt(1000))

    def test_ambiguous_routes_never_authorize_or_inspect_a_tunnel_owner(self):
        with mock.patch.object(helper, "selected_full_tunnel_devices",
                               side_effect=helper.AmbiguousTunnelObservationError("ambiguous")), \
                mock.patch.object(helper, "tunnel_fd_owners") as owners:
            self.assertEqual({}, helper.karing_preflight_route(1000))
            owners.assert_not_called()

    def test_identity_worker_hides_inspection_failure_and_completes(self):
        output = io.StringIO()
        broker = helper.SessionBroker(1000, 1000, -1, output, error_output=io.StringIO(), persistent_recovery=False)
        with mock.patch.object(helper, "karing_installation_receipt", side_effect=OSError("private detail")), \
                mock.patch.object(broker, "_worker_finished") as finished:
            broker._karing_identity_worker("12345678-1234-4234-8234-123456789abc")
        response = json.loads(output.getvalue())
        self.assertTrue(response["ok"])
        self.assertEqual({}, response["result"])
        self.assertNotIn("private detail", output.getvalue())
        finished.assert_called_once()
