def require_exact_keys(value, keys, message):
    if not isinstance(value, dict) or set(value) != set(keys):
        raise HelperError(message)
    return value


def require_singbox_tag(value):
    if not isinstance(value, str) or SINGBOX_TAG_PATTERN.fullmatch(value) is None:
        raise HelperError("sing-box policy tag is invalid")
    return value


def validate_singbox_match_values(field, values):
    if field == "ip_is_private":
        if values is not True:
            raise HelperError("sing-box policy private-network rule is invalid")
        return
    if field in SINGBOX_INTEGER_MATCH_FIELDS:
        validate_singbox_integer_matches(field, values)
        return
    validate_singbox_named_match_values(field, values)
    if not isinstance(values, list) or not values or len(values) > SINGBOX_MAX_MATCH_VALUES:
        raise HelperError("sing-box policy match list is invalid")
    validate_singbox_string_matches(field, values)


def validate_singbox_named_match_values(field, values):
    if field == "network" and (not isinstance(values, list) or not set(values) <= {"tcp", "udp"} or not values):
        raise HelperError("sing-box policy network rule is invalid")
    if field == "protocol" and (not isinstance(values, list) or not set(values) <= SINGBOX_SNIFF_PROTOCOLS or not values):
        raise HelperError("sing-box policy protocol rule is invalid")


def validate_singbox_string_matches(field, values):
    for item in values:
        if not isinstance(item, str) or not item or len(item) > 4096 or "\x00" in item:
            raise HelperError("sing-box policy match value is invalid")
        if field == "ip_cidr":
            try:
                ipaddress.ip_network(item, strict=False)
            except ValueError:
                raise HelperError("sing-box policy IP rule is invalid") from None


def validate_singbox_integer_matches(field, values):
    if (
        not isinstance(values, list)
        or not values
        or len(values) > SINGBOX_MAX_MATCH_VALUES
        or any(type(item) is not int or not 0 <= item <= SINGBOX_INTEGER_MATCH_FIELDS[field] for item in values)
    ):
        raise HelperError("sing-box policy numeric match list is invalid")


def validate_singbox_rule_set_path(path):
    """Rule-sets come from the root-owned package directory or the caller's own Ozero cache.

    Caller-owned files are never opened by sing-box directly: the helper copies them into sealed
    memfds at start (materialize_singbox_rule_sets), so a network-admin process never reads a
    caller-writable path.
    """
    if (
        not isinstance(path, str)
        or len(path) > 4096
        or not path.startswith("/")
        or not path.endswith(".srs")
        or os.path.normpath(path) != path
        or any(ord(character) < 0x20 or ord(character) == 0x7F for character in path)
    ):
        raise HelperError("sing-box rule-set path is invalid")
    name = os.path.basename(path)
    if SINGBOX_RULE_SET_FILE_PATTERN.fullmatch(name) is None:
        raise HelperError("sing-box rule-set file name is invalid")
    if os.path.dirname(path) == SINGBOX_BUNDLED_RULE_SET_DIRECTORY:
        return
    if not os.path.dirname(path).endswith(SINGBOX_USER_RULE_SET_SUFFIX):
        raise HelperError("sing-box rule-set must be packaged or in the Ozero cache")


def validate_singbox_rule_sets(rule_sets):
    if not isinstance(rule_sets, list) or len(rule_sets) > SINGBOX_MAX_RULE_SETS:
        raise HelperError("sing-box rule-set list is invalid")
    tags = set()
    for rule_set in rule_sets:
        require_exact_keys(rule_set, {"type", "tag", "format", "path"}, "sing-box rule-set is invalid")
        if rule_set["type"] != "local" or rule_set["format"] != "binary":
            raise HelperError("sing-box rule-set must be a local binary file")
        tag = require_singbox_tag(rule_set["tag"])
        if tag in tags:
            raise HelperError("sing-box rule-set tag is duplicated")
        validate_singbox_rule_set_path(rule_set["path"])
        tags.add(tag)
    return tags


def validate_singbox_rule_set_references(values, rule_set_tags):
    if (
        not isinstance(values, list)
        or not values
        or len(values) > SINGBOX_MAX_RULE_SETS
        or any(not isinstance(tag, str) or tag not in rule_set_tags for tag in values)
    ):
        raise HelperError("sing-box rule references an unknown rule-set")


