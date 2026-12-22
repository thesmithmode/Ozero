import unittest

from desktop.tests.smoke_linux_deb_live import ready_pid


class LiveReadyContractTest(unittest.TestCase):
    def test_requires_matching_helper_pid(self):
        self.assertEqual(123, ready_pid({"ok": True, "result": {"ready": "READY 123", "pid": 123}}))

    def test_rejects_incomplete_or_mismatched_results(self):
        for result in (
            {"ok": False},
            {"ok": True, "result": {"ready": "READY", "pid": 123}},
            {"ok": True, "result": {"ready": "READY 124", "pid": 123}},
            {"ok": True, "result": {"ready": "READY 1", "pid": 1}},
            {"ok": True, "result": {"ready": "READY True", "pid": True}},
        ):
            with self.subTest(result=result), self.assertRaises(RuntimeError):
                ready_pid(result)


if __name__ == "__main__":
    unittest.main()
