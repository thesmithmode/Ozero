import importlib.util
from pathlib import Path
import tempfile
import unittest


DESKTOP = Path(__file__).resolve().parents[1]
ASSEMBLER_PATH = DESKTOP / "scripts" / "assemble-linux-net-helper.py"
HELPER_PATH = DESKTOP / "linux" / "ozero-net-helper"
SPEC = importlib.util.spec_from_file_location("assemble_linux_net_helper", ASSEMBLER_PATH)
ASSEMBLER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ASSEMBLER)


class HelperAssemblyTest(unittest.TestCase):
    def test_route_removal_is_defined_once_before_route_start(self):
        sources = DESKTOP / "linux" / "helper-src"
        route = (sources / "core-route-plan.template").read_bytes()
        tunnel = (sources / "core-tun-routes-and-dns.template").read_bytes()
        definition = b"def remove_route_operation("
        self.assertEqual(0, route.count(definition))
        self.assertEqual(1, tunnel.count(definition))
        self.assertLess(tunnel.index(definition), tunnel.index(b"def start_routes("))

    def test_build_time_sources_reproduce_the_single_installed_helper_exactly(self):
        assembled = ASSEMBLER.assemble()
        installed_payload = HELPER_PATH.read_bytes()

        self.assertEqual(installed_payload, assembled)
        self.assertNotIn(b"@@OZERO_HELPER_", assembled)
        self.assertIn(b'HELPER_PATH = "/usr/libexec/ozero/ozero-net-helper"', assembled)
        self.assertNotIn(b"from lease_state import", assembled)
        self.assertNotIn(b"from protocol import", assembled)

    def test_root_helper_sources_stay_in_reviewable_slices(self):
        sources = DESKTOP / "linux" / "helper-src"
        for name in (ASSEMBLER.CORE_NAME, *ASSEMBLER.CORE_PARTS, *ASSEMBLER.PYTHON_MODULES):
            with self.subTest(source=name):
                line_count = len((sources / name).read_bytes().splitlines())
                self.assertLessEqual(line_count, 800)
        for name in ASSEMBLER.CORE_PARTS:
            with self.subTest(part=name):
                self.assertGreaterEqual(len((sources / name).read_bytes().splitlines()), 300)

    def test_each_core_part_is_inserted_exactly_once_in_order(self):
        core = (DESKTOP / "linux" / "helper-src" / ASSEMBLER.CORE_NAME).read_bytes()
        positions = [core.index(ASSEMBLER.marker(name)) for name in ASSEMBLER.CORE_PARTS]
        self.assertEqual(sorted(positions), positions)
        for name in ASSEMBLER.CORE_PARTS:
            self.assertEqual(1, core.count(ASSEMBLER.marker(name)))

    def test_output_is_a_standalone_assembler_mode(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            output = Path(temporary_directory) / "ozero-net-helper"
            self.assertEqual(0, ASSEMBLER.main(["--output", str(output)]))
            self.assertEqual(ASSEMBLER.assemble(), output.read_bytes())
            self.assertEqual(0o755, output.stat().st_mode & 0o777)


if __name__ == "__main__":
    unittest.main()
