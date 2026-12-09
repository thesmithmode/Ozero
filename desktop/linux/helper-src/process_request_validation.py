def parse_loopback_host(value):
    if not isinstance(value, str) or len(value) > 45 or "%" in value or value != value.strip():
        raise HelperError("The HEV SOCKS endpoint is invalid")
    try:
        address = ipaddress.ip_address(value)
    except ValueError:
        raise HelperError("The HEV SOCKS endpoint is invalid") from None
    if not address.is_loopback:
        raise HelperError("The HEV SOCKS endpoint must use loopback")
    return address.compressed


def parse_hev_request(value):
    fields = {
        "version",
        "mode",
        "runtimeVersion",
        "runtimePlatform",
        "runtimeSha256",
        "interfaceName",
        "mtu",
        "ipv4Address",
        "ipv6Address",
        "socksHost",
        "socksPort",
        "udpMode",
        "fwmark",
    }
    credential_fields = {"socksUsername", "socksPassword"}
    if not isinstance(value, dict) or frozenset(value) not in {
        frozenset(fields),
        frozenset(fields | credential_fields),
    }:
        raise HelperError("HEV request schema is invalid")
    if type(value["version"]) is not int or value["version"] != PLAN_VERSION or value["mode"] != "hev":
        raise HelperError("HEV request version or mode is unsupported")
    if (
        value["runtimeVersion"] != HEV_VERSION
        or value["runtimePlatform"] != HEV_PLATFORM
        or not isinstance(value["runtimeSha256"], str)
        or re.fullmatch(r"[a-f0-9]{64}", value["runtimeSha256"]) is None
    ):
        raise HelperError("The HEV runtime identity is unsupported")
    interface_name = validate_interface_name(value["interfaceName"])
    mtu = value["mtu"]
    if type(mtu) is not int or not MIN_MTU <= mtu <= MAX_MTU:
        raise HelperError("HEV MTU is invalid")
    ipv4_raw = value["ipv4Address"]
    if not isinstance(ipv4_raw, str) or len(ipv4_raw) > 45 or ipv4_raw != ipv4_raw.strip() or "%" in ipv4_raw:
        raise HelperError("HEV IPv4 address is invalid")
    try:
        ipv4_address = ipaddress.IPv4Address(ipv4_raw)
    except (ipaddress.AddressValueError, TypeError):
        raise HelperError("HEV IPv4 address is invalid") from None
    if ipv4_address.is_unspecified or ipv4_address.is_multicast or ipv4_address.is_loopback:
        raise HelperError("HEV IPv4 address is invalid")
    ipv6_raw = value["ipv6Address"]
    if ipv6_raw is None:
        ipv6_address = None
    else:
        if not isinstance(ipv6_raw, str) or len(ipv6_raw) > 45 or ipv6_raw != ipv6_raw.strip() or "%" in ipv6_raw:
            raise HelperError("HEV IPv6 address is invalid")
        try:
            ipv6_address = ipaddress.IPv6Address(ipv6_raw)
        except (ipaddress.AddressValueError, TypeError):
            raise HelperError("HEV IPv6 address is invalid") from None
        if ipv6_address.is_unspecified or ipv6_address.is_multicast or ipv6_address.is_loopback:
            raise HelperError("HEV IPv6 address is invalid")
    proxy_host = parse_loopback_host(value["socksHost"])
    proxy_port = value["socksPort"]
    if type(proxy_port) is not int or not 1024 <= proxy_port <= 65535:
        raise HelperError("The HEV SOCKS port is invalid")
    udp_mode = value["udpMode"]
    if udp_mode not in {"tcp", "udp"}:
        raise HelperError("The HEV UDP mode is invalid")
    if type(value["fwmark"]) is not int or value["fwmark"] != FWMARK:
        raise HelperError("The HEV fwmark is unsupported")
    username = value.get("socksUsername")
    password = value.get("socksPassword")
    if (username is None) != (password is None):
        raise HelperError("HEV SOCKS authentication is incomplete")
    if username is not None:
        for credential in (username, password):
            if not isinstance(credential, str) or not credential:
                raise HelperError("HEV SOCKS authentication is invalid")
            try:
                encoded_credential = credential.encode("utf-8")
            except UnicodeEncodeError:
                raise HelperError("HEV SOCKS authentication is invalid") from None
            if len(encoded_credential) > 255 or any(
                ord(char) < 32 or 0x7F <= ord(char) <= 0x9F or ord(char) in {0x2028, 0x2029}
                for char in credential
            ):
                raise HelperError("HEV SOCKS authentication is invalid")
    request = {
        "version": PLAN_VERSION,
        "mode": "hev",
        "runtimeVersion": HEV_VERSION,
        "runtimePlatform": HEV_PLATFORM,
        "runtimeSha256": value["runtimeSha256"],
        "interfaceName": interface_name,
        "mtu": mtu,
        "ipv4Address": ipv4_address.compressed,
        "ipv6Address": None if ipv6_address is None else ipv6_address.compressed,
        "socksHost": proxy_host,
        "socksPort": proxy_port,
        "udpMode": udp_mode,
        "fwmark": FWMARK,
    }
    if username is not None:
        request["socksUsername"] = username
        request["socksPassword"] = password
    return request


