#!/usr/bin/env python3

from pathlib import Path
import sys


STARTUP_WM_CLASS = "ru-ozero-desktop-MainKt"


def set_startup_wm_class(package_root: Path) -> Path:
    applications = package_root / "usr" / "share" / "applications"
    if applications.is_symlink() or not applications.is_dir():
        raise ValueError("Debian package has no trusted applications directory")
    entries = sorted(applications.glob("*.desktop"))
    if len(entries) != 1:
        raise ValueError("Debian package must contain exactly one desktop entry")
    entry = entries[0]
    if entry.is_symlink() or not entry.is_file():
        raise ValueError("Debian desktop entry must be a regular file")
    try:
        lines = entry.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeError) as failure:
        raise ValueError("Debian desktop entry could not be read") from failure
    sections = [index for index, line in enumerate(lines) if line.startswith("[") and line.endswith("]")]
    desktop_sections = [index for index in sections if lines[index] == "[Desktop Entry]"]
    if len(desktop_sections) != 1:
        raise ValueError("Debian desktop entry must have exactly one Desktop Entry group")
    section_start = desktop_sections[0]
    section_end = next((index for index in sections if index > section_start), len(lines))
    keys = [
        index
        for index in range(section_start + 1, section_end)
        if lines[index].startswith("StartupWMClass=")
    ]
    if len(keys) > 1:
        raise ValueError("Debian desktop entry has duplicate StartupWMClass keys")
    value = "StartupWMClass=" + STARTUP_WM_CLASS
    if keys:
        lines[keys[0]] = value
    else:
        lines.insert(section_end, value)
    entry.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    return entry


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: set-linux-startup-wm-class.py <debian-package-root>")
    try:
        print(set_startup_wm_class(Path(sys.argv[1])))
    except ValueError as failure:
        raise SystemExit(str(failure)) from None
