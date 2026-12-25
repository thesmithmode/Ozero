"""Exercise the reviewed menu entry and close only its attested test window."""
import os
import sys
from pathlib import Path

from gi.repository import Gio, GLib


def launch(entry, expected, receipt):
    app = Gio.DesktopAppInfo.new_from_filename(os.fspath(entry))
    if app is None or Path(app.get_executable()).resolve(strict=True) != Path(expected).resolve(strict=True):
        raise ValueError("The desktop entry does not launch the installed executable")
    pinned = Gio.DesktopAppInfo.new("ozero-Ozero.desktop")
    if pinned is None or Path(pinned.get_filename()).resolve(strict=True) != entry.resolve(strict=True):
        raise ValueError("The pinned desktop ID does not resolve to the installed launcher")
    if pinned.get_startup_wm_class() != "ru-ozero-desktop-MainKt":
        raise ValueError("Installed launcher ID and window identity do not match")
    if not isinstance(app.get_icon(), Gio.ThemedIcon) or "ozero-Ozero" not in app.get_icon().get_names():
        raise ValueError("Missing themed Ozero launcher icon")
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


def contrasting_icon(pixels, *, alpha=False):
    bright = 0
    dark = 0
    for pixel in pixels:
        if alpha and pixel >> 24 < 128:
            continue
        rgb = ((pixel >> 16) & 255, (pixel >> 8) & 255, pixel & 255)
        bright += min(rgb) > 170
        dark += max(rgb) < 70
    return bright >= 4 and dark >= 8


def check_net_wm_icon(data):
    offset = 0
    visible = False
    while offset + 2 <= len(data):
        width, height = data[offset:offset + 2]
        assert 0 < width <= 1024 and 0 < height <= 1024
        end = offset + 2 + width * height
        assert end <= len(data)
        visible |= width >= 24 and height >= 24 and contrasting_icon(data[offset + 2:end], alpha=True)
        offset = end
    return offset == len(data) and visible


def check_icccm_icon(connection, window):
    # No real window manager is started in this private Xvfb. OpenJDK uses
    # XIconWindow + WM_HINTS, and defaults to a 16x16 pixmap in that case.
    from Xlib import X, Xatom, Xutil

    root = connection.screen().root
    ewmh_anchor = root.get_full_property(connection.intern_atom("_NET_SUPPORTING_WM_CHECK"), Xatom.WINDOW)
    assert not ewmh_anchor or not any(ewmh_anchor.value), "EWMH WM present but window has no _NET_WM_ICON"
    hints = window.get_wm_hints()
    assert hints and hints["flags"] & Xutil.IconPixmapHint, "Missing actual WM_HINTS icon pixmap"
    raw_pixmap = hints["icon_pixmap"]
    pixmap_id = getattr(raw_pixmap, "id", raw_pixmap)
    assert pixmap_id, "Empty WM_HINTS icon pixmap"
    pixmap = connection.create_resource_object("pixmap", pixmap_id)
    geometry = pixmap.get_geometry()
    assert 16 <= geometry.width <= 1024 and 16 <= geometry.height <= 1024
    assert geometry.depth == 24, "Unexpected depth on the fixed 24-bit Xvfb"
    pixmap_format = next(p for p in connection.display.info.pixmap_formats if p.depth == geometry.depth)
    assert pixmap_format.bits_per_pixel == 32 and pixmap_format.scanline_pad == 32
    image = pixmap.get_image(0, 0, geometry.width, geometry.height, X.ZPixmap, 0xffffffff)
    assert image and len(image.data) == geometry.width * geometry.height * 4
    order = "little" if connection.display.info.image_byte_order == X.LSBFirst else "big"
    pixels = (int.from_bytes(image.data[i:i + 4], order) for i in range(0, len(image.data), 4))
    return contrasting_icon(pixels)


def verify_window_icon(window_id, expected_pid):
    from Xlib import Xatom, display

    if not Path("/run/.containerenv").is_file() or os.environ.get("DISPLAY") != ":91":
        raise ValueError("The icon check requires the isolated Mint display")
    connection = display.Display()
    try:
        window = connection.create_resource_object("window", window_id)
        identity = window.get_full_property(connection.intern_atom("_NET_WM_PID"), Xatom.CARDINAL)
        assert identity and list(identity.value) == [expected_pid], "Unexpected window owner"
        classes = window.get_wm_class()
        assert classes and "ru-ozero-desktop-MainKt" in classes, classes
        icon = window.get_full_property(connection.intern_atom("_NET_WM_ICON"), Xatom.CARDINAL)
        if icon is not None:
            assert icon.format == 32 and check_net_wm_icon(icon.value), "Window EWMH icon missing or black"
            backend = "EWMH"
        else:
            assert check_icccm_icon(connection, window), "Window ICCCM icon missing or black"
            backend = "ICCCM"
        print("OZERO_MINT_WINDOW_ICON_OK backend=" + backend, flush=True)
    finally:
        connection.close()


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--icon":
        verify_window_icon(int(sys.argv[2]), int(sys.argv[3]))
    elif len(sys.argv) == 4 and sys.argv[1] == "--close":
        close_window(int(sys.argv[2]), int(sys.argv[3]))
    elif len(sys.argv) == 4:
        launch(Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]))
    else:
        raise SystemExit("Expected a desktop entry, executable and PID receipt, or --close/--icon WINDOW PID")