BYEDPI_SHORT_OPTIONS = {
    "N": None, "X": None, "U": None, "G": None, "F": None, "S": None, "Y": None,
    "A": "auto_events", "a": "non_negative_integer", "b": "positive_integer",
    "c": "positive_integer", "d": "position", "e": "signed_integer",
    "f": "position", "g": "non_negative_integer", "H": "inline_hosts",
    "j": "inline_ipset", "K": "protocols", "l": "inline_fake_data",
    "L": "auto_mode", "M": "http_modifiers", "m": "non_negative_integer",
    "n": "domain", "o": "position", "q": "position", "Q": "fake_tls_modifier",
    "r": "position", "R": "round", "s": "position", "t": "positive_integer",
    "u": "non_negative_integer", "V": "port_range",
}
BYEDPI_LONG_OPTIONS = {
    "no-domain": BYEDPI_SHORT_OPTIONS["N"], "no-ipv6": BYEDPI_SHORT_OPTIONS["X"],
    "no-udp": BYEDPI_SHORT_OPTIONS["U"], "http-connect": BYEDPI_SHORT_OPTIONS["G"],
    "tfo": BYEDPI_SHORT_OPTIONS["F"], "md5sig": BYEDPI_SHORT_OPTIONS["S"],
    "drop-sack": BYEDPI_SHORT_OPTIONS["Y"], "udp-fake": BYEDPI_SHORT_OPTIONS["a"],
    "buf-size": BYEDPI_SHORT_OPTIONS["b"], "max-conn": BYEDPI_SHORT_OPTIONS["c"],
    "disorder": BYEDPI_SHORT_OPTIONS["d"], "oob-data": BYEDPI_SHORT_OPTIONS["e"],
    "fake": BYEDPI_SHORT_OPTIONS["f"], "def-ttl": BYEDPI_SHORT_OPTIONS["g"],
    "hosts": BYEDPI_SHORT_OPTIONS["H"], "ipset": BYEDPI_SHORT_OPTIONS["j"],
    "proto": BYEDPI_SHORT_OPTIONS["K"], "fake-data": BYEDPI_SHORT_OPTIONS["l"],
    "auto-mode": BYEDPI_SHORT_OPTIONS["L"], "mod-http": BYEDPI_SHORT_OPTIONS["M"],
    "tlsminor": BYEDPI_SHORT_OPTIONS["m"], "fake-sni": BYEDPI_SHORT_OPTIONS["n"],
    "oob": BYEDPI_SHORT_OPTIONS["o"], "disoob": BYEDPI_SHORT_OPTIONS["q"],
    "fake-tls-mod": BYEDPI_SHORT_OPTIONS["Q"], "tlsrec": BYEDPI_SHORT_OPTIONS["r"],
    "round": BYEDPI_SHORT_OPTIONS["R"], "split": BYEDPI_SHORT_OPTIONS["s"],
    "ttl": BYEDPI_SHORT_OPTIONS["t"], "cache-ttl": BYEDPI_SHORT_OPTIONS["u"],
    "pf": BYEDPI_SHORT_OPTIONS["V"], "auto": BYEDPI_SHORT_OPTIONS["A"],
}