def validate_singbox_dns_server(server, dial_fields):
    """Accept only the generated UDP resolver or an explicitly supported HTTPS resolver."""
    if not isinstance(server, dict):
        raise HelperError("sing-box policy DNS server is invalid")
    base = {"type", "tag", "server", "server_port"} | dial_fields
    if server.get("type") == "udp":
        require_exact_keys(server, base, "sing-box policy DNS server is invalid")
        if (not isinstance(server["server"], str) or server["server"] not in SINGBOX_REAL_DNS_SERVERS
                or type(server["server_port"]) is not int or server["server_port"] != 53):
            raise HelperError("sing-box policy DNS server is invalid")
        return None
    return validate_singbox_https_dns_server(server, base)


def validate_singbox_https_dns_server(server, base):
    require_exact_keys(server, base | {"path", "tls"}, "sing-box policy DNS server is invalid")
    providers = {
        "1.1.1.1": "cloudflare-dns.com",
        "8.8.8.8": "dns.google",
        "9.9.9.9": "dns.quad9.net",
        "94.140.14.14": "dns.adguard-dns.com",
    }
    name = providers.get(server["server"]) if isinstance(server["server"], str) else None
    tls = server["tls"]
    if (server["type"] != "https" or name is None
            or type(server["server_port"]) is not int or server["server_port"] != 443
            or server["path"] != "/dns-query" or not isinstance(tls, dict)
            or set(tls) != {"enabled", "server_name"} or tls["enabled"] is not True
            or tls["server_name"] != name):
        raise HelperError("sing-box policy DNS server is invalid")
    return name


def validate_singbox_logical_rule(rule, allowed_fields, rule_set_tags):
    if rule.get("type") != "logical" or rule.get("mode") != "and":
        raise HelperError("sing-box logical rule is invalid")
    children = rule.get("rules")
    if not isinstance(children, list) or not 2 <= len(children) <= len(allowed_fields):
        raise HelperError("sing-box logical rule is invalid")
    for child in children:
        if not isinstance(child, dict) or not child or not set(child) <= allowed_fields:
            raise HelperError("sing-box logical rule is invalid")
        for field in child:
            if field == "rule_set":
                validate_singbox_rule_set_references(child[field], rule_set_tags)
            else:
                validate_singbox_match_values(field, child[field])


def validate_singbox_dns_rules(rules, fakeip_tag, direct_dns_tag, rule_set_tags):
    """Split DNS: domain predicates choose FakeIP or the direct resolver; the last rule is a catch-all."""
    if not isinstance(rules, list) or not rules or len(rules) > SINGBOX_MAX_ROUTE_RULES:
        raise HelperError("sing-box policy DNS rules are invalid")
    for index, rule in enumerate(rules):
        if (not isinstance(rule, dict) or rule.get("action") != "route"
                or not isinstance(rule.get("server"), str) or rule["server"] not in {fakeip_tag, direct_dns_tag}):
            raise HelperError("sing-box policy DNS rule is invalid")
        predicates = set(rule) - {"action", "server"}
        if index == len(rules) - 1:
            if predicates:
                raise HelperError("sing-box policy DNS rules must end with a catch-all")
            continue
        if predicates == {"type", "mode", "rules"}:
            validate_singbox_logical_dns_rule(rule, rule_set_tags)
            continue
        validate_singbox_dns_predicate(rule, predicates, rule_set_tags)


def validate_singbox_dns_predicate(rule, predicates, rule_set_tags):
    if len(predicates) != 1 or not predicates <= SINGBOX_DNS_MATCH_FIELDS:
        raise HelperError("sing-box policy DNS rule is unsupported")
    for field in predicates:
        if field == "rule_set":
            validate_singbox_rule_set_references(rule[field], rule_set_tags)
        else:
            validate_singbox_match_values(field, rule[field])


def validate_singbox_logical_dns_rule(rule, rule_set_tags):
    validate_singbox_logical_rule(rule, SINGBOX_DNS_MATCH_FIELDS, rule_set_tags)
    # Multiple domain fields in a default rule are ORed, broadening a direct-DNS match.
    children = rule["rules"]
    if any(len(child) != 1 for child in children) or len({next(iter(child)) for child in children}) != len(children):
        raise HelperError("sing-box logical DNS rule is invalid")


