import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_karing_preflight", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class KaringPreflightTest(unittest.TestCase):
    def observe(self, routes, selected, owners):
        def query(arguments):
            if arguments[1:3] == ["route", "show"]:
                return routes if arguments[0] == "-4" else []
            if arguments[1:3] == ["route", "get"]:
                return [{"dev": selected.get(arguments[3], "eth0")}]
            raise AssertionError(arguments)

        with (
            mock.patch.object(helper, "query_ip_json", side_effect=query),
            mock.patch.object(helper, "tunnel_fd_owners", return_value=iter(owners)),
        ):
            return helper.karing_preflight_route(1000)

    def test_policy_table_requires_selected_full_route_and_unique_owner(self):
        routes = [{"dev": "tun0", "table": 2022, "dst": "default"}]
        selected = {"1.1.1.1": "tun0", "208.67.222.222": "tun0"}
        owner = (123, 0, "karingService", 42)
        self.assertEqual({"interface": "tun0", "owner": "karing"}, self.observe(routes, selected, [owner]))
        self.assertEqual({}, self.observe(routes, {"1.1.1.1": "tun0"}, [owner]))
        self.assertEqual({}, self.observe(routes, selected, [owner, (124, 0, "other", 43)]))
        self.assertEqual({}, self.observe(routes, selected, [(123, 0, "other", 42)]))

    def test_split_defaults_must_share_a_table(self):
        selected = {"1.1.1.1": "tun0", "208.67.222.222": "tun0"}
        owner = (123, 0, "karing", 42)
        routes = [
            {"dev": "tun0", "table": 2022, "dst": "0.0.0.0/1"},
            {"dev": "tun0", "table": 2022, "dst": "128.0.0.0/1"},
        ]
        self.assertEqual({"interface": "tun0", "owner": "karing"}, self.observe(routes, selected, [owner]))
        routes[1]["table"] = 254
        self.assertEqual({}, self.observe(routes, selected, [owner]))