def valid_bydpi_value(kind, value):
    if not isinstance(value, str) or not value or any(ord(character) < 0x20 or ord(character) > 0x7E for character in value):
        return False
    if kind in {"signed_integer", "non_negative_integer", "positive_integer"}:
        if re.fullmatch(r"[+-]?[0-9]+", value) is None:
            return False
        number = int(value)
        if not -(2 ** 31) <= number <= 2 ** 31 - 1:
            return False
        if kind == "signed_integer":
            return -128 <= number <= 255
        if kind == "non_negative_integer":
            return number >= 0
        return number > 0
    if kind == "position":
        return re.fullmatch(r"-?[0-9]+(?::[0-9]+:[0-9]+)?(?:\+[A-Za-z]+)?", value) is not None
    if kind == "round" or kind == "port_range":
        return re.fullmatch(r"[0-9]+(?:-[0-9]+)?", value) is not None
    if kind == "domain":
        if len(value) > 253 or value.startswith(".") or value.endswith("."):
            return False
        return all(
            1 <= len(label) <= 63
            and not label.startswith("-")
            and not label.endswith("-")
            and re.fullmatch(r"[A-Za-z0-9-]+", label) is not None
            for label in value.split(".")
        )
    if kind == "auto_events":
        return all(character in "trs,nc" for character in value)
    if kind == "protocols":
        return all(character in "thui," for character in value)
    if kind == "http_modifiers":
        return all(character in "hdr," for character in value)
    if kind == "inline_fake_data":
        return value.startswith(":") and len(value) > 1 and all(
            0x21 <= ord(character) <= 0x7E for character in value[1:]
        )
    if kind == "inline_hosts":
        return value.startswith(":") and len(value) > 1 and all(
            character.isascii() and (character.isalnum() or character in ".- ")
            for character in value[1:]
        )
    if kind == "inline_ipset":
        return value.startswith(":") and len(value) > 1 and all(
            character.isascii() and (character.isalnum() or character in ".,:/")
            for character in value[1:]
        )
    if kind == "fake_tls_modifier":
        return value == "r"
    if kind == "auto_mode":
        return len(value) == 1 and value in "0123"
    return False


def validate_bydpi_arguments(value):
    if not isinstance(value, list) or len(value) > 256:
        raise HelperError("ByeDPI arguments are invalid")
    if any(not isinstance(token, str) for token in value) or sum(map(len, value)) > 16384:
        raise HelperError("ByeDPI arguments are invalid")

    index = 0
    while index < len(value):
        token = value[index]
        if not token or any(ord(character) < 0x20 or ord(character) > 0x7E for character in token):
            raise HelperError("ByeDPI arguments are invalid")
        if token.startswith("--"):
            name, separator, attached = token[2:].partition("=")
            if name not in BYEDPI_LONG_OPTIONS:
                raise HelperError("ByeDPI arguments are unsupported")
            kind = BYEDPI_LONG_OPTIONS[name]
            if separator:
                if kind is None or not valid_bydpi_value(kind, attached):
                    raise HelperError("ByeDPI argument value is invalid")
            elif kind is not None:
                index += 1
                if index >= len(value) or not valid_bydpi_value(kind, value[index]):
                    raise HelperError("ByeDPI argument value is invalid")
        else:
            if not token.startswith("-") or len(token) < 2:
                raise HelperError("ByeDPI arguments are unsupported")
            kind = BYEDPI_SHORT_OPTIONS.get(token[1], "unsupported")
            if kind == "unsupported":
                raise HelperError("ByeDPI arguments are unsupported")
            attached = token[2:]
            if attached:
                if kind is None or not valid_bydpi_value(kind, attached):
                    raise HelperError("ByeDPI argument value is invalid")
            elif kind is not None:
                index += 1
                if index >= len(value) or not valid_bydpi_value(kind, value[index]):
                    raise HelperError("ByeDPI argument value is invalid")
        index += 1
    return list(value)


def parse_bydpi_request(value):
    fields = {
        "version", "mode", "runtimeVersion", "sourceCommit", "patchSha256",
        "socketMark", "listenPort", "arguments",
    }
    if not isinstance(value, dict) or set(value) != fields:
        raise HelperError("ByeDPI request schema is invalid")
    if (
        type(value["version"]) is not int
        or value["version"] != PLAN_VERSION
        or value["mode"] != "byedpi"
        or value["runtimeVersion"] != BYEDPI_VERSION
        or value["sourceCommit"] != BYEDPI_SOURCE_COMMIT
        or value["patchSha256"] != BYEDPI_PATCH_SHA256
        or type(value["socketMark"]) is not int
        or value["socketMark"] != FWMARK
    ):
        raise HelperError("ByeDPI request version, runtime, or mark is unsupported")
    port = value["listenPort"]
    if type(port) is not int or not 1024 <= port <= 65535:
        raise HelperError("ByeDPI listen port is invalid")
    return {
        "version": PLAN_VERSION,
        "mode": "byedpi",
        "runtimeVersion": BYEDPI_VERSION,
        "sourceCommit": BYEDPI_SOURCE_COMMIT,
        "patchSha256": BYEDPI_PATCH_SHA256,
        "socketMark": FWMARK,
        "listenPort": port,
        "arguments": validate_bydpi_arguments(value["arguments"]),
    }
