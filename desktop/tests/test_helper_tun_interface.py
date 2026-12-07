import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_tun_interface", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperTunInterfaceTest(unittest.TestCase):
    interface_name = "ozero-tun1"

    def test_accepts_ready_tun_and_matching_ipv4_ipv6_addresses(self):
        plan = {"mtu": 1280, "addresses": ["10.64.0.2/32", "fd00::2/128"]}
        with mock.patch.object(
            helper,
            "query_ip_json",
            side_effect=[[link_entry()], address_entry("10.64.0.2", "fd00::2", "bad-address")],
        ) as query:
            helper.ensure_tun_interface(self.interface_name, plan)
        self.assertEqual(2, query.call_count)

        with mock.patch.object(helper, "query_ip_json", return_value=[link_entry()]):
            helper.ensure_tun_interface(self.interface_name, {"mtu": 1280, "addresses": []})

    def test_rejects_missing_wrong_or_misconfigured_tun_link(self):
        invalid_links = (
            [],
            ["not-an-object"],
            [link_entry(kind="dummy")],
            [link_entry(flags=["DOWN"])],
            [link_entry(mtu=1380)],
        )
        for link in invalid_links:
            with self.subTest(link=link), mock.patch.object(helper, "query_ip_json", return_value=link):
                with self.assertRaisesRegex(helper.HelperError, "tunnel interface"):
                    helper.ensure_tun_interface(self.interface_name, {"mtu": 1280, "addresses": []})

    def test_rejects_unreadable_or_missing_tun_addresses(self):
        plan = {"mtu": 1280, "addresses": ["10.64.0.2/32"]}
        with mock.patch.object(helper, "query_ip_json", side_effect=[[link_entry()], []]):
            with self.assertRaisesRegex(helper.HelperError, "addresses could not be checked"):
                helper.ensure_tun_interface(self.interface_name, plan)

        with mock.patch.object(helper, "query_ip_json", side_effect=[[link_entry()], address_entry("10.64.0.3")]):
            with self.assertRaisesRegex(helper.HelperError, "addresses do not match"):
                helper.ensure_tun_interface(self.interface_name, plan)

    def test_singbox_interface_requires_the_lease_alias_and_exact_route_plan(self):
        state = {
            "uuid": "12345678-1234-1234-8234-123456789abc",
            "interfaceName": self.interface_name,
            "addresses": ["10.64.0.2/32"],
            "mtu": 1280,
        }
        plan = {"addresses": ["10.64.0.2/32"], "mtu": 1280}
        with mock.patch.object(
            helper,
            "query_ip_json",
            side_effect=[
                [link_entry()],
                address_entry("10.64.0.2"),
                [link_entry(alias="Ozero sing-box " + state["uuid"])],
            ],
        ):
            helper.ensure_singbox_tun_interface(state, plan)

        with mock.patch.object(
            helper,
            "query_ip_json",
            side_effect=[[link_entry()], address_entry("10.64.0.2"), [link_entry(alias="other")]],
        ):
            with self.assertRaisesRegex(helper.HelperError, "identity does not match"):
                helper.ensure_singbox_tun_interface(state, plan)

        with mock.patch.object(
            helper,
            "query_ip_json",
            side_effect=[
                [link_entry()],
                address_entry("10.64.0.2", "10.64.0.3"),
                [link_entry(alias="Ozero sing-box " + state["uuid"])],
            ],
        ):
            with self.assertRaisesRegex(helper.HelperError, "route plan does not match"):
                helper.ensure_singbox_tun_interface(state, {"addresses": ["10.64.0.3/32"], "mtu": 1280})


def link_entry(kind="tun", flags=None, mtu=1280, alias=None):
    entry = {
        "linkinfo": {"info_kind": kind},
        "flags": ["UP"] if flags is None else flags,
        "mtu": mtu,
    }
    if alias is not None:
        entry["ifalias"] = alias
    return entry


def address_entry(*locals_):
    return [{"addr_info": [{"local": value} for value in locals_]}]


if __name__ == "__main__":
    unittest.main()
