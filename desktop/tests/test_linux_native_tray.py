import base64
import importlib.util
from pathlib import Path
import unittest

SOURCE = Path(__file__).resolve().parents[1] / "linux/ozero-tray.py"
SPEC = importlib.util.spec_from_file_location("ozero_tray_test_source", SOURCE)
TRAY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(TRAY)


def line(action, enabled, labels):
    fields = [base64.b64encode(label.encode()).decode() for label in labels]
    return "\t".join([action, enabled, *fields]).encode("ascii")


class LinuxNativeTrayTest(unittest.TestCase):
    def test_localized_labels_and_disabled_actions(self):
        labels = ["Показать", "取消", "Quit\tLabel", "Ozero VPN · attente"]
        for action in TRAY.POWER_ACTIONS:
            with self.subTest(action=action):
                self.assertEqual(
                    (action, action not in {"BUSY", "UNAVAILABLE"}, labels),
                    TRAY.parse_update(line(action, "1", labels)),
                )
                self.assertEqual((action, False, labels), TRAY.parse_update(line(action, "0", labels)))

    def test_invalid_events_cannot_become_menu_actions(self):
        for payload in (b"RUN\t1", b"START\t2", b"START\t1\t%%%%\tYQ==\tYQ==\tYQ==",
                        b"START\t1\t/w==\tYQ==\tYQ==\tYQ==", b"START"):
            with self.subTest(payload=payload), self.assertRaises(ValueError):
                TRAY.parse_update(payload)


if __name__ == "__main__":
    unittest.main()