def materialize_policy_direct_mark(config):
    """Mark only validated direct traffic; never mark a protected engine or Bridge.

    This runs on the helper-owned copy after request validation. The caller
    cannot supply routing marks: the request validator requires exact fields.
    """
    for outbound in config.get("outbounds", []):
        if isinstance(outbound, dict) and outbound.get("type") == "direct":
            outbound["routing_mark"] = FWMARK
    servers = config.get("dns", {}).get("servers", [])
    if len(servers) == 3:
        direct_dns = servers[2]
        if isinstance(direct_dns, dict) and "detour" not in direct_dns and "bind_interface" not in direct_dns:
            direct_dns["routing_mark"] = FWMARK


def materialize_singbox_rule_sets(config_json, uid, fingerprints=None):
    """Copy caller-owned rule-sets into sealed memfds and point the config at /dev/fd/N.

    Returns (config_json, descriptors). Only regular files owned by the caller, at most
    SINGBOX_MAX_RULE_SET_BYTES and starting with the SRS magic are accepted; packaged files
    stay on their root-owned path.
    """
    config = json.loads(config_json)
    materialize_policy_direct_mark(config)
    if fingerprints is not None:
        # Include the effective DNS configuration, without generated memfd numbers.
        fingerprints.append(hashlib.sha256(serialize_json(config)).hexdigest())
    rule_sets = config.get("route", {}).get("rule_set", [])
    descriptors = []
    total_bytes = 0
    try:
        for rule_set in rule_sets:
            path = rule_set["path"]
            if os.path.dirname(path) == SINGBOX_BUNDLED_RULE_SET_DIRECTORY:
                fingerprint_packaged_singbox_rule_set(path, fingerprints)
                continue
            data = read_cached_singbox_rule_set(path, uid, total_bytes)
            total_bytes += len(data)
            if fingerprints is not None:
                # This is the exact byte buffer copied to the sealed descriptor.
                fingerprints.append(hashlib.sha256(data).hexdigest())
            descriptor = os.memfd_create("ozero-singbox-rule-set", os.MFD_CLOEXEC | os.MFD_ALLOW_SEALING)
            descriptors.append(descriptor)
            view = memoryview(data)
            while view:
                view = view[os.write(descriptor, view):]
            fcntl.fcntl(
                descriptor,
                fcntl.F_ADD_SEALS,
                fcntl.F_SEAL_SEAL | fcntl.F_SEAL_SHRINK | fcntl.F_SEAL_GROW | fcntl.F_SEAL_WRITE,
            )
            os.lseek(descriptor, 0, os.SEEK_SET)
            os.set_inheritable(descriptor, True)
            rule_set["path"] = "/dev/fd/" + str(descriptor)
    except BaseException:
        for descriptor in descriptors:
            os.close(descriptor)
        raise
    return json.dumps(config, separators=(",", ":"), sort_keys=True), descriptors


def fingerprint_packaged_singbox_rule_set(path, fingerprints):
    if fingerprints is not None:
        try:
            for directory in ("/usr/lib", "/usr/lib/ozero", SINGBOX_BUNDLED_RULE_SET_DIRECTORY):
                validate_root_directory(directory)
            fingerprints.append(file_sha256(path))
        except HelperError:
            raise HelperError("A packaged sing-box rule-set could not be verified") from None


def read_cached_singbox_rule_set(path, uid, total_bytes):
    try:
        source = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    except OSError:
        raise HelperError("A cached sing-box rule-set could not be opened") from None
    try:
        status = os.fstat(source)
        if not stat.S_ISREG(status.st_mode) or status.st_uid != uid:
            raise HelperError("A cached sing-box rule-set is not a file of this user")
        limit = min(SINGBOX_MAX_RULE_SET_BYTES, SINGBOX_MAX_RULE_SETS_TOTAL_BYTES - total_bytes)
        if status.st_size > limit:
            raise HelperError("A cached sing-box rule-set exceeds the size limit")
        data = bytearray()
        while len(data) <= limit:
            chunk = os.read(source, min(65536, limit + 1 - len(data)))
            if not chunk:
                break
            data.extend(chunk)
    finally:
        os.close(source)
    if len(data) > limit or not data.startswith(b"SRS"):
        raise HelperError("A cached sing-box rule-set is invalid")
    return data


def strip_singbox_dns_query_guards(rules, real_dns_tag):
    hints = {"query_type": [65, 64], "action": "predefined", "rcode": "NOERROR"}
    other = {"query_type": ["A", "AAAA"], "invert": True, "action": "route", "server": real_dns_tag}
    if (
        not isinstance(rules, list) or len(rules) < 2
        or rules[0] != hints or rules[1] != other
        or any(type(value) is not int for value in rules[0]["query_type"])
        or rules[1]["invert"] is not True
    ):
        raise HelperError("sing-box policy DNS query guards are invalid")
    return rules[2:]


