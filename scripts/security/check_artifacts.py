"""Block credentials in CI outputs without printing their contents or names."""
import argparse
import fnmatch
import gzip
import os
import re
import subprocess
import sys
import tarfile
import tempfile
import zipfile
from enum import Enum, auto
from pathlib import Path

from check_repository import CONTENT_RULES
from class_contacts import numeric_ranges

BLOCK_SIZE = 256 * 1024
OVERLAP = 2048
MAX_CLASS_BYTES = 4 * 1024**2
MAX_DEPTH = 5
MAX_BYTES = 8 * 1024**3
# Compiled parsers contain the header itself. Require the beginning of a key body.
KEY_BODY = re.compile(rb"-----BEGIN [A-Z0-9 ]{0,64}PRIVATE KEY-----(?:\s|\\[rn]){1,16}[A-Za-z0-9+/]{32}")
FIELD = rb"""["']?\s{0,16}[:=]\s{0,16}["']?"""
WIREGUARD = re.compile(rb"(?:private|preshared)[_-]?key" + FIELD + rb"[a-z0-9+/]{43}=")
SUBSCRIPTION = re.compile(
    rb"(?:subscription[_-]?token" + FIELD +
    rb"|https?://[^\s<>\"']{1,512}(?:/sub(?:scribe)?/|[?&](?:amp;)?token=))[a-z0-9._~+-]{16}"
)
PROFILE = re.compile(
    rb"(?:vless|vmess|trojan|ss|hy2|hysteria2|tuic|anytls|ikev2|openconnect)://"
    rb"([^@\s/<>\"']{8,512})@([a-z0-9.-]{1,253}|\[[0-9a-f:]{2,45}\]):[0-9]{1,5}"
)
ENCODED_PROFILE = re.compile(rb"(?:vmess|ss)://[a-z0-9_+/-]{40,}={0,2}(?![a-z0-9_+/=@-])")


class Rule(Enum):
    HOME_PATH = auto()
    CONTACT = auto()
    JWT = auto()
    LOG_FIELD = auto()
    ENCODED_PROFILE = auto()
    PROFILE = auto()
    GITHUB_TOKEN = auto()
    AWS_KEY = auto()
    PRIVATE_KEY = auto()
    WIREGUARD = auto()
    SUBSCRIPTION = auto()


class SensitiveData(Exception):
    def __init__(self, rule: Rule):
        super().__init__()
        self.rule = rule


class ContactKind(Enum):
    HANDLE = auto()
    EMAIL = auto()
    PHONE = auto()


class ContactLocation(Enum):
    CONTENT = auto()
    NAME = auto()
    METADATA = auto()


class ContactData(SensitiveData):
    def __init__(self, kind):
        super().__init__(Rule.CONTACT)
        self.kind = kind
        self.location = ContactLocation.CONTENT
        self.nul_stripped = False

    def describe(self):
        encoding = "NUL_STRIPPED" if self.nul_stripped else "RAW"
        return f" Kind: {self.kind.name} Encoding: {encoding} Location: {self.location.name}"


HOME_PATH = re.compile(
    rb"""(?<![a-z0-9._/-])(?:[a-z]:/{1,2}users/{1,2}|/(?:home|users)/)([^/\s"<>:*?|]{1,255})"""
)
EMAIL = re.compile(rb"[a-z0-9._%+-]@([a-z0-9.-]{1,250}\.[a-z]{2,63})\b")
# Only unquoted Kotlin receiver expressions in JaCoCo source listings.
KOTLIN_RECEIVER = re.compile(
    rb"(?m)((?:^|<span [^>]{1,128}>|=[ \t]{1,64}"
    rb'|\((?:"[^"\r\n]{0,255}"|&quot;[^&\r\n]{0,255}&quot;),)'
    rb"[ \t]{0,128}this)@(?=[A-Z][A-Za-z0-9_]{0,127}"
    rb"\.[a-z][A-Za-z0-9_]{0,127}(?:[()]|[ \t]*=|</span>|[ \t]*\r?$))"
)
PHONE = re.compile(rb"\b(?:phone|mobile|tel)" + FIELD + rb"\+?[0-9](?:[ ().-]{0,3}[0-9]){8,14}\b")
HANDLE = re.compile(rb"\b(?:telegram|contact|username)" + FIELD + rb"@[a-z0-9_]{5,32}\b")


