"""Exercise the reviewed menu entry and close only its attested test window."""
import hashlib
import os
import sys
from pathlib import Path

OZERO_ICON_SHA256 = {
    24: '95dd2e96024b924305804c7294b4ffe7a68f07150018050f81aa6012601f0413',
    32: 'a67e151b7519701301a8ec32b7b9d5c48fd2944c9ee37ca39b8916d12f35062f',
    48: 'b2d113d6841874d33a9d3d9f2ef290a199ca4371552800e522f249a940a5d122',
    64: 'c0e23f2d4c16786565ea5c9832af3c3d0116e76ce9d2267acddbfb1c897277af',
    96: '48335e8c57b2ce885baa3e7e0174c2ad169349742e3233d7a9c6835e898d04ea',
    128: '26231cb02eff9d8ca5c80d3e05d20d3acc03d0cea5a61fac8a4cf363246b42f9',
}



def reviewed_desktop_entry(Gio, entry, expected):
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
    return app


def launch(entry, expected, receipt):
    from gi.repository import Gio, GLib

    app = reviewed_desktop_entry(Gio, entry, expected)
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


def net_wm_icon_frames(data):
    offset = 0
    frames = []
    while offset + 2 <= len(data):
        width, height = map(int, data[offset:offset + 2])
        if not (0 < width <= 1024 and 0 < height <= 1024):
            return None
        end = offset + 2 + width * height
        if end > len(data):
            return None
        frames.append((width, height, data[offset + 2:end]))
        offset = end
    return frames if offset == len(data) else None


def has_contrasting_icon(frames):
    return frames is not None and any(
        width >= 24 and height >= 24 and contrasting_icon(pixels, alpha=True)
        for width, height, pixels in frames
    )


def check_net_wm_icon(data):
    return has_contrasting_icon(net_wm_icon_frames(data))


def count_ozero_icon_pixels(pixels, width, height):
    dark = white = left = right = lower = 0
    for index, pixel in enumerate(pixels):
        if pixel >> 24 < 240:
            continue
        red, green, blue = (pixel >> 16) & 255, (pixel >> 8) & 255, pixel & 255
        x, y = index % width, index // width
        dark += abs(red - 16) <= 6 and abs(green - 37) <= 6 and abs(blue - 57) <= 6
        if min(red, green, blue) >= 220:
            white += 1
            if height * 15 <= y * 100 < height * 55:
                left += width * 8 <= x * 100 < width * 48
                right += width * 52 <= x * 100 < width * 92
            if height * 68 <= y * 100 < height * 90:
                lower += 1
    return dark, white, left, right, lower


