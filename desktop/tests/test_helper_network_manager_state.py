import importlib.machinery
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_nm_state", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


def completed(stdout=b"", stderr=b"", code=0):
    return type("Completed", (), {"stdout": stdout, "stderr": stderr, "returncode": code})()


class NetworkManagerStateTest(unittest.TestCase):
    def test_network_manager_service_state_handles_active_inactive_missing_and_errors(self):
        for value in (b"active\n",):
            with mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", return_value=completed(stdout=value)):
                self.assertTrue(helper.network_manager_service_active())

        for value in (b"inactive", b"failed"):
            with self.subTest(value=value), \
                    mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", return_value=completed(stdout=value)):
                self.assertFalse(helper.network_manager_service_active())

        for message in (b"Unit NetworkManager.service could not be found.\n",
                        b"Unit NetworkManager.service not found.\n"):
            with self.subTest(message=message), \
                    mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", return_value=completed(stderr=message, code=1)):
                self.assertFalse(helper.network_manager_service_active())

        with mock.patch.object(helper, "validate_installed_executable", side_effect=helper.HelperError("missing")), \
                self.assertRaises(helper.MissingHelperDependency):
            helper.network_manager_service_active()

        with mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError()), \
                self.assertRaisesRegex(helper.MissingHelperDependency, "nmcli is unavailable"):
            helper.network_manager_service_active()

        for failure in (OSError("failed"), subprocess.TimeoutExpired("systemctl", 1)):
            with self.subTest(failure=failure), \
                    mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", side_effect=failure), \
                    self.assertRaisesRegex(helper.HelperError, "state could not be verified"):
                helper.network_manager_service_active()

        for result in (
            completed(stdout=b"x" * 129),
            completed(stderr=b"x" * 8193),
            completed(stderr=b"\xff", code=1),
            completed(stdout=b"\xff"),
            completed(stdout=b"activating"),
            completed(stdout=b"deactivating"),
            completed(code=1, stderr=b"permission denied"),
            completed(code=1, stderr=b"Failed to connect to bus: No such file or directory, not found"),
        ):
            with self.subTest(result=result.stdout[:10], code=result.returncode), \
                    mock.patch.object(helper, "validate_installed_executable"), \
                    mock.patch.object(helper.subprocess, "run", return_value=result), \
                    self.assertRaisesRegex(helper.HelperError, "state could not be verified"):
                helper.network_manager_service_active()

    def test_active_network_manager_vpns_validates_cli_state_and_rows(self):
        uuid = "12345678-1234-4234-8234-123456789abc"
        row = f"{uuid}:WireGuard:wg0\n{uuid}:VPN:tap0\n{uuid}:ethernet:eth0\n"
        with mock.patch.object(helper.subprocess, "run", return_value=completed(row.encode())):
            self.assertEqual([(uuid, "wireguard", "wg0"), (uuid, "vpn", "tap0")],
                             helper.active_network_manager_vpns())

        with mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError()), \
                mock.patch.object(helper, "network_manager_service_active", return_value=False):
            self.assertEqual([], helper.active_network_manager_vpns())
        with mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError()), \
                mock.patch.object(helper, "network_manager_service_active", return_value=True), \
                self.assertRaises(helper.MissingHelperDependency):
            helper.active_network_manager_vpns()

        with mock.patch.object(helper.subprocess, "run", return_value=completed(code=8)), \
                mock.patch.object(helper, "network_manager_service_active", return_value=False):
            self.assertEqual([], helper.active_network_manager_vpns())
        for state in (True, helper.HelperError("state unknown")):
            with self.subTest(state=state), \
                    mock.patch.object(helper.subprocess, "run", return_value=completed(code=8)), \
                    mock.patch.object(helper, "network_manager_service_active", side_effect=(
                        state if isinstance(state, Exception) else lambda: state
                    )), self.assertRaises(helper.HelperError):
                helper.active_network_manager_vpns()

        with mock.patch.object(helper.subprocess, "run", return_value=completed(code=1)), \
                mock.patch.object(helper, "network_manager_service_active") as inspect, \
                self.assertRaises(helper.HelperError):
            helper.active_network_manager_vpns()
        inspect.assert_not_called()

        for failure in (OSError("failed"), subprocess.TimeoutExpired("nmcli", 1)):
            with mock.patch.object(helper.subprocess, "run", side_effect=failure), \
                    self.assertRaisesRegex(helper.HelperError, "could not be inspected"):
                helper.active_network_manager_vpns()

        bad_rows = (
            completed(b"x" * (helper.MAX_IP_OUTPUT_BYTES + 1)),
            completed(code=1),
            completed(b"\xff"),
            completed(b"bad-row\n"),
            completed(b"not-a-uuid:vpn:tun0\n"),
            completed(f"{uuid}:bad type!:tun0\n".encode()),
            completed(f"{uuid}:vpn:device-name-is-too-long\n".encode()),
        )
        for result in bad_rows:
            with self.subTest(code=result.returncode, output=result.stdout[:12]), \
                    mock.patch.object(helper.subprocess, "run", return_value=result), \
                    self.assertRaises(helper.HelperError):
                helper.active_network_manager_vpns()

    def test_missing_nmcli_during_restore_reaches_broker_only_when_manager_active(self):
        state = {"handoffConnections": [
            {"uuid": "12345678-1234-4234-8234-123456789abc", "type": "vpn", "device": "tun0"},
        ]}
        output = io.StringIO()
        broker = helper.SessionBroker(1000, 1000, -1, output)
        with mock.patch.object(helper, "validate_installed_executable"), \
                mock.patch.object(helper.subprocess, "run", side_effect=[
                    FileNotFoundError("/private/path"), completed(b"active\n"),
                    FileNotFoundError(), completed(b"inactive\n"),
                ]) as run:
            with self.assertRaises(helper.MissingHelperDependency) as raised:
                helper.restore_network_manager_vpns(state)
            self.assertEqual("NetworkManager is active but nmcli is unavailable", str(raised.exception))
            broker._respond_failure(1, broker._safe_failure_message(raised.exception), raised.exception)
            self.assertEqual([], helper.active_network_manager_vpns())
        self.assertEqual(4, run.call_count)
        frame = json.loads(output.getvalue())
        self.assertEqual("DEPENDENCY_MISSING", frame["error_code"])
        self.assertEqual({"dependency": "network-manager"}, frame["error_params"])
        self.assertEqual("nmcli is unavailable", frame["error"])
        missing = helper.MissingHelperDependency("nmcli is unavailable")
        self.assertEqual((frame["error_code"], frame["error_params"]),
                         broker._safe_error_payload(broker._safe_failure_message(missing), missing))

    def test_invalid_resolved_links_cannot_look_like_a_successful_dns_preflight(self):
        for link in (
            None, {"Domains": ["~."]}, {"Name": "", "Domains": ["~."]},
            {"Name": "tun9", "Domains": "~."}, {"Name": "tun9", "Domains": [None]},
            {"Name": "tun9", "Domains": [{"RouteOnly": True}]},
            {"Name": "eth0", "Domains": ["~.", None]},
            {"Name": "tun9", "Domains": [{"Name": ".", "RouteOnly": "true"}]},
        ):
            status = {"Interfaces": [{"Name": "eth0"}, link]}
            with self.subTest(link=link):
                with mock.patch.object(helper.subprocess, "run", return_value=completed(json.dumps(status).encode())), \
                        mock.patch.object(helper, "describe_tunnel_device", return_value=None), \
                        self.assertRaises(helper.ResolverInspectionError) as raised:
                    helper.conflicting_resolved_dns_tunnel("ozero0")
                broker = helper.SessionBroker
                self.assertEqual(("RESOLVER_UNAVAILABLE", {}), broker._safe_error_payload(
                    broker._safe_failure_message(raised.exception), raised.exception,
                ))

    def test_valid_idle_and_split_dns_links_allow_connection(self):
        status = {"Interfaces": [
            {"Name": "lo", "Domains": []}, {"Name": "eth0", "Domains": []},
            {"Name": "eth1", "Domains": ["example.org", {"Name": "corp.test", "RouteOnly": True}]},
            {"Name": "ozero0", "Domains": [{"Name": ".", "RouteOnly": True}]},
        ]}
        with mock.patch.object(helper.subprocess, "run", return_value=completed(json.dumps(status).encode())), \
                mock.patch.object(helper, "describe_tunnel_device") as describe:
            self.assertIsNone(helper.conflicting_resolved_dns_tunnel("ozero0"))
        describe.assert_not_called()

    def test_dns_tunnel_conflict_supports_json_text_fallback_and_fails_closed_on_bad_output(self):
        payload = {"Interfaces": [
            None,
            {"Name": "malformed", "Domains": "~."},
            {"Name": "physical", "Domains": ["example.org"]},
            {"Name": "foreign", "Domains": ["~."]},
            {"Name": "foreign2", "Domains": [{"Name": ".", "RouteOnly": True}]},
            {"Name": "ozero0", "Domains": [{"Name": "~."}]},
        ]}
        conflict = {"name": "resolved-dns", "device": "foreign"}
        with mock.patch.object(helper.subprocess, "run", return_value=completed(json.dumps(payload).encode())), \
                mock.patch.object(helper, "describe_tunnel_device", side_effect=[conflict]):
            self.assertEqual(conflict, helper.conflicting_resolved_dns_tunnel("ozero0"))

        text_status = completed(
            b"Global\n  Protocols: -LLMNR\n"
            b"Link 1 (physical)\n  Current Scopes: DNS\n  Protocols: +DefaultRoute\n  DNS Domain: example.org\n"
            b"Link 2 (foreign)\n  Current Scopes: DNS\n  Protocols: -DefaultRoute\n  DNS Domains: ~. corp.example\n",
        )
        with mock.patch.object(helper.subprocess, "run", side_effect=[completed(code=1), text_status]), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=conflict):
            self.assertEqual(conflict, helper.conflicting_resolved_dns_tunnel("ozero0"))

        with mock.patch.object(helper.subprocess, "run", side_effect=FileNotFoundError()):
            self.assertIsNone(helper.conflicting_resolved_dns_tunnel("ozero0"))
        with mock.patch.object(helper.subprocess, "run", side_effect=OSError("failed")), \
                self.assertRaisesRegex(helper.HelperError, "DNS route state could not be inspected"):
            helper.conflicting_resolved_dns_tunnel("ozero0")

        malformed = (
            completed(b"not-json"),
            completed(b"[]"),
            completed(b"x" * (helper.MAX_PROC_OUTPUT_BYTES + 1)),
        )
        for result in malformed:
            with self.subTest(output=result.stdout[:10]), \
                    mock.patch.object(helper.subprocess, "run", return_value=result), \
                    self.assertRaises(helper.HelperError):
                helper.conflicting_resolved_dns_tunnel("ozero0")

        with mock.patch.object(helper.subprocess, "run", side_effect=[completed(code=1), completed(code=1)]), \
                self.assertRaisesRegex(helper.ResolverInspectionError, "resolvectl status exited with status 1"):
            helper.conflicting_resolved_dns_tunnel("ozero0")

    def test_exact_failed_text_status_is_classified_without_echoing_stderr_or_changing_the_fallback(self):
        for stderr, reason in (
            (b"Failed to get link data for private.local: No such device", "device-missing"),
            (b"Failed to get global data: private.local", "global-query"),
            (b"private.local", None),
        ):
            with self.subTest(reason=reason), mock.patch.object(helper.subprocess, "run", side_effect=[
                completed(stderr=b"unknown option: private.local", code=1), completed(stderr=stderr, code=1),
            ]) as invoke, self.assertRaises(helper.ResolverInspectionError) as caught:
                helper.conflicting_resolved_dns_tunnel("ozero0")
            diagnostic = str(caught.exception)
            self.assertEqual(2, invoke.call_count)
            suffix = "resolver status unavailable" + (f": {reason}" if reason else "")
            self.assertTrue(diagnostic.endswith(f"resolvectl status exited with status 1 ({suffix})"), diagnostic)
            self.assertNotIn("private.local", diagnostic)

    def test_json_option_accepts_systemd_255_status_text(self):
        output = b"""Global
           Protocols: -LLMNR -mDNS
    resolv.conf mode: stub
         DNS Servers: 192.0.2.1

Link 2 (enp1s0)
    Current Scopes: DNS
         Protocols: +DefaultRoute -LLMNR

Link 7 (tun9)
    Current Scopes: DNS
         Protocols: -DefaultRoute -LLMNR
        DNS Domain: corp.example
                    ~.
"""
        conflict = ("DNS", "tun9", None)
        with mock.patch.object(helper.subprocess, "run", return_value=completed(output)) as run, \
                mock.patch.object(helper, "describe_tunnel_device", return_value=conflict) as describe:
            self.assertEqual(conflict, helper.conflicting_resolved_dns_tunnel("ozero0"))
        self.assertEqual([helper.RESOLVECTL_PATH, "--json=short", "status"], run.call_args.args[0])
        describe.assert_called_once_with("DNS", "tun9")

    def test_resolver_status_text_and_json_reject_incomplete_or_unknown_data(self):
        for output in (
            b"Global\n", b"Global\n  Protocols: -LLMNR\nLink 2 (tun9)\n",
            b"Global\n  Protocols: -LLMNR\nLink 2 (tun9)\n  Current Scopes: DNS\n  Protocols: +DefaultRoute\n  DNS Domain: ???\n",
            b"Global\n  Protocols: -LLMNR\nunknown\n",
            b'{"Interfaces":', b"null", b'{"Interfaces":[{"Name":"tun9"}]}',
            b'{"Interfaces":[{"Name":"tun9","Domains":null}]}', b"\xff",
        ):
            with self.subTest(output=output), mock.patch.object(helper.subprocess, "run", return_value=completed(output)), \
                    self.assertRaises(helper.ResolverInspectionError):
                helper.conflicting_resolved_dns_tunnel("ozero0")

    def test_resolver_status_text_without_domains_and_own_root_route(self):
        output = b"""Global
  Protocols: -LLMNR
Link 2 (eth0)
  Current Scopes: DNS
  Protocols: +DefaultRoute
Link 3 (ozero0)
  Current Scopes: DNS
  Protocols: -DefaultRoute
  DNS Domain: ~.
"""
        with mock.patch.object(helper.subprocess, "run", return_value=completed(output)), \
                mock.patch.object(helper, "describe_tunnel_device") as describe:
            self.assertIsNone(helper.conflicting_resolved_dns_tunnel("ozero0"))
        describe.assert_not_called()

    def test_systemd_257_258_default_route_and_wrapped_dns_lists(self):
        # resolvectl status: v257/v258 status_ifindex(), dump_list().
        output = b"""Global
           Protocols: -LLMNR -mDNS -DNSOverTLS DNSSEC=no/unsupported
    resolv.conf mode: stub
         DNS Servers: 192.0.2.1:853#dns.example
                      [2001:db8::1]:853#dns.example
                      dead:beef::1
Fallback DNS Servers: 192.0.2.2

Link 7 (tun9)
    Current Scopes: DNS
         Protocols: -DefaultRoute +LLMNR -mDNS -DNSOverTLS DNSSEC=no/unsupported
 Current DNS Server: fe80::1%7
        DNS Servers: fe80::1%7
                     dead:beef::2
        DNS Domain: corp.example
                    ~.
     Default Route: no
"""
        conflict = ("DNS", "tun9", None)
        with mock.patch.object(helper.subprocess, "run", return_value=completed(output)), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=conflict):
            self.assertEqual(conflict, helper.conflicting_resolved_dns_tunnel("ozero0"))

    def test_systemd_249_status_with_unindented_longest_labels(self):
        # systemd v249 resolvectl uses table_print(), right-aligning labels.
        output = b"""Global
Protocols: -LLMNR -mDNS -DNSOverTLS DNSSEC=no/unsupported

Link 2 (eth0)
Current Scopes: none
     Protocols: -DefaultRoute -LLMNR -mDNS -DNSOverTLS DNSSEC=no/unsupported

Link 7 (tun9)
    Current Scopes: DNS
         Protocols: +DefaultRoute -LLMNR -mDNS -DNSOverTLS DNSSEC=no/unsupported
       DNS Servers: 192.0.2.53
       DNS Domain: ~.
"""
        with mock.patch.object(helper.subprocess, "run", side_effect=[completed(code=1), completed(output)]), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=("DNS", "tun9", None)):
            self.assertEqual(("DNS", "tun9", None), helper.conflicting_resolved_dns_tunnel("ozero0"))

    def test_status_rejects_unknown_scopes_fields_and_malformed_servers(self):
        prefix = b"Global\n  Protocols: -LLMNR\nLink 2 (eth0)\n"
        for suffix in (
            b"  Current Scopes: Unknown\n  Protocols: +DefaultRoute\n",
            b"  Current Scopes: none DNS\n  Protocols: +DefaultRoute\n",
            b"  Current Scopes: DNS\n  Protocols: +DefaultRoute\n  Default Route: unknown\n",
            b"  Current Scopes: DNS\n  Protocols: +DefaultRoute\n  DNS Servers: garbage\n",
            b"  Current Scopes: DNS\n  Protocols: +DefaultRoute\n  DNSSEC NTA: example.org\n",
            b"  Current Scopes: DNS\n  Protocols: +DefaultRoute\nDelegate example\n  DNS Domain: ~.\n",
        ):
            with self.subTest(suffix=suffix), mock.patch.object(helper.subprocess, "run", return_value=completed(prefix + suffix)), \
                    self.assertRaises(helper.ResolverInspectionError):
                helper.conflicting_resolved_dns_tunnel("ozero0")

    def test_legacy_resolver_status_rejects_success_without_a_recognized_status(self):
        for output in (b"", b"unknown", b"\xff"):
            with self.subTest(output=output), \
                    mock.patch.object(helper.subprocess, "run", side_effect=[completed(code=1), completed(output)]), \
                    self.assertRaisesRegex(helper.ResolverInspectionError, "resolvectl status text"):
                helper.conflicting_resolved_dns_tunnel("ozero0")

    def test_dns_activation_failure_retries_once_and_hides_raw_stderr(self):
        result = subprocess.CompletedProcess([], 1, b"", b"org.freedesktop.resolve1 activation timed out: private data")
        with mock.patch.object(helper.subprocess, "run", return_value=result) as run, \
                self.assertRaisesRegex(helper.ResolverInspectionError, "status 1.*D-Bus timed out") as failure:
            helper.conflicting_resolved_dns_tunnel("ozero0")
        self.assertEqual(2, run.call_count)
        self.assertEqual(run.call_args_list[0], run.call_args_list[1])
        self.assertIn("activation retry failed", str(failure.exception))
        self.assertNotIn("private data", str(failure.exception))

    def test_dns_activation_retry_still_checks_for_conflicting_dns_routes(self):
        activation_timeout = subprocess.CompletedProcess(
            [], 1, b"", b"org.freedesktop.resolve1 activation timed out",
        )
        recovered = completed(json.dumps({"Interfaces": [{"Name": "tun9", "Domains": ["~."]}]}).encode())
        conflict = ("DNS", "tun9", None)
        with mock.patch.object(helper.subprocess, "run", side_effect=[activation_timeout, recovered]), \
                mock.patch.object(helper, "describe_tunnel_device", return_value=conflict):
            self.assertEqual(conflict, helper.conflicting_resolved_dns_tunnel("ozero0"))

    def test_systemd_unit_metadata_and_control_group_are_validated(self):
        unit = "openvpn-client@office.service"
        properties = {
            "Id": unit,
            "FragmentPath": "/usr/lib/systemd/system/openvpn-client@.service",
            "DropInPaths": "",
            "ActiveState": "active",
            "SubState": "running",
            "MainPID": "42",
            "ControlGroup": "/system.slice/openvpn-client@office.service",
        }
        output = "\n".join(f"{name}={value}" for name, value in properties.items())
        with mock.patch.object(helper, "run_systemctl", return_value=output), \
                mock.patch.object(helper, "validate_installed_file") as validate:
            self.assertEqual(properties, helper.vpn_unit_properties(unit))
        validate.assert_called_once_with(properties["FragmentPath"])

        for invalid_unit in ("unknown.service", "wg-quick@bad name.service"):
            with self.subTest(unit=invalid_unit), \
                    self.assertRaisesRegex(helper.HelperError, "unit name is invalid"):
                helper.vpn_unit_properties(invalid_unit)

        invalid_outputs = (
            output.replace("Id=openvpn-client@office.service", "Id=other.service"),
            output + "\nId=duplicate",
            output.replace("DropInPaths=", "DropInPaths=/etc/systemd/system/override.conf"),
            output.replace("FragmentPath=/usr/lib/systemd/system/openvpn-client@.service",
                           "FragmentPath=/tmp/openvpn-client@.service"),
            "malformed-line\n" + output,
        )
        for invalid in invalid_outputs:
            with self.subTest(output=invalid[:30]), \
                    mock.patch.object(helper, "run_systemctl", return_value=invalid), \
                    self.assertRaises(helper.HelperError):
                helper.vpn_unit_properties(unit)

    def test_systemd_control_group_requires_one_bounded_system_slice(self):
        path = "42/cgroup"
        valid = "0::/system.slice/openvpn-client@office.service\n"
        with mock.patch("builtins.open", return_value=io.StringIO(valid)):
            self.assertEqual("/system.slice/openvpn-client@office.service", helper.systemd_control_group(42))
        with mock.patch("builtins.open", return_value=io.StringIO(valid + "1:name=systemd:/system.slice/other.service\n")):
            self.assertIsNone(helper.systemd_control_group(42))
        with mock.patch("builtins.open", return_value=io.StringIO("0::/user.slice/user-1000.slice\n")):
            self.assertIsNone(helper.systemd_control_group(42))
        with mock.patch("builtins.open", side_effect=OSError("missing")):
            self.assertIsNone(helper.systemd_control_group(42))
        with mock.patch("builtins.open", return_value=io.StringIO("x" * 4097)):
            self.assertIsNone(helper.systemd_control_group(42))

    def test_dns_text_fallback_bounds_output_and_ignores_the_ozero_interface(self):
        with mock.patch.object(helper.subprocess, "run", side_effect=[
            completed(code=1), subprocess.TimeoutExpired("resolvectl", 1),
        ]), self.assertRaisesRegex(helper.HelperError, "DNS route state could not be inspected"):
            helper.conflicting_resolved_dns_tunnel("ozero0")

        oversized = completed(b"x" * (helper.MAX_PROC_OUTPUT_BYTES + 1))
        with mock.patch.object(helper.subprocess, "run", side_effect=[completed(code=1), oversized]), \
                self.assertRaisesRegex(helper.HelperError, "excessive output"):
            helper.conflicting_resolved_dns_tunnel("ozero0")

        with mock.patch.object(helper.subprocess, "run", side_effect=[completed(code=1), completed(code=1)]), \
                self.assertRaisesRegex(helper.ResolverInspectionError, "resolvectl status exited with status 1"):
            helper.conflicting_resolved_dns_tunnel("ozero0")

        own_link = completed(json.dumps({"Interfaces": [{"Name": "ozero0", "Domains": ["~."]}]}).encode())
        with mock.patch.object(helper.subprocess, "run", return_value=own_link), \
                mock.patch.object(helper, "describe_tunnel_device") as describe:
            self.assertIsNone(helper.conflicting_resolved_dns_tunnel("ozero0"))
        describe.assert_not_called()


if __name__ == "__main__":
    unittest.main()
