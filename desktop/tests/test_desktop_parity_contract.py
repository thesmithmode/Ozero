from pathlib import Path
import unittest


DESKTOP = Path(__file__).resolve().parents[1] / "src/main/kotlin/ru/ozero/desktop"


class DesktopParityContractTest(unittest.TestCase):
    def test_russian_desktop_does_not_offer_a_language_destination(self):
        main = (DESKTOP / "Main.kt").read_text()
        self.assertNotIn('Language("Язык")', main)
        self.assertNotIn("SettingsDestination.Language", main)

    def test_fptn_packet_runtime_is_not_advertised_by_the_token_parser(self):
        parser = (DESKTOP / "engines/fptn/FptnDesktopTokenParser.kt").read_text()
        connection = (DESKTOP / "engines/fptn/FptnDesktopConnection.kt").read_text()
        self.assertNotIn("TOKEN_PARSE_ONLY", parser)
        self.assertNotIn("hostPacketRuntimeAvailable", parser)
        self.assertIn("fun connectAsync(", connection)
