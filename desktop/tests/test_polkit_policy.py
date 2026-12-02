import unittest
import xml.etree.ElementTree as ET
from pathlib import Path


POLICY_FILE = Path(__file__).resolve().parents[1] / "linux" / "org.ozero.vpn.policy"
HELPER_FILE = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
KOTLIN_ROOT = Path(__file__).resolve().parents[1] / "src" / "main" / "kotlin" / "ru" / "ozero" / "desktop"
BROKER_FILE = KOTLIN_ROOT / "vpn" / "linux" / "LinuxHelperSessionBroker.kt"
HELPER_PATH = "/usr/libexec/ozero/ozero-net-helper"
ACTION_ID = "org.ozero.vpn.session"
LAUNCHERS = (
    "engines/byedpi/LinuxByeDpiProcessLauncher.kt",
    "vpn/linux/LinuxHevPrivilegedProvider.kt",
    "vpn/linux/LinuxTelegramUnderlayRelay.kt",
    "vpn/linux/LinuxWarpSessionProvider.kt",
    "vpn/routing/LinuxRouteConfigurator.kt",
)
LEGACY_OPERATIONS = (
    "start-bydpi",
    "start-fptn-tun",
    "start-urnetwork-tun",
    "start-singbox-tun",
    "start-tgwss-underlay",
    "stop",
)


class PolkitPolicyTest(unittest.TestCase):
    def test_one_session_kept_action_covers_the_exact_helper_command(self):
        root = ET.parse(POLICY_FILE).getroot()
        actions = {action.attrib["id"]: action for action in root.findall("action")}
        self.assertEqual({ACTION_ID}, set(actions))

        action = actions[ACTION_ID]
        defaults = action.find("defaults")
        annotations = {
            annotation.attrib["key"]: annotation.text
            for annotation in action.findall("annotate")
        }
        self.assertEqual("no", defaults.findtext("allow_any"))
        self.assertEqual("no", defaults.findtext("allow_inactive"))
        self.assertEqual("auth_self_keep", defaults.findtext("allow_active"))
        self.assertEqual(HELPER_PATH, annotations["org.freedesktop.policykit.exec.path"])
        self.assertEqual("session", annotations["org.freedesktop.policykit.exec.argv1"])
        broker_source = BROKER_FILE.read_text(encoding="utf-8")
        self.assertIn('ProcessBuilder(PKEXEC, HELPER, "session").start()', broker_source)

    def test_every_engine_uses_the_same_long_lived_broker(self):
        for relative_path in LAUNCHERS:
            with self.subTest(source=relative_path):
                source = (KOTLIN_ROOT / relative_path).read_text(encoding="utf-8")
                self.assertTrue(
                    "LinuxHelperSessionBroker" in source,
                    f"{relative_path} must use the single session broker",
                )
                self.assertFalse(
                    "/usr/bin/pkexec" in source,
                    f"{relative_path} must not start another Polkit process",
                )

        helper_source = HELPER_FILE.read_text(encoding="utf-8")
        self.assertTrue(
            'if operation != "session":' in helper_source,
            "the privileged executable must expose only the session broker action",
        )
        for legacy_operation in LEGACY_OPERATIONS:
            self.assertNotIn(f'ProcessBuilder(PKEXEC, HELPER, "{legacy_operation}"', "\n".join(
                (KOTLIN_ROOT / path).read_text(encoding="utf-8") for path in LAUNCHERS
            ))

    def test_root_helper_dispatches_only_validated_request_modes(self):
        helper_source = HELPER_FILE.read_text(encoding="utf-8")
        for mode in (
            "stop",
            "routes",
            "warp",
            "hev",
            "byedpi",
            "fptn-tun",
            "urnetwork-tun",
            "singbox-tun",
            "tgwss-underlay",
            "tgwss-warp-egress",
        ):
            with self.subTest(mode=mode):
                self.assertTrue(f'"{mode}"' in helper_source, f"broker must support validated mode {mode}")
        self.assertTrue(
            "def validate_stop_request(value):" in helper_source,
            "stop requests must use a strict schema before touching leases",
        )


if __name__ == "__main__":
    unittest.main()
