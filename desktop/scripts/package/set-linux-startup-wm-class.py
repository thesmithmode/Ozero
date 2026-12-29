#!/usr/bin/env python3

from pathlib import Path
import shutil
import sys


STARTUP_WM_CLASS = "ru-ozero-desktop-MainKt"


def applications_directory(package_root: Path) -> Path:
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
    return applications


def find_desktop_entry(package_root: Path, applications: Path):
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
    return entry, generated_entry


def normalize_existing_source(package_root: Path, entry: Path) -> None:
    source = package_root / "opt/ozero/lib" / entry.name
    source_parents = (package_root / "opt", package_root / "opt/ozero", source.parent, source)
    if any(path.is_symlink() for path in source_parents):
        raise ValueError("Debian desktop entry must be a regular file")
    if source != entry and source.exists():
        if not source.is_file():
            raise ValueError("Debian desktop entry must be a regular file")
        normalize_desktop_entry(source)


def set_startup_wm_class(package_root: Path) -> Path:
    applications = applications_directory(package_root)
    entry, generated_entry = find_desktop_entry(package_root, applications)
    normalize_desktop_entry(entry)
    if generated_entry is None:
        normalize_existing_source(package_root, entry)
        return entry
    installed_entry = applications / generated_entry.name
    shutil.copy2(entry, installed_entry)
    return installed_entry


def set_entry_wm_class(lines):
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
    return section_start


def normalize_entry_lines(lines):
    section_start = set_entry_wm_class(lines)
    section_end = next(
        (
            index for index in range(section_start + 1, len(lines))
            if lines[index].startswith("[") and lines[index].endswith("]")
        ),
        len(lines),
    )
    group = [
        "Icon=ozero-Ozero" if line == "Icon=/opt/ozero/lib/Ozero.png" else line
        for line in lines[section_start + 1:section_end]
        if not line.startswith("Categories=")
        and not (line.startswith("MimeType=") and not line.partition("=")[2].strip())
    ]
    lines[section_start + 1:section_end] = ["Categories=Network;"] + group


def normalize_desktop_entry(entry: Path) -> None:
    try:
        lines = entry.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeError) as failure:
        raise ValueError("Debian desktop entry could not be read") from failure
    normalize_entry_lines(lines)
    entry.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")


# The jpackage main launcher has no arguments or field codes: its integration
# template uses the installed launcher's path verbatim (quoted only for spaces).
# postinst and abort recovery register the canonical application-tree entry,
# so validating only the packaged /usr/share copy is insufficient.
OZERO_DESKTOP_ID = "ozero-Ozero.desktop"
OZERO_ENTRY_FIELDS = {
    "Type": "Application",
    "Exec": "/opt/ozero/bin/Ozero",
    "Icon": "ozero-Ozero",
    "StartupWMClass": STARTUP_WM_CLASS,
}


def desktop_entry_group(lines):
    start = lines.index("[Desktop Entry]") + 1
    end = next(
        (index for index in range(start, len(lines)) if lines[index].startswith("[") and lines[index].endswith("]")),
        len(lines),
    )
    # Only the main group controls the entry's identity. Preserve legitimate
    # localized labels, comments, MIME associations, and action-group commands.
    return lines[start:end]


def verify_entry_fields(label, group):
    for key, expected in OZERO_ENTRY_FIELDS.items():
        values = [line.partition("=")[2] for line in group if line.startswith(key + "=")]
        allowed = [expected, f'"{expected}"'] if key == "Exec" else [expected]
        if len(values) != 1 or values[0] not in allowed:
            raise ValueError(f"Debian desktop {label} must declare the canonical {key} in [Desktop Entry]")


def verified_entry_name(label, path):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Debian desktop {label} is missing or not a regular file")
    lines = path.read_text(encoding="utf-8").splitlines()
    group = desktop_entry_group(lines)
    verify_entry_fields(label, group)
    name = [line.partition("=")[2] for line in group if line.startswith("Name=")]
    if len(name) != 1 or not name[0].strip():
        raise ValueError(f"Debian desktop {label} must declare one Name in [Desktop Entry]")
    return name[0]


def verify_ozero_desktop_entries(package_root: Path, entry: Path) -> None:
    registered = package_root / "usr/share/applications" / OZERO_DESKTOP_ID
    maintainer_source = package_root / "opt/ozero/lib" / OZERO_DESKTOP_ID
    if entry != registered:
        raise ValueError("Debian package has an unexpected desktop entry ID")

    names = [verified_entry_name(label, path) for label, path in (
        ("maintainer source", maintainer_source), ("installed copy", registered),
    )]

    if names[0] != names[1]:
        raise ValueError("Debian desktop maintainer source and installed copy have different names")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: set-linux-startup-wm-class.py <debian-package-root>")
    try:
        package_root = Path(sys.argv[1])
        entry = set_startup_wm_class(package_root)
        verify_ozero_desktop_entries(package_root, entry)
        print(entry)
    except ValueError as failure:
        raise SystemExit(str(failure)) from None