LOG_FIELD = re.compile(
    rb"(?:password|token|secret|private[-_ ]?key|authorization)" + FIELD +
    rb"""(?!(?:<redacted(?:-token)?>|\[redacted\]|&lt;redacted(?:-token)?&gt;|\*{3,})(?:$|[\s"',;)]))"""
    rb"""[^\x00-\x20"',;}]+"""
)
JWT = re.compile(rb"\beyj[a-z0-9_-]{5,}\.[a-z0-9_-]+\.[a-z0-9_-]+\b")
RESERVED_DOMAINS = (b".invalid", b".test", b".example", b".example.com", b".example.org", b".example.net")


def inspect_home_paths(lower):
    paths = lower.replace(b"\\\\", b"/").replace(b"\\", b"/")
    for match in HOME_PATH.finditer(paths):
        root = match[0]
        if root not in (b"/home/" + b"runner", b"c:/users/runneradmin"):
            raise SensitiveData(Rule.HOME_PATH)
        # A space may be part of a longer, personal account name.
        if paths[match.end():match.end() + 1] == b" ":
            raise SensitiveData(Rule.HOME_PATH)


def inspect_emails(lower, class_bytes):
    ranges = None
    for match in EMAIL.finditer(lower):
        if (b"." + match[1]).endswith(RESERVED_DOMAINS):
            continue
        if class_bytes is not None:
            if ranges is None:
                ranges = numeric_ranges(class_bytes)
            if any(start <= match.start() and match.end() <= end for start, end in ranges):
                continue
        raise ContactData(ContactKind.EMAIL)


def inspect_contacts(lower, class_bytes):
    if b"@" in lower:
        if HANDLE.search(lower):
            raise ContactData(ContactKind.HANDLE)
        inspect_emails(lower, class_bytes)
    if (b"phone" in lower or b"mobile" in lower or b"tel" in lower) and PHONE.search(lower):
        raise ContactData(ContactKind.PHONE)


def inspect_diagnostics(lower, log_fields, class_bytes):
    if b"/home/" in lower or b"users" in lower:
        inspect_home_paths(lower)
    inspect_contacts(lower, class_bytes)
    if b"eyj" in lower and JWT.search(lower):
        raise SensitiveData(Rule.JWT)
    fields = (b"password", b"token", b"secret", b"private", b"authorization")
    if log_fields and any(field in lower for field in fields):
        if LOG_FIELD.search(lower):
            raise SensitiveData(Rule.LOG_FIELD)


def inspect_profiles(lower):
    if ENCODED_PROFILE.search(lower):
        raise SensitiveData(Rule.ENCODED_PROFILE)
    for match in PROFILE.finditer(lower):
        userinfo, host = match.groups()
        synthetic = host.endswith((b".invalid", b".test", b".example")) and userinfo.startswith(
            (b"synthetic-", b"fixture-", b"example-")
        )
        if not synthetic:
            raise SensitiveData(Rule.PROFILE)


def inspect_credentials(value):
    if b"g" in value and CONTENT_RULES["GitHub token"].search(value):
        raise SensitiveData(Rule.GITHUB_TOKEN)
    if b"AKIA" in value and CONTENT_RULES["AWS access key"].search(value):
        raise SensitiveData(Rule.AWS_KEY)
    if b"-----BEGIN " in value and KEY_BODY.search(value):
        raise SensitiveData(Rule.PRIVATE_KEY)


