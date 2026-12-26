#!/usr/bin/env python3
"""Actual XEmbed fallback acceptance for the installed desktop launcher on a private Xvfb."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import time

from Xlib import X, Xatom, display, error, protocol


def require_private_runner():
    # The owning menu smoke creates both a fresh Xvfb and a fresh application profile.
    # Never claim the system tray selection of an existing desktop session.
    authority = Path(os.environ.get("XAUTHORITY", ""))
    profile = Path(os.environ.get("XDG_CONFIG_HOME", "")).parent
    if (
        os.geteuid() == 0
        or os.environ.get("GITHUB_ACTIONS") != "true"
        or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted"
        or os.environ.get("OZERO_MENU_TEST_XEMBED") != "1"
        or not re.fullmatch(r":[0-9]+(?:\.0)?", os.environ.get("DISPLAY", ""))
        or not authority.is_file()
        or not authority.parent.name.startswith("xvfb-run.")
        or not profile.name.startswith("ozero-menu-")
    ):
        raise RuntimeError("XEmbed acceptance needs the isolated hosted menu smoke")


def xid(window):
    return getattr(window, "id", window)


def window_pid(connection, window):
    value = window.get_full_property(connection.intern_atom("_NET_WM_PID"), Xatom.CARDINAL)
    return int(value.value[0]) if value is not None and len(value.value) == 1 else None


def verify_fallback_environment(connection):
    selection = connection.intern_atom(f"_NET_SYSTEM_TRAY_S{connection.get_default_screen()}")
    if xid(connection.get_selection_owner(selection)) != X.NONE:
        raise RuntimeError("A tray manager was already running on the supposedly private Xvfb")
    # The Mint lane separately exercises native XApp. This lane must actually reach
    # Java's fallback, not silently pass the native implementation instead.
    import gi

    gi.require_version("GLib", "2.0")
    from gi.repository import GLib

    # Prove the GI importer and GLib actually work. A broken importer,
    # dependency or unexpected exception must fail, not masquerade as no XApp.
    GLib.get_monotonic_time()
    repository = gi.Repository.get_default()
    if repository.enumerate_versions("XApp"):
        raise RuntimeError("Native XApp typelib is present; this fixture cannot attest AWT fallback")
    return selection


def send_normal_close(connection, window, pid):
    if window_pid(connection, window) != pid:
        raise RuntimeError("Window is not owned by the exact installed application")
    wm_protocols = connection.intern_atom("WM_PROTOCOLS", only_if_exists=True)
    wm_delete = connection.intern_atom("WM_DELETE_WINDOW", only_if_exists=True)
    if not wm_protocols or not wm_delete or wm_delete not in (window.get_wm_protocols() or []):
        raise RuntimeError("Installed window does not support WM_DELETE_WINDOW")
    window.send_event(
        protocol.event.ClientMessage(
            window=window, client_type=wm_protocols,
            data=(32, [wm_delete, X.CurrentTime, 0, 0, 0]),
        ),
        event_mask=0, propagate=False,
    )
    connection.sync()


def exact_main_window(connection, pid):
    for child in connection.screen().root.query_tree().children:
        try:
            if (
                window_pid(connection, child) == pid
                and child.get_wm_name() == "Ozero VPN"
                and child.get_attributes().map_state == X.IsViewable
            ):
                return child
        except error.BadWindow:
            continue
    return None


def pid_running(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    return True


class XEmbedTray:
    """Minimal test-only tray manager; no WM, drawer, VPN or production component."""

    def __init__(self, connection, selection):
        self.connection = connection
        self.root = connection.screen().root
        screen = connection.screen()
        self.opcode = connection.intern_atom("_NET_SYSTEM_TRAY_OPCODE")
        self.embed = connection.intern_atom("_XEMBED")
        self.panel = self.root.create_window(
            0, 0, 40, 40, 0, screen.root_depth, X.InputOutput, X.CopyFromParent,
            background_pixel=screen.black_pixel,
            event_mask=X.StructureNotifyMask | X.PropertyChangeMask,
        )
        self.socket = self.panel.create_window(
            8, 8, 24, 24, 0, screen.root_depth, X.InputOutput, X.CopyFromParent,
            background_pixel=screen.black_pixel,
            event_mask=X.SubstructureNotifyMask,
        )
        self.panel.change_property(connection.intern_atom("_NET_SYSTEM_TRAY_ORIENTATION"), Xatom.CARDINAL, 32, [0])
        self.panel.change_property(
            connection.intern_atom("_NET_SYSTEM_TRAY_VISUAL"), Xatom.VISUALID, 32, [screen.root_visual],
        )
        # X server timestamps, not local wall time, are required for the MANAGER announcement.
        timestamp_atom = connection.intern_atom("_OZERO_XEMBED_TEST_TIME")
        self.panel.change_property(timestamp_atom, Xatom.CARDINAL, 32, [1])
        connection.sync()
        timestamp = None
        while connection.pending_events():
            event = connection.next_event()
            if event.type == X.PropertyNotify and event.atom == timestamp_atom:
                timestamp = event.time
        if timestamp is None:
            raise RuntimeError("No X server timestamp for tray selection")
        self.panel.set_selection_owner(selection, timestamp)
        connection.sync()
        if xid(connection.get_selection_owner(selection)) != self.panel.id:
            raise RuntimeError("Test tray could not own its selection")
        self.socket.map()
        self.panel.map()
        self.root.send_event(
            protocol.event.ClientMessage(
                window=self.root, client_type=connection.intern_atom("MANAGER"),
                data=(32, [timestamp, selection, self.panel.id, 0, 0]),
            ),
            event_mask=X.StructureNotifyMask, propagate=False,
        )
        connection.sync()
        self.expected_pid = None
        self.icon = None
        self.docks = 0
        self.size = 24

    def begin_round(self, pid):
        if self.icon is not None or self.socket.query_tree().children:
            raise RuntimeError("Previous application still owns an embedded tray icon")
        self.expected_pid = pid
        self.docks = 0

    def pump(self):
        self.connection.sync()
        while self.connection.pending_events():
            event = self.connection.next_event()
            if event.type == X.SelectionClear:
                raise RuntimeError("Test manager unexpectedly lost its selection")
            if event.type == X.DestroyNotify and self.icon is not None and xid(event.window) == self.icon.id:
                self.icon = None
            if (
                event.type != X.ClientMessage
                or event.client_type != self.opcode
                or xid(event.window) != self.panel.id
            ):
                continue
            fmt, data = event.data
            if fmt != 32 or data[1] != 0:  # SYSTEM_TRAY_REQUEST_DOCK
                raise RuntimeError("Unexpected message to the private tray manager")
            if self.docks or self.icon is not None:
                raise RuntimeError("The installed application requested a second tray icon")
            icon = self.connection.create_resource_object("window", int(data[2]))
            if window_pid(self.connection, icon) != self.expected_pid:
                raise RuntimeError("The dock request is not from the exact launched JVM")
            # Dock via the standard XEmbed handshake; Java waits for reparenting.
            icon.change_attributes(event_mask=X.StructureNotifyMask)
            icon.change_save_set(X.SetModeInsert)
            icon.reparent(self.socket, 0, 0)
            icon.configure(width=24, height=24)
            icon.send_event(
                protocol.event.ClientMessage(
                    window=icon, client_type=self.embed,
                    data=(32, [X.CurrentTime, 0, 0, self.socket.id, 0]),  # EMBEDDED_NOTIFY
                ),
                event_mask=0, propagate=False,
            )
            icon.map()
            self.connection.sync()
            self.icon = icon
            self.docks += 1

    def wait_for(self, condition, description, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            self.pump()
            result = condition()
            if result:
                return result
            time.sleep(0.1)
        raise RuntimeError("Timed out waiting for " + description)

    def contrast(self):
        if self.icon is None or self.icon.get_attributes().map_state != X.IsViewable:
            return False
        # Render evidence is the 24px region on this private display, not logo
        # identity. The dock window's JVM identity is asserted separately.
        self.panel.configure(stack_mode=X.Above)
        self.connection.sync()
        size = self.size
        geometry = self.icon.get_geometry()
        if geometry.width != size or geometry.height != size:
            return False
        image = self.root.get_image(8, 8, size, size, X.ZPixmap, 0xffffffff)
        if image is None or image.depth != 24 or len(image.data) != size * size * 4:
            raise RuntimeError("Expected the fixed 24-bit Xvfb image format")
        order = "little" if self.connection.display.info.image_byte_order == X.LSBFirst else "big"
        pixels = [int.from_bytes(image.data[i:i + 4], order) for i in range(0, len(image.data), 4)]
        bright = sum(min((pixel >> 16) & 255, (pixel >> 8) & 255, pixel & 255) > 170 for pixel in pixels)
        dark = sum(max((pixel >> 16) & 255, (pixel >> 8) & 255, pixel & 255) < 70 for pixel in pixels)
        return bright >= 4 and dark >= 8

    def verify_one(self, description):
        self.wait_for(self.contrast, description + " visible non-black XEmbed icon", 15)
        # A second retry interval must not produce another window or dock request.
        deadline = time.monotonic() + 2.5
        while time.monotonic() < deadline:
            self.pump()
            children = self.socket.query_tree().children
            if self.icon is None or self.docks != 1 or [child.id for child in children] != [self.icon.id]:
                raise RuntimeError("Expected exactly one live icon from this JVM")
            time.sleep(0.1)

    def verify_second_size(self):
        if self.icon is None:
            raise RuntimeError("No owned XEmbed icon to resize")
        self.size = 32
        self.panel.configure(width=48, height=48)
        self.socket.configure(width=32, height=32)
        self.icon.configure(width=32, height=32)
        self.connection.sync()
        self.wait_for(self.contrast, "visible 32px XEmbed icon from the same JVM", 15)
        if self.docks != 1 or [child.id for child in self.socket.query_tree().children] != [self.icon.id]:
            raise RuntimeError("XEmbed resize changed the icon owner")
        print("OZERO_AWT_XEMBED_SECOND_SIZE_OK size=32", flush=True)

    def retire(self, window, pid):
        send_normal_close(self.connection, window, pid)
        self.wait_for(
            lambda: not pid_running(pid) and self.icon is None and not self.socket.query_tree().children,
            "normal application exit and removal of its embedded tray icon", 20,
        )


def exercise(window_id, pid, launcher):
    connection = display.Display()
    second = None
    try:
        if Path(f"/proc/{pid}/exe").resolve(strict=True) != launcher:
            raise RuntimeError("First process is not the exact installed launcher")
        first_window = connection.create_resource_object("window", window_id)
        if window_pid(connection, first_window) != pid:
            raise RuntimeError("First window does not belong to the installed launcher")
        selection = verify_fallback_environment(connection)
        # Preflight proved this private display had no tray manager before launch,
        # and Home is now painted while the selection is still unowned. Allow for
        # async fallback initialization, but this fixed delay cannot attest the
        # exact time of the first Java support check. The unit mutation covers that.
        time.sleep(3)
        tray = XEmbedTray(connection, selection)
        tray.begin_round(pid)
        tray.verify_one("manager announced after Home")
        print("OZERO_AWT_XEMBED_MANAGER_AFTER_HOME_OK", flush=True)
        tray.verify_second_size()
        tray.retire(first_window, pid)
        print("OZERO_AWT_XEMBED_FIRST_RETIRE_OK", flush=True)

        # Re-open the same installed executable with the saved isolated UI profile;
        # the manager stays running to expose any stale/double registration.
        tray.size = 24
        tray.panel.configure(width=40, height=40)
        tray.socket.configure(width=24, height=24)
        tray.connection.sync()
        second = subprocess.Popen([str(launcher)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        tray.begin_round(second.pid)
        second_window = tray.wait_for(
            lambda: exact_main_window(connection, second.pid), "reopened Ozero window", 30,
        )
        tray.verify_one("reopened application")
        # The second app is our direct child. Reap it during the wait so PID
        # disappearance here is not blocked by a zombie awaiting its parent.
        send_normal_close(connection, second_window, second.pid)
        tray.wait_for(
            lambda: second.poll() is not None and tray.icon is None and not tray.socket.query_tree().children,
            "reopened app's normal close and tray cleanup", 20,
        )
        if second.returncode != 0:
            raise RuntimeError("Reopened application did not close normally")
        print("OZERO_AWT_XEMBED_REOPEN_AND_RETIRE_OK", flush=True)
    finally:
        if second is not None and second.poll() is None:
            # Failure cleanup only for the direct test child, never a successful result.
            second.terminate()
            try:
                second.wait(timeout=3)
            except subprocess.TimeoutExpired:
                second.kill()
                second.wait()
        connection.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--preflight", action="store_true")
    parser.add_argument("--window", type=int)
    parser.add_argument("--pid", type=int)
    parser.add_argument("--launcher", type=Path)
    args = parser.parse_args()
    require_private_runner()
    if args.preflight:
        connection = display.Display()
        try:
            verify_fallback_environment(connection)
        finally:
            connection.close()
        print("OZERO_AWT_XEMBED_NO_MANAGER_BEFORE_LAUNCH", flush=True)
    else:
        if args.window is None or args.pid is None or args.launcher is None:
            parser.error("Expected the existing menu smoke's exact window, PID and launcher")
        exercise(args.window, args.pid, args.launcher.resolve(strict=True))


if __name__ == "__main__":
    main()