def validate_singbox_policy_config(config, scoped_ports=None):
    """Accept only the policy TUN shape that Ozero desktop generates.

    sing-box runs with CAP_NET_ADMIN, so the config must not be able to touch any
    interface, route table, rule priority, file, or listener outside Ozero's lease:
    one TUN inbound on the helper-owned device without auto_route, loopback SOCKS
    engines, bounded Bridges on leased Ozero interfaces with distinct reserved table
    and rule indexes, and the generated FakeIP/real-DNS/route-rule vocabulary.
    """
    require_exact_keys(config, {"dns", "inbounds", "log", "outbounds", "route"}, "sing-box policy schema is invalid")
    log_config = require_exact_keys(config["log"], {"level"}, "sing-box policy log settings are invalid")
    if not isinstance(log_config["level"], str) or log_config["level"] not in {"warn", "error"}:
        raise HelperError("sing-box policy log level is unsupported")
    inbound = validate_singbox_policy_inbound(config["inbounds"])
    outbound_types, bridge_interfaces = validate_singbox_policy_outbounds(config["outbounds"])
    return validate_singbox_policy_dns_and_route(config, inbound, outbound_types, bridge_interfaces, scoped_ports)


def validate_singbox_policy_inbound(inbounds):
    if not isinstance(inbounds, list) or len(inbounds) != 1:
        raise HelperError("sing-box policy must have one TUN inbound")
    inbound = require_exact_keys(
        inbounds[0],
        {"type", "interface_name", "address", "mtu", "auto_route", "strict_route", "stack"},
        "sing-box policy TUN inbound is invalid",
    )
    if (
        inbound["type"] != "tun"
        or inbound["interface_name"] != POLICY_TUN_INTERFACE
        or inbound["address"] not in (POLICY_TUN_IPV4_ADDRESSES, POLICY_TUN_ADDRESSES)
        or type(inbound["mtu"]) is not int
        or inbound["mtu"] != POLICY_TUN_MTU
        or inbound["auto_route"] is not False
        or inbound["strict_route"] is not True
        or inbound["stack"] != "mixed"
    ):
        raise HelperError("sing-box policy TUN inbound is invalid")
    return inbound


def validate_singbox_policy_outbounds(outbounds):
    if not isinstance(outbounds, list) or not outbounds or len(outbounds) > SINGBOX_MAX_OUTBOUNDS:
        raise HelperError("sing-box policy outbounds are invalid")
    outbound_types = {}
    bridge_interfaces = []
    for outbound in outbounds:
        if not isinstance(outbound, dict):
            raise HelperError("sing-box policy outbound is invalid")
        kind = outbound.get("type")
        if kind == "socks":
            validate_singbox_socks_outbound(outbound)
        elif kind == "bridge":
            validate_singbox_bridge_outbound(outbound, bridge_interfaces)
        elif kind in {"direct", "block"}:
            # Dial-side resolution must use the protected route default. Direct DNS
            # is selected only by ordered DNS rules, never by an outbound override.
            require_exact_keys(outbound, {"type", "tag"}, "sing-box policy outbound is invalid")
            if kind in outbound_types.values():
                raise HelperError("sing-box policy outbound is duplicated")
        else:
            raise HelperError("sing-box policy outbound type is unsupported")
        tag = require_singbox_tag(outbound["tag"])
        if tag in outbound_types:
            raise HelperError("sing-box policy outbound tag is duplicated")
        outbound_types[tag] = kind
    return outbound_types, bridge_interfaces


def validate_singbox_socks_outbound(outbound):
    keys = {"type", "tag", "server", "server_port"}
    if {"version", "username", "password"} & set(outbound):
        keys |= {"version", "username", "password"}
    require_exact_keys(outbound, keys, "sing-box SOCKS outbound is invalid")
    if "version" in outbound:
        validate_singbox_socks_authentication(outbound)
    port = outbound["server_port"]
    if (
        not isinstance(outbound["server"], str)
        or outbound["server"] not in SINGBOX_LOOPBACK_SOCKS_HOSTS
        or type(port) is not int or not 1 <= port <= 65535
    ):
        raise HelperError("sing-box SOCKS outbound must use a loopback engine port")


