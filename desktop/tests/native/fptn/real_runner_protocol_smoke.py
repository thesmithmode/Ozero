"""Check the staged runner's stdout protocol before any tunnel can start."""

import json
from pathlib import Path
import subprocess
import sys


def main() -> None:
    runner = Path(sys.argv[1]).resolve(strict=True)
    expected = {"event": "ERROR", "code": 1, "message": "FPTN start request is invalid"}
    for request in (b"{}\n", b"{\n", b'{"version":2}\n'):
        result = subprocess.run(
            [str(runner)], input=request, capture_output=True, timeout=15, check=False
        )
        if result.returncode != 1:
            raise RuntimeError(f"FPTN runner returned {result.returncode} for invalid input")
        lines = result.stdout.splitlines()
        if len(lines) != 1:
            raise RuntimeError(f"FPTN runner emitted {len(lines)} stdout lines for invalid input")
        try:
            event = json.loads(lines[0])
        except (ValueError, UnicodeError) as error:
            raise RuntimeError("FPTN runner stdout is not a JSON event") from error
        if event != expected:
            raise RuntimeError("FPTN runner returned an unexpected invalid-input event")


if __name__ == "__main__":
    main()