def inspect_bytes(data, diagnostics=False, log_fields=False, kotlin_source=False, *,
                  location=ContactLocation.CONTENT, complete_file=False):
    for value in (data, data.replace(b"\x00", b"")) if b"\x00" in data else (data,):
        inspect_credentials(value)
        lower = value.lower()
        if diagnostics:
            diagnostics_text = KOTLIN_RECEIVER.sub(rb"\1 ", value).lower() if kotlin_source else lower
            binary_class = complete_file and data.startswith(b"\xca\xfe\xba\xbe") and value is not data
            try:
                inspect_diagnostics(diagnostics_text, log_fields, data if binary_class else None)
            except ContactData as contact:
                contact.nul_stripped = value is not data
                contact.location = location
                raise
        if b"key" in lower and WIREGUARD.search(lower):
            raise SensitiveData(Rule.WIREGUARD)
        if (b"token" in lower or b"/sub" in lower) and SUBSCRIPTION.search(lower):
            raise SensitiveData(Rule.SUBSCRIPTION)
        if b"://" in lower:
            inspect_profiles(lower)


class ArchiveReader:
    """Count tar extension records and padding read by the archive library."""

    def __init__(self, stream, scanner):
        self.stream = stream
        self.scanner = scanner

    def read(self, size):
        return self.scanner.read(self.stream, size)


class Scanner:
    def __init__(self, diagnostics=False):
        self.remaining = MAX_BYTES
        self.diagnostics = diagnostics
        self.category = None

    def read(self, stream, size=BLOCK_SIZE):
        block = stream.read(min(size, self.remaining + 1))
        self.remaining -= len(block)
        if self.remaining < 0:
            raise ValueError
        return block

    def inspect_stream(self, stream, copy=None, log_fields=False, kotlin_source=False, size=None):
        tail = b""
        while block := self.read(stream):
            # Keep bounded JVM files intact for numeric offset validation. Larger
            # or incomplete files get the ordinary, conservative streaming scan.
            if self.diagnostics and not tail and size and len(block) < size <= MAX_CLASS_BYTES:
                if block.startswith(b"\xca\xfe\xba\xbe"):
                    block += self.read(stream, size - len(block))
            if copy is not None:
                copy.write(block)
            data = tail + block
            inspect_bytes(data, self.diagnostics, log_fields, kotlin_source,
                          complete_file=not tail and size == len(block))
            tail = data[-OVERLAP:]

    def inspect_file(self, stream, name, size, depth=0):
        if size > self.remaining or depth > MAX_DEPTH:
            raise ValueError
        inspect_bytes(name.encode("utf-8"), self.diagnostics, location=ContactLocation.NAME)
        if name.lower().endswith(".tar"):
            self.inspect_tar(stream, depth)
        elif name.lower().endswith((".apk", ".jar", ".zip", ".gz")):
            # Include local ZIP extras and every gzip member's name and comment.
            if depth == 0:
                self.inspect_stream(stream)
                self.inspect_compressed(stream, name, depth)
            else:
                with tempfile.SpooledTemporaryFile(max_size=4 * 1024**2) as copy:
                    self.inspect_stream(stream, copy)
                    self.inspect_compressed(copy, name, depth)
        else:
            # Assignment syntax identifies credentials in logs, but also JVM formatting templates.
            fields = name.lower().endswith((".log", ".txt", ".json", ".jsonl", ".xml", ".csv", ".md"))
            try:
                self.inspect_stream(stream, log_fields=fields, kotlin_source=name.lower().endswith(".kt.html"), size=size)
            except SensitiveData:
                if self.diagnostics and depth:
                    self.category = report_category(Path(name)) or self.category
                raise

    def inspect_compressed(self, stream, name, depth):
        stream.seek(0)
        if name.lower().endswith(".gz"):
            with gzip.GzipFile(fileobj=stream, mode="rb") as item:
                self.inspect_file(item, name[:-3], 0, depth + 1)
        else:
            self.inspect_zip(stream, depth)

    def inspect_zip(self, stream, depth):
        with zipfile.ZipFile(stream) as package:
            inspect_bytes(package.comment, self.diagnostics, location=ContactLocation.METADATA)
            for entry in package.infolist():
                inspect_bytes(entry.orig_filename.encode("utf-8"), self.diagnostics, location=ContactLocation.NAME)
                inspect_bytes(entry.comment, self.diagnostics, location=ContactLocation.METADATA)
                inspect_bytes(entry.extra, self.diagnostics, location=ContactLocation.METADATA)
                if entry.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                    raise ValueError
                if not entry.is_dir() or entry.file_size:
                    with package.open(entry) as item:
                        self.inspect_file(item, entry.filename, entry.file_size, depth + 1)

    def inspect_tar(self, output, depth=0):
        reader = ArchiveReader(output, self)
        with tarfile.open(fileobj=reader, mode="r|") as archive:
            for member in archive:
                inspect_bytes(member.name.encode("utf-8"), self.diagnostics, location=ContactLocation.NAME)
                for field in (member.linkname, member.uname, member.gname,
                              *member.pax_headers, *member.pax_headers.values()):
                    inspect_bytes(field.encode("utf-8"), self.diagnostics, location=ContactLocation.METADATA)
                if member.isfile():
                    with archive.extractfile(member) as item:
                        self.inspect_file(item, member.name, member.size, depth + 1)
        while reader.read(BLOCK_SIZE):
            pass

    def inspect_deb(self, path):
        for option in ("--ctrl-tarfile", "--fsys-tarfile"):
            with subprocess.Popen(
                ["dpkg-deb", option, path.resolve()], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            ) as process:
                with process.stdout as output:
                    self.inspect_tar(output)
                if process.wait() != 0:
                    raise ValueError

    def inspect_path(self, path):
        for parent in reversed(path.parents):
            reject_link(parent)
        self.inspect_tree(path)

    def inspect_tree(self, path):
        if self.diagnostics:
            self.category = report_category(path)
        inspect_bytes(path.name.encode("utf-8"), self.diagnostics, location=ContactLocation.NAME)
        reject_link(path)
        if path.is_dir():
            for child in path.iterdir():
                self.inspect_tree(child)
        elif not path.is_file():
            raise ValueError
        elif path.suffix.lower() == ".deb":
            self.inspect_deb(path)
        else:
            with path.open("rb") as stream:
                self.inspect_file(stream, path.name, os.fstat(stream.fileno()).st_size)