def validate_singbox_socks_authentication(outbound):
    if outbound["version"] != "5":
        raise HelperError("sing-box SOCKS authentication is invalid")
    for credential in (outbound["username"], outbound["password"]):
        if not isinstance(credential, str) or not credential:
            raise HelperError("sing-box SOCKS authentication is invalid")
        try:
            encoded = credential.encode("utf-8")
        except UnicodeEncodeError:
            raise HelperError("sing-box SOCKS authentication is invalid") from None
        if len(encoded) > 255 or any(
            ord(char) < 32 or 0x7F <= ord(char) <= 0x9F or ord(char) in {0x2028, 0x2029}
            for char in credential
        ):
            raise HelperError("sing-box SOCKS authentication is invalid")


def validate_singbox_bridge_outbound(outbound, bridge_interfaces):
    require_exact_keys(
        outbound,
        {"type", "tag", "interface", "iproute2_table_index", "iproute2_rule_index"},
        "sing-box Bridge outbound is invalid",
    )
    bridge_interface = validate_interface_name(outbound["interface"])
    index = len(bridge_interfaces)
    if (
        bridge_interface == POLICY_TUN_INTERFACE or bridge_interface in bridge_interfaces
        or index >= BRIDGE_TABLE_INDEX_COUNT
        or type(outbound["iproute2_table_index"]) is not int
        or outbound["iproute2_table_index"] != BRIDGE_TABLE_INDEX_BASE + index
        or type(outbound["iproute2_rule_index"]) is not int
        or outbound["iproute2_rule_index"] != BRIDGE_RULE_INDEX_BASE + index * 2
    ):
        raise HelperError("sing-box Bridge outbound must use the reserved interface table and rules")
    bridge_interfaces.append(bridge_interface)


def validate_singbox_policy_dns_and_route(config, inbound, outbound_types, bridge_interfaces, scoped_ports):
    outbounds = config["outbounds"]
    dns_rules, fakeip_tag, direct_dns_tag, real_dns_tag = validate_singbox_policy_dns(
        config["dns"], inbound, outbound_types, bridge_interfaces
    )
    return validate_singbox_policy_route(
        config["route"], outbounds, outbound_types, bridge_interfaces, scoped_ports,
        dns_rules, fakeip_tag, direct_dns_tag, real_dns_tag,
    )


def validate_singbox_policy_dns(dns_config, inbound, outbound_types, bridge_interfaces):
    dns, dns_rules = validate_singbox_dns_shape(dns_config, inbound)
    fakeip_tag, direct_dns_tag, real_dns_tag = validate_singbox_dns_servers(dns, outbound_types, bridge_interfaces)
    dns_rules = strip_singbox_dns_query_guards(dns_rules, real_dns_tag)
    if direct_dns_tag is None:
        if dns_rules != [{"action": "route", "server": fakeip_tag}]:
            raise HelperError("sing-box policy DNS rules are invalid")
    elif direct_dns_tag in {fakeip_tag, real_dns_tag}:
        raise HelperError("sing-box policy DNS tags are duplicated")
    return dns_rules, fakeip_tag, direct_dns_tag, real_dns_tag


def validate_singbox_dns_shape(dns_config, inbound):
    dns_keys = {"servers", "rules", "final"}
    if isinstance(dns_config, dict) and "reverse_mapping" in dns_config:
        dns_keys = dns_keys | {"reverse_mapping"}
    ipv4_only = inbound["address"] == POLICY_TUN_IPV4_ADDRESSES
    if ipv4_only:
        dns_keys = dns_keys | {"strategy"}
    dns = require_exact_keys(dns_config, dns_keys, "sing-box policy DNS is invalid")
    dns_rules = dns["rules"]
    if ipv4_only:
        guard = {"query_type": ["AAAA"], "action": "predefined", "rcode": "NOERROR"}
        if dns["strategy"] != "ipv4_only" or not isinstance(dns_rules, list) or not dns_rules or dns_rules[0] != guard:
            raise HelperError("sing-box IPv4-only DNS guard is invalid")
        dns_rules = dns_rules[1:]
    return dns, dns_rules


