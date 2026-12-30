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


def validate_hev_runtime(value):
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


def parse_hev_address(raw, address_type, error):
    if not isinstance(raw, str) or len(raw) > 45 or raw != raw.strip() or "%" in raw:
        raise HelperError(error)
    try:
        address = address_type(raw)
    except (ipaddress.AddressValueError, TypeError):
        raise HelperError(error) from None
    if address.is_unspecified or address.is_multicast or address.is_loopback:
        raise HelperError(error)
    return address.compressed


def validate_hev_proxy(value):
    proxy_host = parse_loopback_host(value["socksHost"])
    proxy_port = value["socksPort"]
    if type(proxy_port) is not int or not 1024 <= proxy_port <= 65535:
        raise HelperError("The HEV SOCKS port is invalid")
    udp_mode = value["udpMode"]
    if udp_mode not in {"tcp", "udp"}:
        raise HelperError("The HEV UDP mode is invalid")
    if type(value["fwmark"]) is not int or value["fwmark"] != FWMARK:
        raise HelperError("The HEV fwmark is unsupported")
    return {"socksHost": proxy_host, "socksPort": proxy_port, "udpMode": udp_mode, "fwmark": FWMARK}


def validate_hev_credentials(value):
    username = value.get("socksUsername")
    password = value.get("socksPassword")
    if (username is None) != (password is None):
        raise HelperError("HEV SOCKS authentication is incomplete")
    if username is None:
        return {}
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
    return {"socksUsername": username, "socksPassword": password}


def parse_hev_request(value):
    validate_hev_runtime(value)
    interface_name = validate_interface_name(value["interfaceName"])
    mtu = value["mtu"]
    if type(mtu) is not int or not MIN_MTU <= mtu <= MAX_MTU:
        raise HelperError("HEV MTU is invalid")
    ipv4_address = parse_hev_address(value["ipv4Address"], ipaddress.IPv4Address, "HEV IPv4 address is invalid")
    ipv6_raw = value["ipv6Address"]
    ipv6_address = (None if ipv6_raw is None else
                    parse_hev_address(ipv6_raw, ipaddress.IPv6Address, "HEV IPv6 address is invalid"))
    return {
        "version": PLAN_VERSION,
        "mode": "hev",
        "runtimeVersion": HEV_VERSION,
        "runtimePlatform": HEV_PLATFORM,
        "runtimeSha256": value["runtimeSha256"],
        "interfaceName": interface_name,
        "mtu": mtu,
        "ipv4Address": ipv4_address,
        "ipv6Address": ipv6_address,
        **validate_hev_proxy(value),
        **validate_hev_credentials(value),
    }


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


def is_bydpi_printable(value):
    return bool(value) and all(0x20 <= ord(character) <= 0x7E for character in value)


def valid_bydpi_number(kind, value):
    if re.fullmatch(r"[+-]?[0-9]+", value) is None:
        return False
    number = int(value)
    minimum, maximum = {
        "signed_integer": (-128, 255),
        "non_negative_integer": (0, 2 ** 31 - 1),
        "positive_integer": (1, 2 ** 31 - 1),
    }[kind]
    return minimum <= number <= maximum


def valid_bydpi_domain(value):
    if len(value) > 253 or value.startswith(".") or value.endswith("."):
        return False
    return all(
        1 <= len(label) <= 63
        and not label.startswith("-")
        and not label.endswith("-")
        and re.fullmatch(r"[A-Za-z0-9-]+", label) is not None
        for label in value.split(".")
    )


def valid_bydpi_inline_value(kind, value):
    if not value.startswith(":") or len(value) <= 1:
        return False
    data = value[1:]
    if kind == "inline_fake_data":
        return all(0x21 <= ord(character) <= 0x7E for character in data)
    punctuation = ".- " if kind == "inline_hosts" else ".,:/"
    return all(character.isascii() and (character.isalnum() or character in punctuation) for character in data)


def valid_bydpi_value(kind, value):
    if not isinstance(value, str) or not is_bydpi_printable(value):
        return False
    if kind in {"signed_integer", "non_negative_integer", "positive_integer"}:
        return valid_bydpi_number(kind, value)
    if kind == "position":
        return re.fullmatch(r"-?[0-9]+(?::[0-9]+:[0-9]+)?(?:\+[A-Za-z]+)?", value) is not None
    if kind in {"round", "port_range"}:
        return re.fullmatch(r"[0-9]+(?:-[0-9]+)?", value) is not None
    if kind == "domain":
        return valid_bydpi_domain(value)
    if kind in {"inline_fake_data", "inline_hosts", "inline_ipset"}:
        return valid_bydpi_inline_value(kind, value)
    if kind == "fake_tls_modifier":
        return value == "r"
    if kind == "auto_mode":
        return len(value) == 1 and value in "0123"
    alphabet = {"auto_events": "trs,nc", "protocols": "thui,", "http_modifiers": "hdr,"}.get(kind, "")
    return all(character in alphabet for character in value)


def parse_bydpi_option(token):
    if token.startswith("--"):
        name, separator, attached = token[2:].partition("=")
        if name not in BYEDPI_LONG_OPTIONS:
            raise HelperError("ByeDPI arguments are unsupported")
        return BYEDPI_LONG_OPTIONS[name], attached if separator else None
    if not token.startswith("-") or len(token) < 2 or token[1] not in BYEDPI_SHORT_OPTIONS:
        raise HelperError("ByeDPI arguments are unsupported")
    return BYEDPI_SHORT_OPTIONS[token[1]], token[2:] or None


def validate_bydpi_option(value, index):
    token = value[index]
    if not is_bydpi_printable(token):
        raise HelperError("ByeDPI arguments are invalid")
    kind, attached = parse_bydpi_option(token)
    if attached is not None:
        if kind is None or not valid_bydpi_value(kind, attached):
            raise HelperError("ByeDPI argument value is invalid")
    elif kind is not None:
        index += 1
        if index >= len(value) or not valid_bydpi_value(kind, value[index]):
            raise HelperError("ByeDPI argument value is invalid")
    return index + 1


def validate_bydpi_arguments(value):
    if not isinstance(value, list) or len(value) > 256:
        raise HelperError("ByeDPI arguments are invalid")
    if any(not isinstance(token, str) for token in value) or sum(map(len, value)) > 16384:
        raise HelperError("ByeDPI arguments are invalid")

    index = 0
    while index < len(value):
        index = validate_bydpi_option(value, index)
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
