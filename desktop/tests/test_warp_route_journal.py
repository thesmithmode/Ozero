import importlib.machinery
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class WarpRouteJournalTest(unittest.TestCase):
    def test_each_operation_is_persisted_before_it_is_applied(self):
        operations = [{"kind": "first"}, {"kind": "second"}]
        state = {"applied": []}
        events = []

        def persist(current):
            events.append(("persist", list(current["applied"])))

        def apply(operation, plan):
            events.append(("apply", operation))

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper, "planned_route_operations", return_value=operations), \
             mock.patch.object(helper, "write_state", side_effect=persist), \
             mock.patch.object(helper, "add_route_operation", side_effect=apply):
            helper.apply_warp_routes(state, {})

        self.assertEqual(events, [
            ("persist", operations[:1]),
            ("apply", operations[0]),
            ("persist", operations),
            ("apply", operations[1]),
        ])

    def test_failed_operation_remains_in_the_journal_for_cleanup(self):
        operation = {"kind": "route"}
        state = {"applied": []}
        persisted = []

        def persist(current):
            persisted.append(list(current["applied"]))

        with mock.patch.object(helper, "STOP_REQUESTED", False), \
             mock.patch.object(helper, "planned_route_operations", return_value=[operation]), \
             mock.patch.object(helper, "write_state", side_effect=persist), \
             mock.patch.object(helper, "add_route_operation", side_effect=helper.HelperError("failed")):
            with self.assertRaises(helper.HelperError):
                helper.apply_warp_routes(state, {})

        self.assertEqual(persisted, [[operation]])
        self.assertEqual(state["applied"], [operation])


if __name__ == "__main__":
    unittest.main()