def validate_singbox_dns_servers(dns, outbound_types, bridge_interfaces):
    servers = dns["servers"]
    if not isinstance(servers, list) or len(servers) not in {2, 3}:
        raise HelperError("sing-box policy DNS servers are invalid")
    fakeip, real_dns = servers[:2]
    direct_dns_tag = None
    if len(servers) == 3:
        direct_dns = servers[2]
        direct_dns_provider = validate_singbox_dns_server(direct_dns, set())
        direct_dns_tag = require_singbox_tag(direct_dns["tag"])
    if "reverse_mapping" in dns and dns["reverse_mapping"] is not True:
        raise HelperError("sing-box policy DNS reverse mapping is invalid")
    require_exact_keys(fakeip, {"type", "tag", "inet4_range", "inet6_range"}, "sing-box FakeIP DNS is invalid")
    if (
        fakeip["type"] != "fakeip"
        or fakeip["inet4_range"] != SINGBOX_FAKEIP_INET4_RANGE
        or fakeip["inet6_range"] != SINGBOX_FAKEIP_INET6_RANGE
    ):
        raise HelperError("sing-box FakeIP DNS is invalid")
    fakeip_tag = require_singbox_tag(fakeip["tag"])
    real_dns_provider = validate_singbox_real_dns(real_dns, outbound_types, bridge_interfaces)
    if direct_dns_tag is not None and real_dns_provider != direct_dns_provider:
        raise HelperError("sing-box DNS providers must agree")
    real_dns_tag = require_singbox_tag(real_dns["tag"])
    if real_dns_tag == fakeip_tag or dns["final"] != real_dns_tag:
        raise HelperError("sing-box policy DNS default is invalid")
    return fakeip_tag, direct_dns_tag, real_dns_tag


def validate_singbox_real_dns(real_dns, outbound_types, bridge_interfaces):
    if not isinstance(real_dns, dict):
        raise HelperError("sing-box real DNS is invalid")
    if "bind_interface" in real_dns:
        real_dns_provider = validate_singbox_dns_server(real_dns, {"bind_interface"})
        if real_dns["bind_interface"] not in bridge_interfaces:
            raise HelperError("sing-box real DNS may bind only to the leased Bridge interface")
    else:
        real_dns_provider = validate_singbox_dns_server(real_dns, {"detour"})
        if outbound_types.get(real_dns["detour"]) not in {"socks", "bridge"}:
            raise HelperError("sing-box real DNS must use a protected engine outbound")
    return real_dns_provider


def validate_singbox_policy_route(
    route, outbounds, outbound_types, bridge_interfaces, scoped_ports,
    dns_rules, fakeip_tag, direct_dns_tag, real_dns_tag,
):
    rule_set_tags = validate_singbox_route_shape(route)
    if direct_dns_tag is not None:
        validate_singbox_dns_rules(dns_rules, fakeip_tag, direct_dns_tag, rule_set_tags)
    if route.get("find_process", False) not in {True, False} or route.get("auto_detect_interface", True) is not True:
        raise HelperError("sing-box policy route options are invalid")
    if route["default_domain_resolver"] != real_dns_tag or route["final"] not in outbound_types:
        raise HelperError("sing-box policy route default is invalid")
    rules = route["rules"]
    if not isinstance(rules, list) or len(rules) > SINGBOX_MAX_ROUTE_RULES:
        raise HelperError("sing-box policy route rules are invalid")
    scoped_tag = validate_singbox_policy_route_rules(rules, outbound_types, real_dns_tag, rule_set_tags)
    if scoped_tag is not None:
        validate_singbox_scoped_routes(rules, route, outbounds, scoped_ports, scoped_tag, real_dns_tag)
    return bridge_interfaces if len(bridge_interfaces) > 1 else next(iter(bridge_interfaces), None)


def validate_singbox_route_shape(route):
    if not isinstance(route, dict) or not set(route).issubset(
        {"find_process", "auto_detect_interface", "default_domain_resolver", "final", "rules", "rule_set"}
    ) or not {"final", "rules", "default_domain_resolver"}.issubset(route):
        raise HelperError("sing-box policy route is invalid")
    # The generator omits route.rule_set when no group uses a list; an empty list is not generated.
    if "rule_set" in route and route["rule_set"] == []:
        raise HelperError("sing-box rule-set list is invalid")
    return validate_singbox_rule_sets(route.get("rule_set", []))


def validate_singbox_policy_route_rules(rules, outbound_types, real_dns_tag, rule_set_tags):
    resolved = False
    seen_route = False
    scoped_tag = None
    for index, rule in enumerate(rules):
        if not isinstance(rule, dict):
            raise HelperError("sing-box policy route rule is invalid")
        action = rule.get("action")
        if rule == {"action": "sniff"}:
            continue
        if rule in ({"action": "hijack-dns", "protocol": ["dns"]}, {"action": "hijack-dns", "port": [53]}):
            if seen_route:
                raise HelperError("sing-box policy DNS hijack rule is out of order")
            continue
        if action == "resolve":
            resolved, scoped_tag = validate_singbox_resolve_rule(
                rule, rules, index, outbound_types, real_dns_tag, resolved, seen_route, scoped_tag
            )
            continue
        validate_singbox_route_rule(rule, action, outbound_types, rule_set_tags, resolved)
        seen_route = True
    return scoped_tag


