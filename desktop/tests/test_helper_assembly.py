import importlib.util
from pathlib import Path
import unittest


DESKTOP = Path(__file__).resolve().parents[1]
ASSEMBLER_PATH = DESKTOP / "scripts" / "assemble-linux-net-helper.py"
HELPER_PATH = DESKTOP / "linux" / "ozero-net-helper"
SPEC = importlib.util.spec_from_file_location("assemble_linux_net_helper", ASSEMBLER_PATH)
ASSEMBLER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ASSEMBLER)


class HelperAssemblyTest(unittest.TestCase):
    def test_build_time_sources_reproduce_the_single_installed_helper_exactly(self):
        assembled = ASSEMBLER.assemble()
        installed_payload = HELPER_PATH.read_bytes()

        self.assertEqual(installed_payload, assembled)
        self.assertNotIn(b"@@OZERO_HELPER_", assembled)
        self.assertIn(b'HELPER_PATH = "/usr/libexec/ozero/ozero-net-helper"', assembled)
        self.assertNotIn(b"from lease_state import", assembled)
        self.assertNotIn(b"from protocol import", assembled)


if __name__ == "__main__":
    unittest.main()
