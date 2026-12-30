def validate_warp_request_identity(value):
    fields = {
        "version",
        "mode",
        "runtimeCommit",
        "interfaceName",
        "addresses",
        "mtu",
        "fwmark",
        "tunnelRoutes",
        "bypassRoutes",
        "dnsServers",
        "profile",
    }
    optional_fields = {"egressOnly", "consentHandover", "policyGroupId", "handoverIdentity", "peerEndpoints"}
    if not isinstance(value, dict) or not fields.issubset(value) or not set(value).issubset(fields | optional_fields):
        raise HelperError("WARP request schema is invalid")
    egress_only = value.get("egressOnly", False)
    consent_handover = value.get("consentHandover", False)
    if (
        type(value["version"]) is not int
        or value["version"] != PLAN_VERSION
        or value["mode"] != "warp"
        or value["runtimeCommit"] != AWG_GO_COMMIT
        or type(egress_only) is not bool
        or type(consent_handover) is not bool
    ):
        raise HelperError("WARP runtime identity is unsupported")
    group_id = validate_uuid(value["policyGroupId"]) if "policyGroupId" in value else None
    if group_id is not None and not egress_only:
        raise HelperError("A policy group requires an egress-only WARP lease")
    return egress_only, consent_handover, group_id


def validate_warp_request_plan(value, egress_only, consent_handover):
    route_value = {
        "version": value["version"],
        "mode": "routes",
        "interfaceName": value["interfaceName"],
        "addresses": value["addresses"],
        "mtu": value["mtu"],
        "fwmark": value["fwmark"],
        "tunnelRoutes": value["tunnelRoutes"],
        "bypassRoutes": value["bypassRoutes"],
        "egressOnly": egress_only,
        "consentHandover": consent_handover,
        **({"handoverIdentity": value["handoverIdentity"]} if "handoverIdentity" in value else {}),
    }
    return validate_routes_request(route_value, allow_egress_only=True)


def validate_warp_request_dns(raw_servers):
    raw_dns = require_list(raw_servers, 1, 8, "WARP DNS server list is invalid")
    dns_servers = []
    seen_dns = set()
    for raw in raw_dns:
        if not isinstance(raw, str) or raw != raw.strip() or "%" in raw:
            raise HelperError("WARP DNS server is invalid")
        try:
            address = ipaddress.ip_address(raw)
        except ValueError:
            raise HelperError("WARP DNS server is invalid") from None
        if address.is_unspecified or address.is_multicast:
            raise HelperError("WARP DNS server is invalid")
        canonical = address.compressed
        if canonical in seen_dns:
            raise HelperError("WARP DNS server list contains duplicates")
        seen_dns.add(canonical)
        dns_servers.append(canonical)
    return dns_servers


def validate_warp_request(value):
    egress_only, consent_handover, group_id = validate_warp_request_identity(value)
    plan = validate_warp_request_plan(value, egress_only, consent_handover)
    dns_servers = validate_warp_request_dns(value["dnsServers"])
    raw_profile = value["profile"]
    if not isinstance(raw_profile, str) or not raw_profile or len(raw_profile.encode("utf-8")) > 65536:
        raise HelperError("WARP profile input is invalid")
    runtime_config, egress_families = parse_warp_profile(raw_profile, plan, dns_servers)
    peer_endpoints = (validate_warp_peer_endpoints(value["peerEndpoints"], runtime_config, plan)
                      if "peerEndpoints" in value else [])
    return {
        "version": PLAN_VERSION,
        "mode": "warp",
        "runtimeCommit": AWG_GO_COMMIT,
        "interfaceName": plan["interfaceName"],
        "plan": plan,
        "dnsServers": dns_servers,
        "profile": runtime_config,
        **({"peerEndpoints": peer_endpoints} if peer_endpoints else {}),
        "egressOnly": egress_only,
        **({"egressFamilies": egress_families} if egress_only else {}),
        "consentHandover": plan["consentHandover"],
        **({"handoverIdentity": plan["handoverIdentity"]} if "handoverIdentity" in plan else {}),
        **({"policyGroupId": group_id} if group_id is not None else {}),
    }


def validate_warp_peer_endpoints(raw, profile, plan):
    endpoints = require_list(raw, 2, 4, "WARP peer endpoints are invalid")
    original = next(line.removeprefix("Endpoint = ") for line in profile.splitlines()
                    if line.startswith("Endpoint = "))
    first_host, first_port = parse_numeric_endpoint(original)
    result = []
    seen = set()
    for endpoint in endpoints:
        host, port = parse_numeric_endpoint(endpoint)
        route = ipaddress.ip_network(f"{host.compressed}/{host.max_prefixlen}").with_prefixlen
        if port != first_port or route not in plan["bypassRoutes"] or (host, port) in seen:
            raise HelperError("WARP peer endpoints are invalid")
        seen.add((host, port))
        formatted = f"[{host.compressed}]:{port}" if host.version == 6 else f"{host.compressed}:{port}"
        result.append(formatted)
    if parse_numeric_endpoint(result[0]) != (first_host, first_port):
        raise HelperError("WARP peer endpoints are invalid")
    return result


