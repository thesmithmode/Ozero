def deb_members(package_file):
    archive = package_file.read_bytes()
    if not archive.startswith(b"!<arch>\n"):
        raise AssertionError("Debian package is not an ar archive")
    members = []
    offset = 8
    while offset < len(archive):
        header = archive[offset:offset + 60]
        if len(header) != 60 or header[58:60] != b"`\n":
            raise AssertionError("Debian package contains a malformed ar member")
        name = header[:16].decode("ascii").strip().rstrip("/")
        size = int(header[48:58].decode("ascii").strip())
        members.append(name)
        offset += 60 + size + (size & 1)
    if offset != len(archive):
        raise AssertionError("Debian package contains a malformed ar member size")
    return members
