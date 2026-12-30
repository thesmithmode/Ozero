import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


SPEC = importlib.util.spec_from_file_location(
    "installed_deb_report", Path(__file__).with_name("installed_deb_report.py"))
report = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(report)
SHA = "a" * 40


def steps(names):
    return [{"name": name, "status": "passed"} for name in names]


def local_result():
    scenarios = []
    for name, names in (
        ("sing-box-lifecycle", (*report.LOCAL_STEPS, *report.RESTORE_STEPS)),
        ("ipv4-policy-refusal", report.REFUSAL_STEPS),
        ("sing-box-retry-ipv4", report.RETRY_STEPS),
        ("ipv6-policy-refusal", report.REFUSAL_STEPS),
        ("sing-box-retry-ipv6", report.RETRY_STEPS),
    ):
        scenario = {"name": name, "engine": "sing-box", "status": "passed", "steps": steps(names)}
        if name == "sing-box-lifecycle":
            scenario["iteration"] = 1
        scenarios.append(scenario)
    return {"schemaVersion": 1, "sha": SHA, "mode": "installed-deb",
            "status": "passed", "scenarios": scenarios}


def live_result():
    return {"schemaVersion": 1, "sha": SHA, "scenarios": [
        {"engine": "byedpi", "level": "installed-helper-native", "status": "passed"},
        {"engine": "sing-box", "level": "installed-native-socks", "status": "passed", "cycles": 2},
        {"engine": "gfvpn", "level": "installed-vless-tcp-peer", "status": "passed", "cycles": 2}]}


def handover_result():
    return {"schemaVersion": 1, "sha": SHA, "scenario": "vpn-handover",
            "competitor": "fixture", "status": "passed", "stages": steps(report.HANDOVER_STAGES)}


class InstalledDebReportTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)

    def write(self, name, data):
        (self.directory / name).write_text(json.dumps(data), encoding="utf-8")

    def complete(self):
        self.write("linux-deb-acceptance.json", local_result())
        self.write("live.json", live_result())
        self.write("handover.json", handover_result())

    def aggregate(self):
        return report.aggregate(self.directory, SHA, require_live=True, require_handover=True)

    def test_complete_evidence_is_scoped_and_sanitized(self):
        self.complete()
        live = live_result()
        live["scenarios"][0]["secret"] = "private-token"
        self.write("live.json", live)
        result = self.aggregate()
        self.assertTrue(result["evidenceValid"])
        self.assertEqual(result["engines"]["SINGBOX"]["installation"], "passed")
        self.assertEqual(result["engines"]["SINGBOX"]["localTraffic"], "passed")
        self.assertEqual(result["engines"]["SINGBOX"]["liveTraffic"], "passed")
        self.assertEqual(result["engines"]["BYEDPI"]["liveTraffic"], "passed")
        self.assertEqual(result["engines"]["GFVPN"]["installation"], "passed")
        self.assertEqual(result["engines"]["GFVPN"]["controlledTraffic"], "passed")
        self.assertEqual(result["engines"]["GFVPN"]["liveTraffic"], "not-run")
        self.assertEqual(result["engines"]["AUTO"]["installation"], "not-run")
        self.assertEqual(result["handover"], {"fixture": "passed", "karing": "not-run"})
        self.assertNotIn("private-token", json.dumps(result) + report.markdown(result))

    def test_local_requires_every_scenario_and_every_step(self):
        for index in range(5):
            with self.subTest(missing_scenario=index):
                self.complete()
                local = local_result()
                del local["scenarios"][index]
                self.write("linux-deb-acceptance.json", local)
                self.assertFalse(self.aggregate()["evidenceValid"])
        for index in range(5):
            with self.subTest(missing_step=index):
                self.complete()
                local = local_result()
                local["scenarios"][index]["steps"].pop()
                self.write("linux-deb-acceptance.json", local)
                result = self.aggregate()
                self.assertFalse(result["evidenceValid"])
                self.assertEqual(result["engines"]["SINGBOX"]["localTraffic"], "not-run")

    def test_duplicate_and_unknown_local_scenarios_fail(self):
        for duplicate in (True, False):
            with self.subTest(duplicate=duplicate):
                self.complete()
                local = local_result()
                if duplicate:
                    local["scenarios"].append(local["scenarios"][0])
                else:
                    local["scenarios"][0]["name"] = "private-token"
                self.write("linux-deb-acceptance.json", local)
                result = self.aggregate()
                self.assertFalse(result["evidenceValid"])
                self.assertNotIn("private-token", json.dumps(result))

    def test_local_iterations_are_contiguous_and_invalid_live_evidence_publishes_no_rows(self):
        local = local_result()
        local["scenarios"].insert(0, dict(local["scenarios"][0], iteration=2))
        filename = "linux-deb-acceptance.json"
        self.write(filename, local)
        result = report.aggregate(self.directory, SHA)
        self.assertTrue(result["evidenceValid"])
        self.assertEqual(result["localAcceptance"], "passed")

        local["scenarios"][0]["iteration"] = 3
        self.write(filename, local)
        result = report.aggregate(self.directory, SHA)
        self.assertFalse(result["evidenceValid"])
        self.assertEqual(result["localAcceptance"], "invalid")

        local["status"] = "failed"
        self.write(filename, local)
        live = live_result()
        live["scenarios"][2]["cycles"] = 1
        self.write("live.json", live)
        self.write("handover.json", handover_result())
        result = report.aggregate(self.directory, SHA)
        self.assertFalse(result["evidenceValid"])
        self.assertEqual(result["localAcceptance"], "failed")
        self.assertEqual(result["engines"]["BYEDPI"]["liveTraffic"], "not-run")
        self.assertEqual(result["engines"]["SINGBOX"]["liveTraffic"], "not-run")
        self.assertEqual(result["handover"]["fixture"], "passed")

    def test_live_requires_correct_engine_level_status_and_unique_scenario(self):
        for change in ({"engine": "sing-box"}, {"level": "offline"},
                       {"status": "not-run"}, {"status": "no-profile"}, {"status": "failed"}):
            with self.subTest(change=change):
                self.complete()
                live = live_result()
                live["scenarios"][0].update(change)
                self.write("live.json", live)
                self.assertFalse(self.aggregate()["evidenceValid"])
        live = live_result()
        live["scenarios"].append(live["scenarios"][0])
        self.write("live.json", live)
        self.assertFalse(self.aggregate()["evidenceValid"])

    def test_live_requires_two_completed_singbox_cycles_and_keeps_independent_status(self):
        for cycles in (None, True, 0, 1, 3):
            with self.subTest(cycles=cycles):
                self.complete()
                live = live_result()
                live["scenarios"][1]["cycles"] = cycles
                self.write("live.json", live)
                self.assertFalse(self.aggregate()["evidenceValid"])
        self.complete()
        live = live_result()
        live["scenarios"][0]["status"] = "failed"
        self.write("live.json", live)
        result = self.aggregate()
        self.assertFalse(result["evidenceValid"])
        self.assertEqual(result["engines"]["BYEDPI"]["liveTraffic"], "failed")
        self.assertEqual(result["engines"]["SINGBOX"]["liveTraffic"], "passed")

    def test_gfvpn_requires_controlled_peer_and_two_completed_cycles(self):
        for change in ({"level": "installed-native-socks"}, {"cycles": 1}, {"cycles": True},
                       {"engine": "sing-box"}, {"status": "not-run"}):
            with self.subTest(change=change):
                self.complete()
                live = live_result()
                live["scenarios"][2].update(change)
                self.write("live.json", live)
                self.assertFalse(self.aggregate()["evidenceValid"])
        self.complete()
        live = live_result()
        live["scenarios"][2]["status"] = "failed"
        live["scenarios"][2]["cycles"] = 0
        self.write("live.json", live)
        result = self.aggregate()
        self.assertFalse(result["evidenceValid"])
        self.assertEqual(result["engines"]["GFVPN"]["controlledTraffic"], "failed")
        self.assertEqual(result["engines"]["GFVPN"]["liveTraffic"], "not-run")
        self.assertEqual(result["engines"]["GFVPN"]["installation"], "not-run")

    def test_handover_requires_all_stages_and_distinguishes_fixture(self):
        for status in ("unsupported", "failed", "not-run"):
            with self.subTest(status=status):
                self.complete()
                handover = handover_result()
                handover["status"] = status
                self.write("handover.json", handover)
                self.assertFalse(self.aggregate()["evidenceValid"])
        self.complete()
        handover = handover_result()
        handover["stages"].pop()
        self.write("handover.json", handover)
        self.assertFalse(self.aggregate()["evidenceValid"])
        handover = handover_result()
        handover["stages"][1] = handover["stages"][0]
        self.write("handover.json", handover)
        self.assertFalse(self.aggregate()["evidenceValid"])

    def test_missing_wrong_sha_and_duplicate_json_keys_fail(self):
        self.assertFalse(self.aggregate()["evidenceValid"])
        for filename in ("linux-deb-acceptance.json", "live.json", "handover.json"):
            with self.subTest(filename=filename):
                self.complete()
                path = self.directory / filename
                data = json.loads(path.read_text(encoding="utf-8"))
                data["sha"] = "b" * 40
                self.write(filename, data)
                self.assertFalse(self.aggregate()["evidenceValid"])
        self.complete()
        path = self.directory / "live.json"
        path.write_text('{"schemaVersion":1,"schemaVersion":1}', encoding="utf-8")
        self.assertFalse(self.aggregate()["evidenceValid"])


if __name__ == "__main__":
    unittest.main()
