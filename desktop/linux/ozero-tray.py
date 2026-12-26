#!/usr/bin/python3
"""Unprivileged native XApp tray, owned exclusively by the desktop JVM's pipe."""
import base64
import binascii
import os
import signal
import sys

ICON = "/usr/share/icons/hicolor/scalable/apps/ozero-Ozero.svg"
MAX_UPDATE = 4096
POWER_ACTIONS = {"START", "CANCEL", "STOP", "STOP_OTHER", "BUSY", "UNAVAILABLE"}


def parse_update(line):
    action, enabled, *labels = line.decode("ascii").split("\t")
    if action not in POWER_ACTIONS or enabled not in {"0", "1"} or len(labels) != 4:
        raise ValueError("Invalid tray presentation")
    decoded = [base64.b64decode(label, validate=True).decode("utf-8") for label in labels]
    return action, enabled == "1" and action not in {"BUSY", "UNAVAILABLE"}, decoded


def main():
    # Keep the existing AWT backend on hosts without XApp; never install or claim a
    # system tray watcher. Mint's own XApp monitor renders this native icon.
    signal.alarm(8)
    try:
        import gi
        gi.require_version("GdkPixbuf", "2.0")
        gi.require_version("Gtk", "3.0")
        gi.require_version("XApp", "1.0")
        from gi.repository import GdkPixbuf, GLib, Gtk, XApp
        if not Gtk.init_check()[0]:
            return 1
        icon_path = ICON
        try:
            GdkPixbuf.Pixbuf.new_from_file(icon_path)
        except GLib.Error:
            # Minimal GTK installations may lack the SVG loader.
            icon_path = "/opt/ozero/lib/Ozero.png"
            if not os.path.isfile(icon_path):
                return 1
            GdkPixbuf.Pixbuf.new_from_file(icon_path)
    except (ImportError, ValueError, OSError):
        return 1

    current = None
    enabled = False
    pending = bytearray()
    menu = Gtk.Menu()
    show = Gtk.MenuItem()
    power = Gtk.MenuItem()
    quit_item = Gtk.MenuItem()
    menu.append(show)
    menu.append(power)
    menu.append(Gtk.SeparatorMenuItem())
    menu.append(quit_item)
    menu.show_all()

    icon = XApp.StatusIcon()
    icon.set_name("Ozero VPN")
    icon.set_icon_name(icon_path)
    icon.set_secondary_menu(menu)
    icon.set_visible(False)

    def emit(event):
        try:
            print(event, flush=True)
        except BrokenPipeError:
            Gtk.main_quit()

    def power_clicked(_item):
        if enabled:
            emit("POWER\t" + current)

    def activated(_icon, button, _time):
        if button == 1:
            emit("SHOW")

    show.connect("activate", lambda _item: emit("SHOW"))
    power.connect("activate", power_clicked)
    quit_item.connect("activate", lambda _item: emit("QUIT"))
    icon.connect("activate", activated)

    def receive(_source, condition):
        nonlocal current, enabled
        if condition & GLib.IOCondition.IN:
            chunk = os.read(0, MAX_UPDATE)
            if chunk:
                pending.extend(chunk)
                try:
                    while b"\n" in pending:
                        index = pending.index(b"\n")
                        if index > MAX_UPDATE:
                            raise ValueError("Oversized tray presentation")
                        current, enabled, labels = parse_update(bytes(pending[:index]))
                        del pending[:index + 1]
                        show.set_label(labels[0])
                        power.set_label(labels[1])
                        quit_item.set_label(labels[2])
                        icon.set_tooltip_text(labels[3])
                        power.set_sensitive(enabled)
                        icon.set_visible(True)
                    if len(pending) > MAX_UPDATE:
                        raise ValueError("Oversized tray presentation")
                except (ValueError, UnicodeError, binascii.Error):
                    Gtk.main_quit()
                    return False
                return True
        # EOF/HUP also retires the icon when the JVM is killed or exits unexpectedly.
        Gtk.main_quit()
        return False

    GLib.io_add_watch(0, GLib.PRIORITY_DEFAULT, GLib.IOCondition.IN | GLib.IOCondition.HUP | GLib.IOCondition.ERR, receive)
    signal.alarm(0)
    Gtk.main()
    icon.set_visible(False)
    return 0


if __name__ == "__main__":
    sys.exit(main())
