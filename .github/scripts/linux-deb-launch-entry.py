"""Exercise the reviewed menu entry and close only its attested test window."""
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

    flags = GLib.SpawnFlags.SEARCH_PATH | GLib.SpawnFlags.DO_NOT_REAP_CHILD
    if not app.launch_uris_as_manager([], None, flags, None, None, spawned, None):
        raise RuntimeError("GIO did not launch the installed desktop entry")
    if len(children) != 1 or children[0] <= 1:
        raise RuntimeError("GIO did not identify exactly one new application process")
    receipt.write_text(str(children[0]) + "\n", encoding="ascii")
    # Keep this direct child. Observing its exit status does not require /proc, ptrace,
    # sending a process signal or crossing an AppArmor policy boundary.
    pid, status = os.waitpid(children[0], 0)
    if pid != children[0] or not os.WIFEXITED(status) or os.WEXITSTATUS(status) != 0:
        raise RuntimeError("The installed application did not close normally")


def close_window(window_id, expected_pid):
    # The Mint harness uses a private Xvfb with no window manager; send the actual
    # WM_DELETE_WINDOW protocol, not XDestroyWindow or SIGTERM.
    from Xlib import X, Xatom, display, protocol

    if not Path("/run/.containerenv").is_file() or os.environ.get("DISPLAY") != ":91":
        raise ValueError("The close operation requires the isolated Mint display")
    connection = display.Display()
    try:
        window = connection.create_resource_object("window", window_id)
        pid_atom = connection.intern_atom("_NET_WM_PID", only_if_exists=True)
        wm_protocols = connection.intern_atom("WM_PROTOCOLS", only_if_exists=True)
        wm_delete = connection.intern_atom("WM_DELETE_WINDOW", only_if_exists=True)
        identity = window.get_full_property(pid_atom, Xatom.CARDINAL)
        if identity is None or len(identity.value) != 1 or int(identity.value[0]) != expected_pid:
            raise ValueError("The window no longer belongs to the launched application")
        if not wm_protocols or not wm_delete or wm_delete not in (window.get_wm_protocols() or []):
            raise ValueError("The installed window does not support a normal close request")
        message = protocol.event.ClientMessage(
            window=window,
            client_type=wm_protocols,
            data=(32, [wm_delete, X.CurrentTime, 0, 0, 0]),
        )
        window.send_event(message, event_mask=0, propagate=False)
        connection.sync()
    finally:
        connection.close()


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--close":
        close_window(int(sys.argv[2]), int(sys.argv[3]))
    elif len(sys.argv) == 4:
        launch(Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]))
    else:
        raise SystemExit("Expected a desktop entry, executable and PID receipt, or --close WINDOW PID")
