def require_exact_keys(value, keys, message):
    if not isinstance(value, dict) or set(value) != set(keys):
        raise HelperError(message)
    return value


def require_singbox_tag(value):
    if not isinstance(value, str) or SINGBOX_TAG_PATTERN.fullmatch(value) is None:
        raise HelperError("sing-box policy tag is invalid")
    return value


def validate_singbox_match_values(field, values):
    if not isinstance(values, list) or not values or len(values) > SINGBOX_MAX_MATCH_VALUES:
        raise HelperError("sing-box policy match list is invalid")
    for item in values:
        if not isinstance(item, str) or not item or len(item) > 4096 or "\x00" in item:
            raise HelperError("sing-box policy match value is invalid")
        if field == "ip_cidr":
            try:
                ipaddress.ip_network(item, strict=False)
            except ValueError:
                raise HelperError("sing-box policy IP rule is invalid") from None


def validate_singbox_policy_config(config):
    """Accept only the policy TUN shape that Ozero desktop generates.

    sing-box runs with CAP_NET_ADMIN, so the config must not be able to touch any
    interface, route table, rule priority, file, or listener outside Ozero's lease:
    one TUN inbound on the helper-owned device without auto_route, loopback SOCKS
    engines, at most one Bridge on a leased Ozero interface with the reserved table
    and rule indexes, and the generated FakeIP/real-DNS/route-rule vocabulary.
    """
    require_exact_keys(config, {"dns", "inbounds", "log", "outbounds", "route"}, "sing-box policy schema is invalid")
    log_config = require_exact_keys(config["log"], {"level"}, "sing-box policy log settings are invalid")
    if not isinstance(log_config["level"], str) or log_config["level"] not in {"warn", "error"}:
        raise HelperError("sing-box policy log level is unsupported")
    inbounds = config["inbounds"]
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

    outbounds = config["outbounds"]
    if not isinstance(outbounds, list) or not outbounds or len(outbounds) > SINGBOX_MAX_OUTBOUNDS:
        raise HelperError("sing-box policy outbounds are invalid")
    outbound_types = {}
    bridge_interface = None
    for outbound in outbounds:
        if not isinstance(outbound, dict):
            raise HelperError("sing-box policy outbound is invalid")
        kind = outbound.get("type")
        if kind == "socks":
            require_exact_keys(outbound, {"type", "tag", "server", "server_port"}, "sing-box SOCKS outbound is invalid")
            port = outbound["server_port"]
            if outbound["server"] not in SINGBOX_LOOPBACK_SOCKS_HOSTS or type(port) is not int or not 1 <= port <= 65535:
                raise HelperError("sing-box SOCKS outbound must use a loopback engine port")
        elif kind == "bridge":
            require_exact_keys(
                outbound,
                {"type", "tag", "interface", "iproute2_table_index", "iproute2_rule_index"},
                "sing-box Bridge outbound is invalid",
            )
            if bridge_interface is not None:
                raise HelperError("sing-box policy allows one Bridge outbound")
            bridge_interface = validate_interface_name(outbound["interface"])
            if (
                bridge_interface == POLICY_TUN_INTERFACE
                or type(outbound["iproute2_table_index"]) is not int
                or outbound["iproute2_table_index"] != BRIDGE_TABLE_INDEX_BASE
                or type(outbound["iproute2_rule_index"]) is not int
                or outbound["iproute2_rule_index"] != BRIDGE_RULE_INDEX_BASE
            ):
                raise HelperError("sing-box Bridge outbound must use the reserved interface table and rules")
        elif kind in {"direct", "block"}:
            require_exact_keys(outbound, {"type", "tag"}, "sing-box policy outbound is invalid")
            if kind in outbound_types.values():
                raise HelperError("sing-box policy outbound is duplicated")
        else:
            raise HelperError("sing-box policy outbound type is unsupported")
        tag = require_singbox_tag(outbound["tag"])
        if tag in outbound_types:
            raise HelperError("sing-box policy outbound tag is duplicated")
        outbound_types[tag] = kind

    dns = require_exact_keys(config["dns"], {"servers", "rules", "final"}, "sing-box policy DNS is invalid")
    servers = dns["servers"]
    if not isinstance(servers, list) or len(servers) != 2:
        raise HelperError("sing-box policy DNS servers are invalid")
    fakeip, real_dns = servers
    require_exact_keys(fakeip, {"type", "tag", "inet4_range", "inet6_range"}, "sing-box FakeIP DNS is invalid")
    if (
        fakeip["type"] != "fakeip"
        or fakeip["inet4_range"] != SINGBOX_FAKEIP_INET4_RANGE
        or fakeip["inet6_range"] != SINGBOX_FAKEIP_INET6_RANGE
    ):
        raise HelperError("sing-box FakeIP DNS is invalid")
    fakeip_tag = require_singbox_tag(fakeip["tag"])
    if not isinstance(real_dns, dict):
        raise HelperError("sing-box real DNS is invalid")
    if "bind_interface" in real_dns:
        require_exact_keys(
            real_dns, {"type", "tag", "server", "server_port", "bind_interface"}, "sing-box real DNS is invalid"
        )
        if bridge_interface is None or real_dns["bind_interface"] != bridge_interface:
            raise HelperError("sing-box real DNS may bind only to the leased Bridge interface")
    else:
        require_exact_keys(real_dns, {"type", "tag", "server", "server_port", "detour"}, "sing-box real DNS is invalid")
        if outbound_types.get(real_dns["detour"]) not in {"socks", "bridge"}:
            raise HelperError("sing-box real DNS must use a protected engine outbound")
    if (
        real_dns["type"] != "udp"
        or real_dns["server"] not in SINGBOX_REAL_DNS_SERVERS
        or type(real_dns["server_port"]) is not int
        or real_dns["server_port"] != 53
    ):
        raise HelperError("sing-box real DNS is invalid")
    real_dns_tag = require_singbox_tag(real_dns["tag"])
    if real_dns_tag == fakeip_tag or dns["final"] != real_dns_tag:
        raise HelperError("sing-box policy DNS default is invalid")
    if dns["rules"] != [{"action": "route", "server": fakeip_tag}]:
        raise HelperError("sing-box policy DNS rules are invalid")

    route = config["route"]
    if not isinstance(route, dict) or not set(route).issubset(
        {"find_process", "auto_detect_interface", "default_domain_resolver", "final", "rules"}
    ) or not {"final", "rules", "default_domain_resolver"}.issubset(route):
        raise HelperError("sing-box policy route is invalid")
    if route.get("find_process", False) not in {True, False} or route.get("auto_detect_interface", True) is not True:
        raise HelperError("sing-box policy route options are invalid")
    if route["default_domain_resolver"] != real_dns_tag or route["final"] not in outbound_types:
        raise HelperError("sing-box policy route default is invalid")
    rules = route["rules"]
    if not isinstance(rules, list) or len(rules) > SINGBOX_MAX_ROUTE_RULES:
        raise HelperError("sing-box policy route rules are invalid")
    for rule in rules:
        if not isinstance(rule, dict):
            raise HelperError("sing-box policy route rule is invalid")
        action = rule.get("action")
        if rule == {"action": "sniff"}:
            continue
        if rule in ({"action": "hijack-dns", "protocol": ["dns"]}, {"action": "hijack-dns", "port": [53]}):
            continue
        if rule == {"action": "resolve", "server": real_dns_tag}:
            continue
        if action != "route" or not set(rule).issubset({"action", "outbound", "preferred_by"} | SINGBOX_MATCH_FIELDS):
            raise HelperError("sing-box policy route rule is unsupported")
        outbound = rule.get("outbound")
        if outbound not in outbound_types:
            raise HelperError("sing-box policy route rule references an unknown outbound")
        if "preferred_by" in rule and (outbound_types[outbound] != "bridge" or rule["preferred_by"] != [outbound]):
            raise HelperError("sing-box policy preferred_by is invalid")
        for field in SINGBOX_MATCH_FIELDS & set(rule):
            validate_singbox_match_values(field, rule[field])
    return bridge_interface