def report_category(path):
    if path.name == "jacocoTestReport.xml":
        return "COVERAGE"
    if path.match("TEST-*.xml"):
        return "JUNIT"
    return {".class": "CLASS", ".exec": "EXECUTION"}.get(path.suffix.lower())


def reject_link(path):
    if path.is_symlink() or getattr(path, "is_junction", lambda: False)():
        raise ValueError


def matching_paths(root, parts):
    """Expand one component at a time, before following any intermediate directory."""
    reject_link(root)
    if not parts:
        if root.exists():
            yield root
        return
    if not root.is_dir():
        return
    segment, *rest = parts
    if segment == "**":
        yield from matching_paths(root, rest)
        for child in root.iterdir():
            reject_link(child)
            if child.is_dir():
                yield from matching_paths(child, parts)
    elif any(char in segment for char in "*?["):
        for child in root.iterdir():
            if fnmatch.fnmatch(child.name, segment):
                yield from matching_paths(child, rest)
    else:
        yield from matching_paths(root / segment, rest)


def inspect_pattern(scanner, pattern, optional):
    path = Path(pattern)
    root = Path(path.anchor)
    parts = path.parts[1:] if path.anchor else path.parts
    found = False
    for match in matching_paths(root, parts):
        found = True
        scanner.inspect_path(match)
    if not found and not optional:
        raise ValueError


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--optional", action="store_true", help="Allow absent diagnostic outputs")
    parser.add_argument("--diagnostics", action="store_true", help="Also inspect home paths and contacts")
    parser.add_argument("paths", nargs="+")
    args = parser.parse_args()
    scanner = Scanner(args.diagnostics)
    try:
        for pattern in args.paths:
            inspect_pattern(scanner, pattern, args.optional)
    except SensitiveData as blocked:
        detail = blocked.describe() if isinstance(blocked, ContactData) else ""
        print(f"Artifact withheld: possible credential detected. Rule: {blocked.rule.name}{detail}", file=sys.stderr)
        if scanner.category:
            print(f"Category: {scanner.category}", file=sys.stderr)
        return 1
    except Exception:
        print("Artifact withheld: inspection incomplete.", file=sys.stderr)
        return 1
    print("Artifact credential inspection complete.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
