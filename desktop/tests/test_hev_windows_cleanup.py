import importlib.machinery
import importlib.util
from pathlib import Path
import subprocess
import unittest
from unittest import mock


SMOKE_PATH = Path(__file__).with_name("smoke_linux_tunnel_traffic.py")
LOADER = importlib.machinery.SourceFileLoader("hev_traffic_smoke", str(SMOKE_PATH))
SPEC = importlib.util.spec_from_loader(LOADER.name, LOADER)
SMOKE = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(SMOKE)


class HevWindowsCleanupTest(unittest.TestCase):
    def test_device_lookup_returns_one_pnp_instance_id(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=0,
            stdout="SMOKE_INSTANCE|ROOT\\NET\\0001\n",
            stderr="",
        )

        with mock.patch.object(SMOKE, "run", return_value=result) as run:
            instance_id = SMOKE.windows_adapter_instance_id()

        self.assertEqual(instance_id, "ROOT\\NET\\0001")
        self.assertEqual(run.call_count, 1)
        self.assertIn("SMOKE_INSTANCE|", run.call_args.args[0][-1])

    def test_device_lookup_failure_reports_powershell_exit_code_when_output_is_empty(self):
        result = subprocess.CompletedProcess(args=[], returncode=1, stdout="", stderr="")

        with mock.patch.object(SMOKE, "run", return_value=result):
            with self.assertRaisesRegex(RuntimeError, r"PowerShell device lookup failed \(exit 1\)"):
                SMOKE.windows_adapter_instance_id()

    def test_multiple_instance_ids_are_rejected(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=0,
            stdout="SMOKE_INSTANCE|ROOT\\NET\\0001\nSMOKE_INSTANCE|ROOT\\NET\\0002\n",
            stderr="",
        )

        with mock.patch.object(SMOKE, "run", return_value=result):
            with self.assertRaisesRegex(RuntimeError, "did not return exactly one PnP device"):
                SMOKE.windows_adapter_instance_id()

    def test_removal_error_is_accepted_only_when_adapter_is_confirmed_absent(self):
        removal = subprocess.CompletedProcess(args=[], returncode=5, stdout="", stderr="")
        absent = subprocess.CompletedProcess(args=[], returncode=0, stdout="SMOKE_ADAPTER_ABSENT\n", stderr="")
        device_absent = subprocess.CompletedProcess(
            args=[], returncode=0, stdout="SMOKE_DEVICE_ABSENT\n", stderr=""
        )

        with mock.patch.object(SMOKE, "run", side_effect=[removal, absent, device_absent]):
            SMOKE.remove_windows_adapter("ROOT\\NET\\0001")

    def test_removal_error_fails_if_adapter_remains_and_redacts_instance_id(self):
        removal = subprocess.CompletedProcess(args=[], returncode=5, stdout="", stderr="")
        present = subprocess.CompletedProcess(args=[], returncode=0, stdout="SMOKE_ADAPTER_PRESENT\n", stderr="")

        with mock.patch.object(SMOKE, "run", side_effect=[removal, present, present]):
            with mock.patch.object(SMOKE.time, "monotonic", side_effect=[0, 0, 21]):
                with mock.patch.object(SMOKE.time, "sleep"):
                    with self.assertRaises(RuntimeError) as failure:
                        SMOKE.remove_windows_adapter("ROOT\\NET\\0001")

        self.assertIn("PnP removal exit 5", str(failure.exception))
        self.assertIn("adapter remains", str(failure.exception))
        self.assertNotIn("ROOT\\NET\\0001", str(failure.exception))

    def test_removal_fails_if_adapter_is_absent_but_pnp_device_remains(self):
        removal = subprocess.CompletedProcess(args=[], returncode=0, stdout="", stderr="")
        absent = subprocess.CompletedProcess(args=[], returncode=0, stdout="SMOKE_ADAPTER_ABSENT\n", stderr="")
        present = subprocess.CompletedProcess(args=[], returncode=0, stdout="SMOKE_DEVICE_PRESENT\n", stderr="")

        with mock.patch.object(SMOKE, "run", side_effect=[removal, absent, present]):
            with mock.patch.object(SMOKE.time, "monotonic", side_effect=[0, 0, 21]):
                with mock.patch.object(SMOKE.time, "sleep"):
                    with self.assertRaisesRegex(RuntimeError, "adapter remains"):
                        SMOKE.remove_windows_adapter("ROOT\\NET\\0001")


if __name__ == "__main__":
    unittest.main()
