"""Keep only JVM states and stack frames from slow Gradle test workers."""

import os
from pathlib import Path
import re
import subprocess
import sys


WORKER = re.compile(r"^(\d+) (?:[\w.]+\.)?GradleWorkerMain\b.*\bGradle Test Executor\b")
STATE = re.compile(r"^\s*java\.lang\.Thread\.State: ([A-Z_]+)\b")
FRAME = re.compile(r"^\s*at ([\w.$@/<>+-]+\((?:[\w.$-]+(?::\d+)?|Native Method|Unknown Source)\))$")


def safe_stack(output):
    for line in output.splitlines():
        if match := STATE.match(line):
            yield f"\nThread state: {match[1]}"
        elif match := FRAME.match(line):
            yield f"    at {match[1]}"


def jcmd(*args):
    binary = Path(os.environ["JAVA_HOME"]) / "bin" / ("jcmd.exe" if os.name == "nt" else "jcmd")
    return subprocess.run(
        [binary, *args], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        text=True, errors="replace", timeout=10, check=True,
    ).stdout


def capture(path, children):
    with path.open("w", encoding="utf-8") as report:
        try:
            workers = [
                m[1] for line in jcmd("-l").splitlines()
                if (m := WORKER.match(line)) and m[1] in children
            ]
            if not workers:
                print("No active Gradle test worker found", file=report)
            for pid in workers:
                print("Gradle test worker", pid, file=report)
                for frame in safe_stack(jcmd(pid, "Thread.print")):
                    print(frame, file=report)
        except (OSError, KeyError, subprocess.SubprocessError) as failure:
            print("Thread dump unavailable:", type(failure).__name__, file=report)


if __name__ == "__main__":
    capture(Path(sys.argv[1]), set(sys.argv[2:]))
