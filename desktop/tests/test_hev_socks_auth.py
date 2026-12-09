import importlib.machinery
import importlib.util
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_hev_auth", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)

from desktop.tests.helper_source_module import load_helper_with_sources
source_helper = load_helper_with_sources(
    "process_request_validation.py", module_name="hev_process_request_source",
)


class HevSocksAuthTest(unittest.TestCase):
    helper = helper
    def request(self):
        return {
            "version": self.helper.PLAN_VERSION,
            "mode": "hev",
            "runtimeVersion": self.helper.HEV_VERSION,
            "runtimePlatform": self.helper.HEV_PLATFORM,
            "runtimeSha256": "a" * 64,
            "interfaceName": "ozero",
            "mtu": 1500,
            "ipv4Address": "198.18.0.1",
            "ipv6Address": None,
            "socksHost": "127.0.0.1",
            "socksPort": 1080,
            "udpMode": "tcp",
            "fwmark": self.helper.FWMARK,
        }

    def test_existing_unauthenticated_hev_request_still_works(self):
        request = self.request()

        self.assertEqual(self.helper.parse_hev_request(request), request)
        self.assertNotIn(b"username:", self.helper.build_hev_config(request))

    def test_authenticated_request_is_validated_and_encoded_as_quoted_yaml(self):
        request = self.request() | {"socksUsername": "sdk'user", "socksPassword": "sdk-pass"}

        parsed = self.helper.parse_hev_request(request)
        config = self.helper.build_hev_config(parsed)

        tunnel_config, socks_config = config.decode("utf-8").split("\nsocks5:\n", maxsplit=1)
        self.assertNotIn("username:", tunnel_config)
        self.assertNotIn("password:", tunnel_config)
        self.assertIn("  username: 'sdk''user'", socks_config)
        self.assertIn("  password: 'sdk-pass'", socks_config)

    def test_hev_request_validates_identity_interface_addresses_and_proxy_fields(self):
        request = self.request() | {"ipv6Address": "2001:0db8::2"}
        parsed = self.helper.parse_hev_request(request)
        self.assertEqual("2001:db8::2", parsed["ipv6Address"])

        invalid_requests = (
            self.request() | {"extra": True},
            {key: value for key, value in self.request().items() if key != "fwmark"},
            self.request() | {"version": True},
            self.request() | {"mode": "routes"},
            self.request() | {"runtimeVersion": "other"},
            self.request() | {"runtimePlatform": "linux-arm64"},
            self.request() | {"runtimeSha256": "g" * 64},
            self.request() | {"interfaceName": "tun0"},
            self.request() | {"mtu": True},
            self.request() | {"mtu": 575},
            self.request() | {"ipv4Address": None},
            self.request() | {"ipv4Address": " 198.18.0.1"},
            self.request() | {"ipv4Address": "0.0.0.0"},
            self.request() | {"ipv4Address": "127.0.0.1"},
            self.request() | {"ipv4Address": "224.0.0.1"},
            self.request() | {"ipv6Address": "127.0.0.1"},
            self.request() | {"ipv6Address": "::"},
            self.request() | {"ipv6Address": "ff02::1"},
            self.request() | {"ipv6Address": "fe80::1%eth0"},
            self.request() | {"socksHost": "proxy.example.org"},
            self.request() | {"socksPort": True},
            self.request() | {"socksPort": 80},
            self.request() | {"udpMode": "auto"},
            self.request() | {"fwmark": self.helper.FWMARK + 1},
        )
        for request in invalid_requests:
            with self.subTest(request=request), self.assertRaises(self.helper.HelperError):
                self.helper.parse_hev_request(request)

    def test_hev_request_rejects_unparseable_ipv4_and_nonloopback_proxy(self):
        for invalid in (
            self.request() | {"ipv4Address": "not-an-address"},
            self.request() | {"socksHost": None},
            self.request() | {"socksHost": "192.168.1.1"},
        ):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.parse_hev_request(invalid)

    def test_hev_authentication_accepts_unicode_and_rejects_all_control_classes(self):
        request = self.request() | {"socksUsername": "пользователь", "socksPassword": "секрет"}
        self.assertEqual("секрет", self.helper.parse_hev_request(request)["socksPassword"])

        for invalid in (
            {"socksUsername": "user", "socksPassword": ""},
            {"socksUsername": "user", "socksPassword": "bad\x01value"},
            {"socksUsername": "user", "socksPassword": "bad\u2028value"},
        ):
            with self.subTest(invalid=invalid), self.assertRaises(self.helper.HelperError):
                self.helper.parse_hev_request(self.request() | invalid)

    def test_runtime_digest_must_use_sha256_hex(self):
        request = self.request() | {"runtimeSha256": "not-a-sha256"}

        with self.assertRaises(self.helper.HelperError):
            self.helper.parse_hev_request(request)

    def test_authentication_requires_both_bounded_printable_credentials(self):
        base = self.request()
        invalid_requests = (
            base | {"socksUsername": "user", "socksPassword": None},
            base | {"socksUsername": "", "socksPassword": "pass"},
            base | {"socksUsername": "user", "socksPassword": "bad\nvalue"},
            base | {"socksUsername": "user", "socksPassword": "bad\u0085value"},
            base | {"socksUsername": "u" * 256, "socksPassword": "pass"},
            base | {"socksUsername": "user\ud800", "socksPassword": "pass"},
        )

        for request in invalid_requests:
            with self.subTest(request=request), self.assertRaises(self.helper.HelperError):
                self.helper.parse_hev_request(request)

    def test_authenticated_runtime_config_is_private_to_the_lease_owner(self):
        request = self.helper.parse_hev_request(
            self.request() | {"socksUsername": "sdk-user", "socksPassword": "sdk-secret"},
        )
        lease_id = "12345678-1234-4234-8234-123456789abc"
        with tempfile.TemporaryDirectory() as directory:
            with mock.patch.object(helper, "HEV_CONFIG_DIRECTORY", directory), \
                 mock.patch.object(helper, "ensure_hev_config_directory"), \
                 mock.patch.object(helper, "validate_root_directory"):
                path = Path(self.helper.create_hev_config(lease_id, request, os.getuid(), os.getgid()))
                info = path.stat()
                self.assertEqual(info.st_mode & 0o777, 0o400)
                self.assertEqual(info.st_uid, os.getuid())
                self.assertIn(b"sdk-secret", path.read_bytes())
                self.helper.remove_hev_config(lease_id, os.getuid())
                self.assertFalse(path.exists())



class ExtractedHevSocksAuthTest(HevSocksAuthTest):
    helper = source_helper

    @unittest.skip("runtime config filesystem behavior is covered against the generated helper")
    def test_authenticated_runtime_config_is_private_to_the_lease_owner(self):
        pass

if __name__ == "__main__":
    unittest.main()
