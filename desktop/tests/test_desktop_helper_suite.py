import unittest
from pathlib import Path

from desktop.scripts.run_desktop_helper_tests import WINDOWS_CONTRACT_MODULE, split_windows_contract


ROOT = Path(__file__).resolve().parents[2]


class DesktopHelperSuiteTest(unittest.TestCase):
    def test_only_the_separately_gated_module_is_excluded(self):
        def case(module):
            return type("SampleTest", (unittest.TestCase,), {"__module__": module, "runTest": lambda self: None})()

        contract = case(WINDOWS_CONTRACT_MODULE)
        routing = case("test_singbox_routing_smoke_contract")
        cache = case("test_fptn_source_cache")
        suite = unittest.TestSuite([contract, unittest.TestSuite([routing, cache])])
        included, excluded = split_windows_contract(suite)
        self.assertEqual(1, excluded)
        self.assertEqual([routing, cache], list(included))

    def test_missing_contract_or_other_tests_fails_closed(self):
        with self.assertRaises(ValueError):
            split_windows_contract(unittest.TestSuite())
        with self.assertRaises(ValueError):
            split_windows_contract(unittest.TestSuite([self]))

    def test_separate_contract_gate_requires_powershell_and_executes_the_excluded_module(self):
        workflow = (ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        helper = workflow.split("  desktop-linux-helper-tests:\n", 1)[1].split("\n  linux-route-preflight:", 1)[0]
        contract = workflow.split("  windows-service-package-contract:\n", 1)[1].split("\n  windows-package:", 1)[0]
        self.assertIn("-m coverage run --branch", helper)
        self.assertIn("desktop/scripts/run_desktop_helper_tests.py", helper)
        self.assertIn("command -v pwsh", contract)
        self.assertIn("python -m unittest desktop.tests.test_windows_network_service_contract -v", contract)
        self.assertNotIn("-m unittest discover -s desktop/tests -p 'test_singbox_routing_smoke_contract.py'", workflow)
        self.assertNotIn("-m unittest discover -s desktop/tests -p 'test_fptn_source_cache.py'", workflow)
