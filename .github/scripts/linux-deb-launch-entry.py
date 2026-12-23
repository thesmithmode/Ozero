"""Launch a reviewed .desktop file via GIO and record its actual, newly spawned PID."""
import os
import sys
from pathlib import Path

from gi.repository import Gio, GLib


def launch(entry, expected, receipt):
    app = Gio.DesktopAppInfo.new_from_filename(os.fspath(entry))
    if app is None or Path(app.get_executable()).resolve(strict=True) != Path(expected).resolve(strict=True):
        raise ValueError("The desktop entry does not launch the installed executable")
    if app.get_boolean("DBusActivatable") or app.get_boolean("Terminal"):
        raise ValueError("A delegated launcher cannot attest the app process")
    children = []

    def spawned(_app, pid, _data):
        children.append(int(pid))

    if not app.launch_uris_as_manager([], None, GLib.SpawnFlags.SEARCH_PATH, None, None, spawned, None):
        raise RuntimeError("GIO did not launch the installed desktop entry")
    if len(children) != 1 or children[0] <= 1:
        raise RuntimeError("GIO did not identify exactly one new application process")
    receipt.write_text(str(children[0]) + "\n", encoding="ascii")


if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit("Expected desktop entry, executable and private PID receipt")
    launch(Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]))
