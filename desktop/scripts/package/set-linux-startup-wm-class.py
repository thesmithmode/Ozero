#!/usr/bin/env python3

from pathlib import Path
import shutil
import sys


STARTUP_WM_CLASS = "ru-ozero-desktop-MainKt"


def set_startup_wm_class(package_root: Path) -> Path:
    if package_root.is_symlink() or not package_root.is_dir():
        raise ValueError("Debian package root is not a trusted directory")
    usr = package_root / "usr"
    share = usr / "share"
    for path in (usr, share):
        if path.is_symlink() or (path.exists() and not path.is_dir()):
            raise ValueError("Debian package has an unsafe applications parent directory")
    share.mkdir(parents=True, exist_ok=True)
    applications = package_root / "usr" / "share" / "applications"
    if applications.is_symlink() or (applications.exists() and not applications.is_dir()):
        raise ValueError("Debian package has no trusted applications directory")
    applications.mkdir(mode=0o755, exist_ok=True)
    entries = sorted(applications.glob("*.desktop"))
    generated_entry = None
    if not entries:
        generated_entries = sorted(
            path
            for path in package_root.rglob("*.desktop")
            if path != applications / path.name and not path.is_symlink() and path.is_file()
        )
        if len(generated_entries) == 1:
            generated_entry = generated_entries[0]
            entries = [generated_entry]
    if len(entries) != 1:
        raise ValueError("Debian package must contain exactly one desktop entry")
    entry = entries[0]
    if entry.is_symlink() or not entry.is_file():
        raise ValueError("Debian desktop entry must be a regular file")
    normalize_desktop_entry(entry)
    if generated_entry is None:
        source = package_root / "opt/ozero/lib" / entry.name
        source_parents = (package_root / "opt", package_root / "opt/ozero", source.parent, source)
        if any(path.is_symlink() for path in source_parents):
            raise ValueError("Debian desktop entry must be a regular file")
        if source != entry and source.exists():
            if not source.is_file():
                raise ValueError("Debian desktop entry must be a regular file")
            normalize_desktop_entry(source)
        return entry
    installed_entry = applications / generated_entry.name
    shutil.copy2(entry, installed_entry)
    return installed_entry


def normalize_desktop_entry(entry: Path) -> None:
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
    section_end = next(
        (
            index for index in range(section_start + 1, len(lines))
            if lines[index].startswith("[") and lines[index].endswith("]")
        ),
        len(lines),
    )
    group = [
        line for line in lines[section_start + 1:section_end]
        if not line.startswith("Categories=")
        and not (line.startswith("MimeType=") and not line.partition("=")[2].strip())
    ]
    lines[section_start + 1:section_end] = ["Categories=Network;"] + group
    entry.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: set-linux-startup-wm-class.py <debian-package-root>")
    try:
        print(set_startup_wm_class(Path(sys.argv[1])))
    except ValueError as failure:
        raise SystemExit(str(failure)) from None
