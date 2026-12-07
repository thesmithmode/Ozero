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


class HevSocksAuthTest(unittest.TestCase):
    def request(self):
        return {
            "version": helper.PLAN_VERSION,
            "mode": "hev",
            "runtimeVersion": helper.HEV_VERSION,
            "runtimePlatform": helper.HEV_PLATFORM,
            "runtimeSha256": "a" * 64,
            "interfaceName": "ozero",
            "mtu": 1500,
            "ipv4Address": "198.18.0.1",
            "ipv6Address": None,
            "socksHost": "127.0.0.1",
            "socksPort": 1080,
            "udpMode": "tcp",
            "fwmark": helper.FWMARK,
        }

    def test_existing_unauthenticated_hev_request_still_works(self):
        request = self.request()

        self.assertEqual(helper.parse_hev_request(request), request)
        self.assertNotIn(b"username:", helper.build_hev_config(request))

    def test_authenticated_request_is_validated_and_encoded_as_quoted_yaml(self):
        request = self.request() | {"socksUsername": "sdk'user", "socksPassword": "sdk-pass"}

        parsed = helper.parse_hev_request(request)
        config = helper.build_hev_config(parsed)

        tunnel_config, socks_config = config.decode("utf-8").split("\nsocks5:\n", maxsplit=1)
        self.assertNotIn("username:", tunnel_config)
        self.assertNotIn("password:", tunnel_config)
        self.assertIn("  username: 'sdk''user'", socks_config)
        self.assertIn("  password: 'sdk-pass'", socks_config)

    def test_runtime_digest_must_use_sha256_hex(self):
        request = self.request() | {"runtimeSha256": "not-a-sha256"}

        with self.assertRaises(helper.HelperError):
            helper.parse_hev_request(request)

    def test_authentication_requires_both_bounded_printable_credentials(self):
        base = self.request()
        invalid_requests = (
            base | {"socksUsername": "user"},
            base | {"socksUsername": "", "socksPassword": "pass"},
            base | {"socksUsername": "user", "socksPassword": "bad\nvalue"},
            base | {"socksUsername": "user", "socksPassword": "bad\u0085value"},
            base | {"socksUsername": "u" * 256, "socksPassword": "pass"},
            base | {"socksUsername": "user\ud800", "socksPassword": "pass"},
        )

        for request in invalid_requests:
            with self.subTest(request=request), self.assertRaises(helper.HelperError):
                helper.parse_hev_request(request)

    def test_authenticated_runtime_config_is_private_to_the_lease_owner(self):
        request = helper.parse_hev_request(
            self.request() | {"socksUsername": "sdk-user", "socksPassword": "sdk-secret"},
        )
        lease_id = "12345678-1234-4234-8234-123456789abc"
        with tempfile.TemporaryDirectory() as directory:
            with mock.patch.object(helper, "HEV_CONFIG_DIRECTORY", directory), \
                 mock.patch.object(helper, "ensure_hev_config_directory"), \
                 mock.patch.object(helper, "validate_root_directory"):
                path = Path(helper.create_hev_config(lease_id, request, os.getuid(), os.getgid()))
                info = path.stat()
                self.assertEqual(info.st_mode & 0o777, 0o400)
                self.assertEqual(info.st_uid, os.getuid())
                self.assertIn(b"sdk-secret", path.read_bytes())
                helper.remove_hev_config(lease_id, os.getuid())
                self.assertFalse(path.exists())


if __name__ == "__main__":
    unittest.main()
