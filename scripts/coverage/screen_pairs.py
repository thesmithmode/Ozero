"""Check known paired screenshots in the full Android run or one Windows shard."""
import argparse
import fnmatch
import hashlib
import json
from pathlib import Path
import struct
import zlib


HERE = Path(__file__).resolve().parent


def shard_for(owner):
    groups = json.loads((HERE / "windows_shards.json").read_text(encoding="utf-8"))
    overrides = json.loads((HERE / "windows_shard_overrides.json").read_text(encoding="utf-8"))
    for shard, pattern in groups.items():
        if pattern and fnmatch.fnmatchcase(owner, pattern):
            return shard
    if owner in overrides:
        return overrides[owner]
    remainder = [shard for shard, pattern in groups.items() if not pattern]
    return remainder[hashlib.sha256(owner.replace(".", "/").encode("utf-8")).digest()[0] % len(remainder)]


def check_screens(root, pairs, platform, shard=None):
    errors = []
    for pair in pairs:
        if platform == "desktop" and shard is not None and shard_for(pair["desktop_class"]) != shard:
            continue
        path = root / pair["file"]
        try:
            with path.open("rb") as image:
                header = image.read(33)
            if (len(header) != 33 or header[:16] != b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR" or
                    zlib.crc32(header[12:29]) != struct.unpack(">I", header[29:33])[0]):
                raise ValueError("invalid PNG header")
            size = struct.unpack(">II", header[16:24])
            if size != (pair["width"], pair["height"]):
                raise ValueError(f"incorrect dimensions {size}")
        except (OSError, ValueError) as error:
            errors.append(f"{path}: {error}")
    return errors


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("platform", choices=("android", "desktop"))
    parser.add_argument("directory", type=Path)
    parser.add_argument("--shard")
    args = parser.parse_args()
    groups = json.loads((HERE / "windows_shards.json").read_text(encoding="utf-8"))
    if args.shard is not None and (args.platform != "desktop" or args.shard not in groups):
        parser.error("invalid Windows shard")
    pairs = json.loads((HERE / "screen_pairs.json").read_text(encoding="utf-8"))
    errors = check_screens(args.directory, pairs, args.platform, args.shard)
    if errors:
        raise SystemExit("\n".join(errors))


if __name__ == "__main__":
    main()
