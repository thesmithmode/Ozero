import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
HELPER = ROOT / "desktop/windows/tgwss-underlay/main_windows.go"
DESTINATIONS = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/engines/tgwss/TelegramDestination.kt"
RELAY = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/vpn/windows/WindowsTelegramUnderlayRelay.kt"


class WindowsTelegramUnderlaySourceTest(unittest.TestCase):
    def test_helper_allowlist_matches_the_telegram_engine_map(self):
        helper = HELPER.read_text(encoding="utf-8")
        engine = DESTINATIONS.read_text(encoding="utf-8")
        helper_ips = set(re.findall(r'"([0-9.]+)": true', helper))
        engine_ips = set(re.findall(r'"([0-9.]+)" to TelegramDestination', engine))
        self.assertEqual(engine_ips, helper_ips)

    def test_interface_selection_and_tuple_event_precede_tcp_connect(self):
        source = HELPER.read_text(encoding="utf-8")
        dial = source[source.index("func (r *relay) dialTelegram"):source.index("func (r *relay) selectLocalAddress")]
        self.assertLess(dial.index("ControlContext:"), dial.index("dialer.DialContext(ctx, \"tcp4\""))
        control = dial[dial.index("ControlContext:"):dial.index("\n\t}\n\tconnection, err := dialer.DialContext")]
        self.assertLess(control.index("setPhysicalInterface"), control.index("syscall.Bind"))
        self.assertLess(control.index("syscall.Getsockname"), control.index("r.writeLine(event)"))
        self.assertLess(control.index("r.writeLine(event)"), control.index("<-flow.decision"))

    def test_socks_credential_is_written_without_a_token_copy(self):
        source = RELAY.read_text(encoding="utf-8")
        self.assertIn("writeAll(output, token)", source)
        self.assertNotIn("+ token", source)
        self.assertNotIn("val authentication =", source)


if __name__ == "__main__":
    unittest.main()
