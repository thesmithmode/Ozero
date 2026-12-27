import re
import subprocess
import sys

LOCAL_PATH = re.compile(
    r"(^|/)(?:\.codex|\.memory|\.agents|\.claude|\.cursor|\.superpowers|\.aws)(?:/|$)"
    r"|^docs/agents(?:/|$)"
    r"|^docs/(?:PRD|SPEC)\.md$"
    r"|(^|/)(?:CLAUDE|MEMORY)\.md$"
    r"|(^|/)(?:local\.properties|\.env(?:\..*)?|\.passwords|\.gpg-pass)$"
    r"|\.(?:jks|keystore|p12|pfx|key|ppk|session)$",
    re.IGNORECASE,
)
CONTENT_RULES = {
    "private key": re.compile(rb"-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY-----|PuTTY-User-Key-File-[0-9]+:"),
    "GitHub token": re.compile(rb"(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,})"),
    "AWS access key": re.compile(rb"\bAKIA[0-9A-Z]{16}\b"),
    "personal home path": re.compile(rb"/(?:home|Users)/(?!(?:example|private-user|user|u)/)[A-Za-z0-9_.-]+/"),
    "Windows home path": re.compile(rb'[A-Z]:\\{1,2}users\\{1,2}[^\\/\x00-\x1f"<>|:*?]+', re.IGNORECASE),
}


def violations(path, data):
    if LOCAL_PATH.search(path):
        yield "local or sensitive file"
    for name, pattern in CONTENT_RULES.items():
        if pattern.search(data):
            yield name


def main():
    entries = subprocess.check_output(["git", "ls-files", "--stage", "-z"]).split(b"\0")
    failures = []
    with subprocess.Popen(["git", "cat-file", "--batch"], stdin=subprocess.PIPE, stdout=subprocess.PIPE) as blobs:
        for number, entry in enumerate(filter(None, entries), 1):
            metadata, raw_path = entry.split(b"\t", 1)
            mode, oid, stage = metadata.split()
            path = raw_path.decode("utf-8", "surrogateescape")
            if stage != b"0":
                failures.append((number, "unresolved index entry"))
                continue
            if mode == b"160000":
                failures.extend((number, reason) for reason in violations(path, b""))
                continue
            blobs.stdin.write(oid + b"\n")
            blobs.stdin.flush()
            header = blobs.stdout.readline().split()
            if len(header) != 3 or header[1] != b"blob":
                raise RuntimeError("Unable to read indexed blob")
            data = blobs.stdout.read(int(header[2]))
            if blobs.stdout.read(1) != b"\n":
                raise RuntimeError("Invalid indexed blob")
            failures.extend((number, reason) for reason in violations(path, data))
        blobs.stdin.close()
    for number, reason in failures:
        print(f"indexed file {number}: {reason}")
    if failures:
        return 1
    print("Repository hygiene check passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