def validate_singbox_resolve_rule(rule, rules, index, outbound_types, real_dns_tag, resolved, seen_route, scoped_tag):
    if not resolved and not seen_route and scoped_tag is None and rule == {
        "action": "resolve", "server": real_dns_tag
    }:
        return True, scoped_tag
    following = rules[index + 1] if index + 1 < len(rules) else None
    tag = following.get("outbound") if isinstance(following, dict) else None
    if (resolved or not isinstance(tag, str) or outbound_types.get(tag) != "socks"
            or scoped_tag not in {None, tag}
            or not singbox_matches_scoped_resolve(rule, following, real_dns_tag)):
        raise HelperError("sing-box policy resolve rule is duplicated, unsupported or out of order")
    return resolved, tag


def validate_singbox_route_rule(rule, action, outbound_types, rule_set_tags, resolved):
    logical = rule.get("type") == "logical"
    allowed = {"action", "outbound", "preferred_by"} | (
        {"type", "mode", "rules"} if logical else {"rule_set"} | SINGBOX_MATCH_FIELDS
    )
    if action != "route" or not set(rule).issubset(allowed):
        raise HelperError("sing-box policy route rule is unsupported")
    if singbox_route_needs_ip_resolution(rule) and not resolved:
        raise HelperError("sing-box policy IP routing requires protected resolution")
    outbound = rule.get("outbound")
    if outbound not in outbound_types:
        raise HelperError("sing-box policy route rule references an unknown outbound")
    if "preferred_by" in rule and (outbound_types[outbound] != "bridge" or rule["preferred_by"] != [outbound]):
        raise HelperError("sing-box policy preferred_by is invalid")
    if logical:
        validate_singbox_logical_rule(rule, SINGBOX_MATCH_FIELDS | {"rule_set"}, rule_set_tags)
        return
    for field in SINGBOX_MATCH_FIELDS & set(rule):
        validate_singbox_match_values(field, rule[field])
    if "rule_set" in rule:
        validate_singbox_rule_set_references(rule["rule_set"], rule_set_tags)


def validate_singbox_scoped_routes(rules, route, outbounds, scoped_ports, scoped_tag, real_dns_tag):
    # Each numeric-only SOCKS route needs its preceding resolver and live marked port.
    for index, route_rule in enumerate(rules):
        if route_rule.get("action") == "route" and route_rule.get("outbound") == scoped_tag:
            if index == 0 or not singbox_matches_scoped_resolve(rules[index - 1], route_rule, real_dns_tag):
                raise HelperError("sing-box numeric SOCKS route requires its scoped protected resolver")
    if route["final"] == scoped_tag and rules[-1] != {"action": "route", "outbound": scoped_tag}:
        raise HelperError("sing-box numeric SOCKS default requires its explicit scoped protected resolver")
    scoped_outbound = next(outbound for outbound in outbounds if outbound["tag"] == scoped_tag)
    if scoped_outbound["server"] != "127.0.0.1":
        raise HelperError("sing-box numeric SOCKS route requires the exact marked IPv4 loopback listener")
    if scoped_ports is not None:
        scoped_ports.append(scoped_outbound["server_port"])


def singbox_matches_scoped_resolve(resolve, route, real_dns_tag):
    if not isinstance(route, dict) or route.get("action") != "route":
        return False
    expected = {key: value for key, value in route.items() if key not in {"outbound", "preferred_by"}}
    expected.update(action="resolve", server=real_dns_tag)
    return resolve == expected


def singbox_route_needs_ip_resolution(rule):
    if "ip_cidr" in rule or "ip_is_private" in rule:
        return True
    tags = rule.get("rule_set", [])
    if isinstance(tags, str):
        tags = [tags]
    if not isinstance(tags, list) or any(
        not isinstance(tag, str) or not tag.startswith(("rs-geosite-", "rs-karing-geosite-")) for tag in tags
    ):
        return True
    children = rule.get("rules", [])
    return isinstance(children, list) and any(
        isinstance(child, dict) and singbox_route_needs_ip_resolution(child) for child in children
    )


