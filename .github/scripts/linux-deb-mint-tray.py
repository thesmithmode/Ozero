#!/usr/bin/python3
"""Exercise Mint's actual XApp monitor in the disposable X11/DBus session, not AWT."""
import base64
import os
from pathlib import Path
import select
import subprocess
import sys
import time

import gi
gi.require_version("Gtk", "3.0")
gi.require_version("XApp", "1.0")
gi.require_version("GdkPixbuf", "2.0")
from gi.repository import GdkPixbuf, GLib, Gtk, XApp


ICON = "/usr/share/icons/hicolor/scalable/apps/ozero-Ozero.svg"
MONITOR_TIMEOUT = 35


def wait_for(predicate, seconds=MONITOR_TIMEOUT):
    deadline = time.monotonic() + seconds
    context = GLib.MainContext.default()
    while time.monotonic() < deadline:
        while context.pending():
            context.iteration(False)
        value = predicate()
        if value:
            return value
        time.sleep(0.04)
    raise AssertionError("Mint tray condition not observed before deadline")


def verify_icon(proxy):
    assert proxy.props.visible and proxy.props.icon_name == ICON
    assert proxy.props.name == "Ozero VPN"
    # Same native decoder used by Mint, at actual small-panel size. A generic
    # Kotlin logo is additionally excluded by the exact packaged PNG contract.
    pixbuf = GdkPixbuf.Pixbuf.new_from_file_at_scale(proxy.props.icon_name, 24, 24, True)
    pixels = pixbuf.get_pixels()
    colors = [
        pixels[y * pixbuf.get_rowstride() + x * pixbuf.get_n_channels():][:3]
        for y in range(pixbuf.get_height()) for x in range(pixbuf.get_width())
    ]
    assert len(colors) == 576
    assert sum(min(pixel) > 140 for pixel in colors) >= 8, "tray glyph is black or invisible"
    assert sum(max(pixel) < 55 for pixel in colors) >= 100, "tray has no contrasting background"
    columns = [index % 24 for index, rgb in enumerate(colors) if min(rgb) > 75]
    assert max(columns) - min(columns) + 1 >= 17, "tray glyph has excessive padding"
    assert min(columns) > 0 and max(columns) < 23, "tray glyph is clipped"
    themed = Gtk.IconTheme.get_default().lookup_icon("ozero-Ozero", 32, Gtk.IconLookupFlags.FORCE_SIZE)
    assert themed and themed.load_icon().get_width() == 32, "pinned application icon unavailable"


def update(process, action, enabled, status):
    labels = ["Открыть", "Подключиться", "Выход", status]
    encoded = [base64.b64encode(label.encode()).decode() for label in labels]
    process.stdin.write(("\t".join([action, enabled, *encoded]) + "\n").encode())
    process.stdin.flush()


def find_visible(icons):
    return next((p for p in icons.values() if p.props.name == "Ozero VPN" and p.props.visible), None)


def run_helper_check(icons):
    child = subprocess.Popen(
        ["/usr/bin/python3", "-I", "-B", "/usr/libexec/ozero/ozero-tray.py"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE,
    )
    try:
        update(child, "START", "1", "Ozero VPN · отключено")
        proxy = wait_for(lambda: find_visible(icons))
        verify_icon(proxy)
        wait_for(lambda: proxy.props.tooltip_text == "Ozero VPN · отключено")
        proxy.call_button_press_sync(10, 30, 1, 0, Gtk.PositionType.TOP, None)
        proxy.call_button_release_sync(10, 30, 1, 0, Gtk.PositionType.TOP, None)
        assert select.select([child.stdout], [], [], 5)[0], "native show action did not reach the parent pipe"
        assert child.stdout.readline() == b"SHOW\n"
        update(child, "BUSY", "0", "Ozero VPN · ожидание")
        wait_for(lambda: proxy.props.tooltip_text == "Ozero VPN · ожидание")
        child.stdin.close()
        assert child.wait(timeout=5) == 0
        wait_for(lambda: not icons, 8)
        print("OZERO_MINT_NATIVE_TRAY_HELPER_OK", flush=True)
    finally:
        if child.poll() is None:
            child.kill()
            child.wait(timeout=5)
        child.stdout.close()
        if not child.stdin.closed:
            child.stdin.close()


def main():
    assert os.environ.get("OZERO_MINT_PRIVATE_DISPLAY") == "1"
    assert os.environ.get("DISPLAY") == ":91" and Path("/run/.containerenv").is_file()
    assert os.getuid() != 0 and Gtk.init_check()[0]
    ready = Path(sys.argv[1])
    monitor = XApp.StatusIconMonitor()
    icons = {}

    def added(_monitor, proxy):
        icons[(proxy.get_name(), proxy.get_object_path())] = proxy

    def removed(_monitor, proxy):
        icons.pop((proxy.get_name(), proxy.get_object_path()), None)

    monitor.connect("icon-added", added)
    monitor.connect("icon-removed", removed)
    wait_for(XApp.StatusIcon.any_monitors, 8)
    run_helper_check(icons)
    ready.write_text("ready\n", encoding="ascii")
    # Independently verify the actual GIO-launched JVM creates the same native
    # tray and retires it on the existing normal application shutdown.
    proxy = wait_for(lambda: find_visible(icons), 65)
    verify_icon(proxy)
    print("OZERO_MINT_NATIVE_TRAY_APPLICATION_ICON_OK", flush=True)
    ready.with_name("ozero-tray-application-ready").write_text("ready\n", encoding="ascii")
    wait_for(lambda: not icons, 75)
    print("OZERO_MINT_NATIVE_TRAY_APPLICATION_CLOSED_OK", flush=True)


if __name__ == "__main__":
    main()
