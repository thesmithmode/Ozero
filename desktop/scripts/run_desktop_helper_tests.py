"""Run discovered Desktop Python tests except the separately gated Windows contract."""

import sys
import unittest
from pathlib import Path


WINDOWS_CONTRACT_MODULE = "test_windows_network_service_contract"


def split_windows_contract(suite):
    included = unittest.TestSuite()
    excluded = 0

    def visit(test):
        nonlocal excluded
        if isinstance(test, unittest.TestSuite):
            for child in test:
                visit(child)
        elif type(test).__module__ == WINDOWS_CONTRACT_MODULE:
            excluded += 1
        else:
            included.addTest(test)

    visit(suite)
    if not excluded or not included.countTestCases():
        raise ValueError("Desktop discovery must include both the Windows contract and other tests")
    return included, excluded


def main():
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
    suite = unittest.defaultTestLoader.discover("desktop/tests", pattern="test_*.py")
    try:
        included, excluded = split_windows_contract(suite)
    except ValueError as failure:
        print(failure, file=sys.stderr)
        return 1
    print(f"Windows service contract: {excluded} tests assigned to its separate gate", flush=True)
    return 0 if unittest.TextTestRunner().run(included).wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