def validate_singbox_run_request(value):
    require_exact_keys(value, {"version", "mode", "config"}, "sing-box run request schema is invalid")
    if type(value["version"]) is not int or value["version"] != PLAN_VERSION or value["mode"] != "singbox-run":
        raise HelperError("sing-box run request version or mode is unsupported")
    if not isinstance(value["config"], str):
        raise HelperError("sing-box run config is invalid")
    config = parse_json_bytes(value["config"].encode("utf-8"), MAX_SINGBOX_CONFIG_BYTES)
    scoped_ports = []
    bridge_interface = validate_singbox_policy_config(config, scoped_ports)
    return {
        "version": PLAN_VERSION,
        "mode": "singbox-run",
        "config": json.dumps(config, separators=(",", ":"), sort_keys=True),
        "bridgeInterface": bridge_interface,
        **({"numericSocksPort": scoped_ports[0]} if scoped_ports else {}),
    }


def validate_singbox_run_leases(uid, bridge_interface, expected_addresses=None, allow_missing_addresses=False):
    policy_tun_state = find_active_singbox_tun_lease(uid, POLICY_TUN_INTERFACE)
    if expected_addresses is not None:
        if policy_tun_state["addresses"] != expected_addresses:
            raise HelperError("The sing-box classifier addresses do not match the owned policy TUN")
        if allow_missing_addresses:
            ensure_singbox_tun_interface(policy_tun_state, policy_tun_state, allow_missing_addresses=True)
        else:
            ensure_singbox_tun_interface(policy_tun_state, policy_tun_state)
    if "parentUuids" in policy_tun_state:
        validate_singbox_group_leases(uid, bridge_interface, policy_tun_state)
        return policy_tun_state
    if isinstance(bridge_interface, list):
        raise HelperError("Multiple sing-box Bridge interfaces require a grouped policy lease")
    if bridge_interface is None:
        return policy_tun_state
    validate_singbox_single_bridge_lease(uid, bridge_interface)
    return policy_tun_state


def validate_singbox_single_bridge_lease(uid, bridge_interface):
    for lease_id in lease_files():
        state = read_state(lease_id)
        if (
            state is not None
            and state["uid"] == uid
            and state["mode"] in SINGBOX_BRIDGE_ENGINE_MODES
            and state["phase"] == "active"
            and state.get("interfaceName") == bridge_interface
            and native_parent_identity_current(state)
        ):
            return
    raise HelperError("The sing-box Bridge interface is not an active Ozero engine lease of this user")


def validate_singbox_group_leases(uid, bridge_interface, policy_tun_state):
    parents = policy_parent_ids(policy_tun_state)
    requested = bridge_interface if isinstance(bridge_interface, list) else [bridge_interface]
    if len(requested) != len(parents) or len(set(requested)) != len(requested) or None in requested:
        raise HelperError("The sing-box Bridge interfaces must match the entire egress group")
    states = [state for lease_id in parents if (state := read_state(lease_id)) is not None]
    validate_singbox_group_states(uid, parents, requested, states)
    validate_singbox_group_route_leases(uid, policy_tun_state, requested)


def validate_singbox_group_states(uid, parents, requested, states):
    if (
        len(states) != len(parents)
        or set(requested) != {state["interfaceName"] for state in states}
        or any(
            state["uid"] != uid or state["phase"] != "active" or not native_policy_egress(state)
            or not state.get("policyGroupId") or state["policyGroupId"] != states[0]["policyGroupId"]
            for state in states
        )
    ):
        raise HelperError("The sing-box Bridge interfaces must match the entire active egress group")
    if any(
        not active_interface(state["interfaceName"]) or not native_parent_identity_current(state)
        for state in states
    ):
        raise HelperError("A grouped Bridge interface is no longer the active leased egress")


def validate_singbox_group_route_leases(uid, policy_tun_state, requested):
    route_leases = [
        state for lease_id in lease_files()
        if (state := read_state(lease_id)) is not None and state["mode"] == "routes"
        and state["uid"] == uid and state["phase"] == "active"
        and state.get("tunnelUuid") == policy_tun_state["uuid"]
    ]
    expected = list(range(BRIDGE_TABLE_INDEX_BASE, BRIDGE_TABLE_INDEX_BASE + len(requested)))
    if len(route_leases) != 1 or route_leases[0]["plan"]["bridgeRouteTables"] != expected:
        raise HelperError("The sing-box Bridge route tables must already be reserved by the policy lease")