WARP_AWG_LABELS = {
    "jc": "Jc", "jmin": "Jmin", "jmax": "Jmax", "s1": "S1", "s2": "S2", "s3": "S3", "s4": "S4",
    "h1": "H1", "h2": "H2", "h3": "H3", "h4": "H4", "i1": "I1", "i2": "I2", "i3": "I3",
    "i4": "I4", "i5": "I5",
}


def parse_warp_profile_setting(line, fields, allowed):
    key, raw_value = line.split("=", 1)
    key = key.strip().lower()
    parsed_value = raw_value.strip()
    if key not in allowed or key in fields or not parsed_value:
        raise HelperError("WARP profile contains an unsupported or duplicate setting")
    if any(ord(character) < 0x20 or ord(character) == 0x7f for character in parsed_value):
        raise HelperError("WARP profile contains invalid control characters")
    fields[key] = parsed_value


def parse_warp_profile_sections(raw_profile):
    allowed = {
        "interface": {"privatekey", "address", "dns", "mtu"} | set(WARP_AWG_LABELS),
        "peer": {"publickey", "allowedips", "endpoint", "persistentkeepalive"},
    }
    sections = {"interface": {}, "peer": {}}
    current = None
    seen_sections = set()
    for raw_line in raw_profile.splitlines():
        if len(raw_line) > 4096:
            raise HelperError("WARP profile contains an oversized line")
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith(";"):
            continue
        if line.startswith("[") and line.endswith("]"):
            section = line[1:-1].strip().lower()
            if section not in sections or section in seen_sections:
                raise HelperError("WARP profile contains an unsupported section")
            current = section
            seen_sections.add(section)
            continue
        if current is None or "=" not in line:
            raise HelperError("WARP profile syntax is invalid")
        parse_warp_profile_setting(line, sections[current], allowed[current])
    if seen_sections != {"interface", "peer"}:
        raise HelperError("WARP profile must contain one Interface and one Peer section")
    return sections


def validate_warp_profile_interface(interface, plan, dns_servers):
    addresses = split_csv(interface.get("address", ""), "WARP addresses")
    canonical_addresses = [parse_address(address).with_prefixlen for address in addresses]
    if canonical_addresses != plan["addresses"]:
        raise HelperError("WARP profile addresses do not match the route request")
    profile_mtu = parse_decimal(interface.get("mtu"), MIN_MTU, MAX_MTU, "WARP MTU is invalid")
    if profile_mtu != plan["mtu"]:
        raise HelperError("WARP profile MTU does not match the route request")
    profile_dns = []
    for raw_dns in split_csv(interface.get("dns", ""), "WARP DNS servers"):
        try:
            address = ipaddress.ip_address(raw_dns)
        except ValueError:
            raise HelperError("WARP DNS server is invalid") from None
        profile_dns.append(address.compressed)
    if profile_dns != dns_servers:
        raise HelperError("WARP profile DNS servers do not match the route request")


def warp_profile_egress_families(plan, expected_routes):
    address_families = {ipaddress.ip_interface(address).version for address in plan["addresses"]}
    egress_families = []
    for family, full_routes in ((4, {"0.0.0.0/1", "128.0.0.0/1"}), (6, {"::/1", "8000::/1"})):
        if family in address_families and full_routes.issubset(expected_routes):
            egress_families.append(family)
    if not egress_families:
        raise HelperError("Egress-only WARP requires full IPv4 or IPv6 peer routes with a matching tunnel address")
    return egress_families


def validate_warp_profile_routes(peer, plan):
    allowed_ips = split_csv(peer.get("allowedips", ""), "WARP allowed routes")
    canonical_allowed = [parse_network(route).with_prefixlen for route in allowed_ips]
    expected_routes = set()
    for route in canonical_allowed:
        if route == "0.0.0.0/0":
            expected_routes.update(("0.0.0.0/1", "128.0.0.0/1"))
        elif route == "::/0":
            expected_routes.update(("::/1", "8000::/1"))
        else:
            expected_routes.add(route)
    if plan["egressOnly"]:
        return canonical_allowed, warp_profile_egress_families(plan, expected_routes)
    if set(plan["tunnelRoutes"]) != expected_routes:
        raise HelperError("WARP allowed routes do not match the route request")
    return canonical_allowed, []