def validate_singbox_run_request(value):
    require_exact_keys(value, {"version", "mode", "config"}, "sing-box run request schema is invalid")
    if type(value["version"]) is not int or value["version"] != PLAN_VERSION or value["mode"] != "singbox-run":
        raise HelperError("sing-box run request version or mode is unsupported")
    if not isinstance(value["config"], str):
        raise HelperError("sing-box run config is invalid")
    config = parse_json_bytes(value["config"].encode("utf-8"), MAX_SINGBOX_CONFIG_BYTES)
    bridge_interface = validate_singbox_policy_config(config)
    return {
        "version": PLAN_VERSION,
        "mode": "singbox-run",
        "config": json.dumps(config, separators=(",", ":"), sort_keys=True),
        "bridgeInterface": bridge_interface,
    }


def validate_singbox_run_leases(uid, bridge_interface):
    policy_tun_state = find_active_singbox_tun_lease(uid, POLICY_TUN_INTERFACE)
    if bridge_interface is None:
        return policy_tun_state
    for lease_id in lease_files():
        state = read_state(lease_id)
        if (
            state is not None
            and state["uid"] == uid
            and state["mode"] in SINGBOX_BRIDGE_ENGINE_MODES
            and state["phase"] == "active"
            and state.get("interfaceName") == bridge_interface
        ):
            return policy_tun_state
    raise HelperError("The sing-box Bridge interface is not an active Ozero engine lease of this user")