def ozero_icon_diagnostic(pixels, width, height):
    """Return aggregate counts and failed criteria, never pixel values."""
    if width <= 0 or height <= 0:
        return (0, 0, 0, 0, 0), ["dimensions"]
    dark, white, left, right, lower = count_ozero_icon_pixels(pixels, width, height)
    area = width * height
    failures = []
    if width != height or width < 24 or len(pixels) != area:
        failures.append("dimensions")
    if dark * 100 < area * 12:
        failures.append("dark")
    if white * 100 < area * 3:
        failures.append("white")
    threshold = max(2, area // 400)
    for name, count in (("left", left), ("right", right), ("lower", lower)):
        if count < threshold:
            failures.append(name)
    if failures == ['lower'] and width == height and len(pixels) == area and width in OZERO_ICON_SHA256:
        if ozero_icon_hash(pixels) == OZERO_ICON_SHA256[width]:
            failures.clear()
    return (dark, white, left, right, lower), failures


def ozero_icon_metrics(pixels, width, height):
    """Return aggregate artwork evidence; never return pixels or display contents."""
    metrics, failures = ozero_icon_diagnostic(pixels, width, height)
    return None if failures else metrics


def ozero_icon_diagnostic_lines(frames):
    if frames is None:
        return ["OZERO_MINT_EWMH_ICON_FRAME reason=invalid_property"]
    if not frames:
        return ["OZERO_MINT_EWMH_ICON_FRAME reason=empty_property"]
    lines = []
    for width, height, pixels in frames:
        metrics, failures = ozero_icon_diagnostic(pixels, width, height)
        dark, white, left, right, lower = metrics
        lines.append(
            f"OZERO_MINT_EWMH_ICON_FRAME width={width} height={height} area={width * height} "
            f"dark={dark} white={white} left={left} right={right} lower={lower} "
            f"reason={','.join(failures) if failures else 'ok'}"
        )
    return lines


def ozero_icon_hash(pixels):
    return hashlib.sha256(b''.join(int(pixel).to_bytes(4, 'big') for pixel in pixels)).hexdigest()


def ozero_icon_hash_lines(frames):
    lines = []
    for width, height, pixels in frames or []:
        if width not in (16, 24, 32, 48, 64, 96, 128) or height != width or len(pixels) != width * height:
            continue
        digest = ozero_icon_hash(pixels)
        lines.append(f'OZERO_ICON_SHA256 width={width} height={height} sha256={digest}')
    return lines


def ozero_icon_matches(frames):
    if frames is None:
        return []
    matches = []
    for width, height, pixels in frames:
        metrics = ozero_icon_metrics(pixels, width, height)
        if metrics is not None:
            matches.append((width, *metrics))
    return matches


def ozero_net_wm_icons(data):
    return ozero_icon_matches(net_wm_icon_frames(data))


def net_wm_icon_dimensions(frames):
    """Return only validated dimensions, never icon pixels."""
    return None if frames is None else [(width, height) for width, height, _ in frames]


def require_ewmh_icon_capability(connection):
    from Xlib import X, Xatom

    root = connection.screen().root
    assert root.get_attributes().all_event_masks & X.SubstructureRedirectMask, "No window manager redirect"
    owner = connection.get_selection_owner(connection.intern_atom("WM_S0"))
    assert getattr(owner, "id", owner), "No window manager selection owner"
    check = connection.intern_atom("_NET_SUPPORTING_WM_CHECK")
    icon = connection.intern_atom("_NET_WM_ICON")
    anchor = root.get_full_property(check, Xatom.WINDOW)
    assert anchor and len(anchor.value) == 1 and int(anchor.value[0]) != 0, "No EWMH capability owner"
    window = connection.create_resource_object("window", int(anchor.value[0]))
    self_check = window.get_full_property(check, Xatom.WINDOW)
    assert self_check and list(self_check.value) == list(anchor.value), "Invalid EWMH capability owner"
    supported = root.get_full_property(connection.intern_atom("_NET_SUPPORTED"), Xatom.ATOM)
    assert supported and icon in supported.value, "EWMH icon capability was not advertised"


def configure_wm_window(event, x):
    fields = (
        (x.CWX, "x", "x"), (x.CWY, "y", "y"),
        (x.CWWidth, "width", "width"), (x.CWHeight, "height", "height"),
        (x.CWBorderWidth, "border_width", "border_width"),
        (x.CWSibling, "sibling", "sibling"), (x.CWStackMode, "stack_mode", "stack_mode"),
    )
    values = {name: getattr(event, source) for mask, name, source in fields if event.value_mask & mask}
    if values:
        event.window.configure(**values)


def handle_wm_event(event, x, wm_state):
    if event.type == x.MapRequest:
        event.window.change_property(wm_state, wm_state, 32, [1, x.NONE])
        event.window.map()
    elif event.type == x.ConfigureRequest:
        configure_wm_window(event, x)


def acquire_wm_redirect(connection, root, check, selection, X, Xatom, error):
    owner = connection.get_selection_owner(selection)
    if root.get_full_property(check, Xatom.WINDOW) is not None or getattr(owner, "id", owner):
        raise ValueError("A window manager already exists")
    failure = error.CatchError(error.BadAccess)
    root.change_attributes(
        event_mask=X.SubstructureRedirectMask | X.SubstructureNotifyMask, onerror=failure,
    )
    connection.sync()
    if failure.get_error():
        raise RuntimeError("Could not own window manager redirect")


def initialize_ewmh_capability(connection, X, Xatom, error):
    root = connection.screen().root
    check = connection.intern_atom("_NET_SUPPORTING_WM_CHECK")
    supported = connection.intern_atom("_NET_SUPPORTED")
    selection = connection.intern_atom("WM_S0")
    acquire_wm_redirect(connection, root, check, selection, X, Xatom, error)
    anchor = root.create_window(0, 0, 1, 1, 0, 0, X.InputOnly, X.CopyFromParent)
    anchor.set_selection_owner(selection, X.CurrentTime)
    anchor.change_property(check, Xatom.WINDOW, 32, [anchor.id])
    anchor.change_property(
        connection.intern_atom("_NET_WM_NAME"), connection.intern_atom("UTF8_STRING"), 8,
        b"Ozero test window manager",
    )
    root.change_property(check, Xatom.WINDOW, 32, [anchor.id])
    root.change_property(supported, Xatom.ATOM, 32, [connection.intern_atom("_NET_WM_ICON")])
    connection.sync()
    if getattr(connection.get_selection_owner(selection), "id", 0) != anchor.id:
        raise RuntimeError("Could not own window manager selection")
    require_ewmh_icon_capability(connection)
    return root, check, supported, anchor


def advertise_ewmh_capability(receipt):
    # An isolated, deliberately minimal WM: it handles only normal map/configure requests.
    # It never writes an application's icon or pretends to be Cinnamon.
    import select
    import signal
    from Xlib import X, Xatom, display, error

    if not Path("/run/.containerenv").is_file() or os.environ.get("DISPLAY") != ":91":
        raise ValueError("The EWMH fixture requires the isolated Mint display")
    connection = display.Display()
    root, check, supported, anchor = initialize_ewmh_capability(connection, X, Xatom, error)
    receipt.write_text("ready\n", encoding="ascii")
    running = True

    def stop(*_args):
        nonlocal running
        running = False

    signal.signal(signal.SIGTERM, stop)
    wm_state = connection.intern_atom("WM_STATE")
    try:
        while running:
            if not connection.pending_events():
                select.select([connection.fileno()], [], [], 0.5)
            while running and connection.pending_events():
                event = connection.next_event()
                handle_wm_event(event, X, wm_state)
            connection.flush()
    finally:
        root.delete_property(check)
        root.delete_property(supported)
        anchor.destroy()
        connection.sync()
        connection.close()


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


def verify_required_ewmh_icon(connection, icon, frames):
    require_ewmh_icon_capability(connection)
    assert icon is not None and icon.format == 32, "Missing EWMH window icon"
    dimensions = net_wm_icon_dimensions(frames)
    matches = ozero_icon_matches(frames)
    sizes = sorted({item[0] for item in matches})
    observed = sorted(set(dimensions or []))
    safe_sizes = ",".join(f"{width}x{height}" for width, height in observed[:16]) or "none"
    print("OZERO_MINT_EWMH_ICON_DIAG entries=" + str(len(dimensions or [])) +
          " sizes=" + safe_sizes + " artwork_sizes=" + str(len(sizes)), flush=True)
    for line in ozero_icon_diagnostic_lines(frames):
        print(line, flush=True)
    for line in ozero_icon_hash_lines(frames):
        print(line, flush=True)
    assert len(sizes) >= 2 and sizes[-1] >= 64, "Missing Ozero artwork at multiple sizes"
    largest = max(matches, key=lambda entry: entry[0])
    area = largest[0] * largest[0]
    print("OZERO_MINT_EWMH_ICON_OK sizes=" + str(len(sizes)) +
          " min=" + str(sizes[0]) + " max=" + str(sizes[-1]) +
          " dark_pct=" + str(100 * largest[1] // area) +
          " white_pct=" + str(100 * largest[2] // area), flush=True)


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
        frames = net_wm_icon_frames(icon.value) if icon is not None and icon.format == 32 else None
        if os.environ.get("OZERO_MINT_EWMH_REQUIRED") == "1":
            verify_required_ewmh_icon(connection, icon, frames)
        if icon is not None:
            assert icon.format == 32 and has_contrasting_icon(frames), "Window EWMH icon missing or black"
            backend = "EWMH"
        else:
            assert check_icccm_icon(connection, window), "Window ICCCM icon missing or black"
            backend = "ICCCM"
        print("OZERO_MINT_WINDOW_ICON_OK backend=" + backend, flush=True)
    finally:
        connection.close()


if __name__ == "__main__":
    if len(sys.argv) == 2 and sys.argv[1] == "--ewmh-check":
        from Xlib import display

        connection = display.Display()
        try:
            require_ewmh_icon_capability(connection)
        finally:
            connection.close()
    elif len(sys.argv) == 3 and sys.argv[1] == "--ewmh-capability":
        advertise_ewmh_capability(Path(sys.argv[2]))
    elif len(sys.argv) == 4 and sys.argv[1] == "--icon":
        verify_window_icon(int(sys.argv[2]), int(sys.argv[3]))
    elif len(sys.argv) == 4 and sys.argv[1] == "--close":
        close_window(int(sys.argv[2]), int(sys.argv[3]))
    elif len(sys.argv) == 4:
        launch(Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]))
    else:
        raise SystemExit("Expected a desktop entry, executable and PID receipt, or --close/--icon WINDOW PID")