def validate_warp_awg_parameter(key, raw_value):
    if key.startswith("h"):
        parse_decimal(raw_value, 1, 0xFFFFFFFF, "WARP AWG header is invalid")
    elif raw_value.startswith("<b 0x") and raw_value.endswith(">"):
        payload = raw_value[5:-1]
        if len(payload) < 2 or len(payload) > 4096 or len(payload) % 2 or re.fullmatch(r"[0-9a-fA-F]+", payload) is None:
            raise HelperError("WARP AWG payload is invalid")
    else:
        max_value = 128 if key == "jc" else 1500
        parse_decimal(raw_value, 0, max_value, "WARP AWG parameter is invalid")


def warp_awg_lines(interface):
    lines = []
    for key, label in WARP_AWG_LABELS.items():
        raw_value = interface.get(key)
        if raw_value is None:
            continue
        validate_warp_awg_parameter(key, raw_value)
        lines.append(label + " = " + raw_value)
    if int(interface.get("jmin", "0")) > int(interface.get("jmax", "1500")):
        raise HelperError("WARP Jmin must not exceed Jmax")
    return lines


def parse_warp_profile(raw_profile, plan, dns_servers):
    sections = parse_warp_profile_sections(raw_profile)
    interface = sections["interface"]
    peer = sections["peer"]
    if not valid_wg_key(interface.get("privatekey")) or not valid_wg_key(peer.get("publickey")):
        raise HelperError("WARP profile key material is invalid")
    validate_warp_profile_interface(interface, plan, dns_servers)
    canonical_allowed, egress_families = validate_warp_profile_routes(peer, plan)
    endpoint = peer.get("endpoint", "")
    endpoint_host, endpoint_port = parse_numeric_endpoint(endpoint)
    keepalive = parse_decimal(peer.get("persistentkeepalive", "0"), 0, 65535, "WARP keepalive is invalid")
    output = ["[Interface]", "PrivateKey = " + interface["privatekey"], "FwMark = " + str(FWMARK)]
    output.extend(warp_awg_lines(interface))
    if endpoint_host.version == 6:
        endpoint_value = "[" + endpoint_host.compressed + "]:" + str(endpoint_port)
    else:
        endpoint_value = endpoint_host.compressed + ":" + str(endpoint_port)
    output.extend(("", "[Peer]", "PublicKey = " + peer["publickey"]))
    output.append("AllowedIPs = " + ", ".join(canonical_allowed))
    output.append("Endpoint = " + endpoint_value)
    output.append("PersistentKeepalive = " + str(keepalive))
    return "\n".join(output) + "\n", egress_families


def valid_wg_key(value):
    if not isinstance(value, str) or len(value) > 128:
        return False
    try:
        decoded = base64.b64decode(value, validate=True)
    except (ValueError, binascii.Error):
        return False
    return len(decoded) == 32


def split_csv(value, label):
    if not isinstance(value, str) or not value:
        raise HelperError(label + " are missing")
    items = [item.strip() for item in value.split(",")]
    if not items or any(not item or len(item) > 128 for item in items) or len(items) > MAX_ROUTES:
        raise HelperError(label + " are invalid")
    return items


def parse_decimal(value, minimum, maximum, message):
    if not isinstance(value, str) or re.fullmatch(r"0|[1-9][0-9]{0,10}", value) is None:
        raise HelperError(message)
    number = int(value)
    if not minimum <= number <= maximum:
        raise HelperError(message)
    return number


def parse_numeric_endpoint(value):
    if not isinstance(value, str) or len(value) > 128 or "%" in value:
        raise HelperError("WARP peer endpoint is invalid")
    if value.startswith("["):
        closing = value.find("]")
        if closing <= 1 or value[closing + 1:closing + 2] != ":":
            raise HelperError("WARP peer endpoint is invalid")
        host = value[1:closing]
        raw_port = value[closing + 2:]
    else:
        if value.count(":") != 1:
            raise HelperError("WARP peer endpoint must be a resolved numeric address")
        host, raw_port = value.rsplit(":", 1)
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        raise HelperError("WARP peer endpoint must be a resolved numeric address") from None
    if (
        address.is_unspecified
        or address.is_multicast
        or address.is_loopback
        or address.is_link_local
        or (address.version == 4 and str(address) == "255.255.255.255")
    ):
        raise HelperError("WARP peer endpoint must be a usable unicast address")
    port = parse_decimal(raw_port, 1, 65535, "WARP peer endpoint port is invalid")
    return address, port
