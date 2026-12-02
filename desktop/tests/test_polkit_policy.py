import unittest
import xml.etree.ElementTree as ET
from pathlib import Path


POLICY_FILE = Path(__file__).resolve().parents[1] / "linux" / "org.ozero.vpn.policy"
HELPER_FILE = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
KOTLIN_ROOT = Path(__file__).resolve().parents[1] / "src" / "main" / "kotlin" / "ru" / "ozero" / "desktop"
HELPER_PATH = "/usr/libexec/ozero/ozero-net-helper"
HELPER_OPERATIONS = {
    "org.ozero.vpn.start": "start",
    "org.ozero.vpn.bydpi-start": "start-bydpi",
    "org.ozero.vpn.fptn-tun-start": "start-fptn-tun",
    "org.ozero.vpn.urnetwork-tun-start": "start-urnetwork-tun",
    "org.ozero.vpn.singbox-tun-start": "start-singbox-tun",
    "org.ozero.vpn.tgwss-underlay-start": "start-tgwss-underlay",
    "org.ozero.vpn.stop": "stop",
}
LAUNCHER_CALLS = {
    "start": (
        ("vpn/linux/LinuxHevPrivilegedProvider.kt", 'ProcessBuilder(PKEXEC, HELPER, "start", leaseId)'),
        ("vpn/routing/LinuxRouteConfigurator.kt", 'run(listOf("start", leaseId), jsonPlan)'),
    ),
    "start-bydpi": (
        ("engines/byedpi/LinuxByeDpiProcessLauncher.kt", 'ProcessBuilder(PKEXEC, HELPER, "start-bydpi", leaseId)'),
    ),
    "start-fptn-tun": (
        ("vpn/routing/LinuxRouteConfigurator.kt", 'run(listOf("start-fptn-tun", leaseId), request)'),
    ),
    "start-urnetwork-tun": (
        ("vpn/routing/LinuxRouteConfigurator.kt", 'run(listOf("start-urnetwork-tun", leaseId), request)'),
    ),
    "start-singbox-tun": (
        ("vpn/routing/LinuxRouteConfigurator.kt", 'run(listOf("start-singbox-tun", leaseId), request)'),
    ),
    "start-tgwss-underlay": (
        ("vpn/linux/LinuxTelegramUnderlayRelay.kt", 'ProcessBuilder(PKEXEC, HELPER, "start-tgwss-underlay", leaseId)'),
    ),
    "stop": (
        ("vpn/routing/LinuxRouteConfigurator.kt", 'run(listOf("stop", leaseId), null)'),
        ("engines/byedpi/LinuxByeDpiProcessLauncher.kt", 'ProcessBuilder(PKEXEC, HELPER, "stop", leaseId)'),
    ),
}


class PolkitPolicyTest(unittest.TestCase):
    def test_helper_operations_have_narrow_authenticated_actions(self):
        root = ET.parse(POLICY_FILE).getroot()
        actions = {action.attrib["id"]: action for action in root.findall("action")}
        helper_source = HELPER_FILE.read_text(encoding="utf-8")
        helper_operation_set = 'operation not in {"start", "start-bydpi", "start-fptn-tun", "start-urnetwork-tun", "start-singbox-tun", "start-tgwss-underlay", "stop"}'

        self.assertEqual(set(HELPER_OPERATIONS), set(actions))
        self.assertIn(helper_operation_set, helper_source)
        self.assertEqual(set(HELPER_OPERATIONS.values()), set(LAUNCHER_CALLS))
        for action_id, operation in HELPER_OPERATIONS.items():
            with self.subTest(operation=operation):
                action = actions[action_id]
                defaults = action.find("defaults")
                annotations = {
                    annotation.attrib["key"]: annotation.text
                    for annotation in action.findall("annotate")
                }
                self.assertEqual("no", defaults.findtext("allow_any"))
                self.assertEqual("no", defaults.findtext("allow_inactive"))
                self.assertEqual("auth_self_keep", defaults.findtext("allow_active"))
                self.assertEqual(HELPER_PATH, annotations["org.freedesktop.policykit.exec.path"])
                self.assertEqual(operation, annotations["org.freedesktop.policykit.exec.argv1"])

    def test_launched_helper_argv1_values_have_matching_policy_actions(self):
        actions = {
            action.findtext("annotate[@key='org.freedesktop.policykit.exec.argv1']"):
                action.attrib["id"]
            for action in ET.parse(POLICY_FILE).getroot().findall("action")
        }
        for operation, callsites in LAUNCHER_CALLS.items():
            with self.subTest(operation=operation):
                self.assertIn(operation, actions)
                for relative_path, invocation in callsites:
                    with self.subTest(source=relative_path):
                        source = (KOTLIN_ROOT / relative_path).read_text(encoding="utf-8")
                        self.assertIn(invocation, source)


if __name__ == "__main__":
    unittest.main()
