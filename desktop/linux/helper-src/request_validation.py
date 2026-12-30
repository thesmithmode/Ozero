def parse_address(value):
    if not isinstance(value, str) or len(value) > 64 or "%" in value or value != value.strip():
        raise HelperError("Route plan contains an invalid address")
    try:
        address = ipaddress.ip_interface(value)
    except ValueError:
        raise HelperError("Route plan contains an invalid address") from None
    if address.ip.is_unspecified or address.ip.is_multicast:
        raise HelperError("Route plan contains an invalid address")
    return address


def parse_network(value, host_only=False):
    if not isinstance(value, str) or len(value) > 64 or "%" in value or value != value.strip():
        raise HelperError("Route plan contains an invalid route")
    try:
        network = ipaddress.ip_network(value, strict=False)
    except ValueError:
        raise HelperError("Route plan contains an invalid route") from None
    if network.network_address.is_multicast:
        raise HelperError("Route plan contains an invalid route")
    if host_only and (
        network.prefixlen != network.max_prefixlen
        or network.network_address.is_unspecified
    ):
        raise HelperError("Bypass routes must be single IP addresses")
    return network


def require_list(value, minimum, maximum, message):
    if not isinstance(value, list) or len(value) < minimum or len(value) > maximum:
        raise HelperError(message)
    return value


def validate_interface_name(value):
    if (
        not isinstance(value, str)
        or len(value) > 15
        or re.fullmatch(r"(?i:ozero)[A-Za-z0-9_.-]{0,10}", value) is None
    ):
        raise HelperError("The Ozero interface name is invalid")
    return value


def validate_route_request_schema(value):
    fields = {
        "version",
        "mode",
        "interfaceName",
        "addresses",
        "mtu",
        "fwmark",
        "tunnelRoutes",
        "bypassRoutes",
    }
    optional_fields = {
        "externalTunnel", "dnsServers", "bypassLan", "egressOnly", "bridgeRouteTables", "consentHandover",
        "policyFakeIpV6", "handoverIdentity",
    }
    if (
        not isinstance(value, dict)
        or not fields.issubset(value)
        or not set(value).issubset(fields | optional_fields)
    ):
        raise HelperError("Route plan schema is invalid")
    if type(value["version"]) is not int or value["version"] != PLAN_VERSION or value["mode"] != "routes":
        raise HelperError("Route plan version or mode is unsupported")


def validate_route_request_interface(value):
    interface_name = validate_interface_name(value["interfaceName"])
    mtu = value["mtu"]
    if type(mtu) is not int or not MIN_MTU <= mtu <= MAX_MTU:
        raise HelperError("Route plan MTU is invalid")
    if type(value["fwmark"]) is not int or value["fwmark"] != FWMARK:
        raise HelperError("Route plan fwmark is unsupported")
    external_tunnel = value.get("externalTunnel", False)
    if (
        type(external_tunnel) is not bool
        or (external_tunnel and interface_name not in {"ozero-fptn", "ozero-urnet", POLICY_TUN_INTERFACE})
    ):
        raise HelperError("Route plan external tunnel is invalid")
    return interface_name, mtu, external_tunnel


def validate_route_bridge_tables(raw_tables, interface_name, external_tunnel):
    raw_bridge_tables = require_list(
        raw_tables,
        0,
        BRIDGE_TABLE_INDEX_COUNT,
        "Route plan Bridge tables are invalid",
    )
    bridge_tables = []
    for raw_table in raw_bridge_tables:
        if type(raw_table) is not int or raw_table != BRIDGE_TABLE_INDEX_BASE + len(bridge_tables):
            raise HelperError("Route plan Bridge tables are invalid")
        bridge_tables.append(raw_table)
    if bridge_tables and (not external_tunnel or interface_name != POLICY_TUN_INTERFACE):
        raise HelperError("Bridge route tables require the helper-owned sing-box TUN")
    return bridge_tables


def validate_route_dns_servers(raw_servers, external_tunnel):
    raw_dns_servers = require_list(
        raw_servers,
        0,
        8,
        "Route plan DNS servers are invalid",
    )
    dns_servers = []
    for raw in raw_dns_servers:
        if not external_tunnel or not isinstance(raw, str) or raw != raw.strip() or "%" in raw:
            raise HelperError("Route plan DNS servers are invalid")
        try:
            canonical = ipaddress.ip_address(raw).compressed
        except ValueError:
            raise HelperError("Route plan DNS servers are invalid") from None
        if canonical in dns_servers:
            raise HelperError("Route plan DNS servers contain duplicates")
        dns_servers.append(canonical)
    return dns_servers


def validate_route_request_settings(value, allow_egress_only, restoring):
    bypass_lan = value.get("bypassLan", False)
    if type(bypass_lan) is not bool:
        raise HelperError("Route plan LAN bypass setting is invalid")
    egress_only = value.get("egressOnly", False)
    if type(egress_only) is not bool:
        raise HelperError("Route plan egress-only setting is invalid")
    consent_handover = value.get("consentHandover", False)
    if type(consent_handover) is not bool:
        raise HelperError("Route plan VPN handover consent is invalid")
    handover_identity = value.get("handoverIdentity")
    validate_route_handover_identity(handover_identity, consent_handover, restoring)
    if egress_only and not allow_egress_only:
        raise HelperError("Egress-only route plans are not allowed for this operation")
    return bypass_lan, egress_only, consent_handover, handover_identity


def validate_route_handover_identity(handover_identity, consent_handover, restoring):
    if consent_handover != (handover_identity is not None) and not restoring:
        raise HelperError("VPN handover consent requires one confirmed interface owner")
    if handover_identity is None:
        return
    error = "Confirmed VPN handover identity is invalid"
    if not isinstance(handover_identity, dict) or set(handover_identity) != {
        "interfaceName", "interfaceIndex", "manager",
    }:
        raise HelperError(error)
    if (
        not isinstance(handover_identity["interfaceName"], str)
        or re.fullmatch(r"[A-Za-z0-9_.-]{1,15}", handover_identity["interfaceName"]) is None
        or handover_identity["interfaceName"] == "lo"
        or type(handover_identity["interfaceIndex"]) is not int
        or handover_identity["interfaceIndex"] <= 0
        or not isinstance(handover_identity["manager"], str)
        or handover_identity["manager"] not in {
            "network-manager", "systemd-openvpn", "systemd-wg-quick", "systemd-awg-quick",
        }
    ):
        raise HelperError(error)


def normalize_route_entries(entries, parse_entry, duplicate_error):
    normalized = []
    seen = set()
    for raw in entries:
        canonical = parse_entry(raw).with_prefixlen
        if canonical in seen:
            raise HelperError(duplicate_error)
        seen.add(canonical)
        normalized.append(canonical)
    return normalized


def validate_route_tunnel_routes(value, bypass_lan, egress_only, bridge_tables):
    raw_tunnel_routes = require_list(
        value["tunnelRoutes"],
        0 if egress_only else 1,
        MAX_ROUTES,
        "Route plan tunnel routes are invalid",
    )
    tunnel_routes = normalize_route_entries(
        raw_tunnel_routes, parse_network, "Route plan contains duplicate tunnel routes",
    )

    if bypass_lan:
        expected_public_routes = set(LAN_PUBLIC_IPV4)
        if "2000::/3" in tunnel_routes:
            expected_public_routes.add("2000::/3")
        if set(tunnel_routes) != expected_public_routes:
            raise HelperError("LAN bypass requires the validated public-unicast route set")
    if egress_only and (tunnel_routes or bypass_lan or value.get("dnsServers") or bridge_tables):
        raise HelperError("Egress-only route plans cannot own tunnel routes, LAN policy, DNS, or Bridge tables")
    return tunnel_routes


def validate_route_bypass_routes(raw_routes):
    # Marked CIADPI sockets use the fwmark/main rule, so no endpoint bypass routes are needed.
    raw_bypass_routes = require_list(
        raw_routes,
        0,
        MAX_BYPASS_ROUTES,
        "Route plan bypass routes are invalid",
    )
    return normalize_route_entries(
        raw_bypass_routes, lambda raw: parse_network(raw, host_only=True),
        "Route plan contains duplicate bypass routes",
    )


def validate_route_fake_ip_policy(value, policy_tun, bypass_lan, addresses, tunnel_routes, restoring):
    if "policyFakeIpV6" in value:
        if not policy_tun or not bypass_lan or value["policyFakeIpV6"] is not True:
            raise HelperError("Invalid policy TUN FakeIP protection")
        expected_addresses = POLICY_TUN_ADDRESSES if "2000::/3" in tunnel_routes else POLICY_TUN_IPV4_ADDRESSES
        if addresses != expected_addresses:
            raise HelperError("Policy TUN addresses and IPv6 routes do not match")
    elif policy_tun and bypass_lan and not restoring:
        raise HelperError("Policy TUN LAN bypass requires FakeIP protection")


def validate_route_fake_ip_bypass(bypass_routes, fake_ip_v6, restoring):
    # Explicit host rules precede the tunnel, even without LAN bypass. Older
    # journals may own IPv4 FakeIP rules that still need to be removed.
    fake_v4 = ipaddress.ip_network(SINGBOX_FAKEIP_INET4_RANGE)
    fake_v6 = ipaddress.ip_network(SINGBOX_FAKEIP_INET6_RANGE)
    for route in bypass_routes:
        address = ipaddress.ip_network(route).network_address
        if (not restoring and address in fake_v4) or (
            (not restoring or fake_ip_v6) and address in fake_v6
        ):
            raise HelperError("Policy TUN bypass cannot target FakeIP")


def validate_routes_request(value, allow_egress_only=False, *, restoring=False):
    validate_route_request_schema(value)
    interface_name, mtu, external_tunnel = validate_route_request_interface(value)
    bridge_tables = validate_route_bridge_tables(value.get("bridgeRouteTables", []), interface_name, external_tunnel)
    dns_servers = validate_route_dns_servers(value.get("dnsServers", []), external_tunnel)
    bypass_lan, egress_only, consent_handover, handover_identity = validate_route_request_settings(
        value, allow_egress_only, restoring,
    )
    raw_addresses = require_list(value["addresses"], 0, MAX_ADDRESSES, "Route plan has too many addresses")
    addresses = normalize_route_entries(raw_addresses, parse_address, "Route plan contains duplicate addresses")
    tunnel_routes = validate_route_tunnel_routes(value, bypass_lan, egress_only, bridge_tables)
    bypass_routes = validate_route_bypass_routes(value["bypassRoutes"])

    policy_tun = external_tunnel and interface_name == POLICY_TUN_INTERFACE
    validate_route_fake_ip_policy(value, policy_tun, bypass_lan, addresses, tunnel_routes, restoring)
    if policy_tun:
        validate_route_fake_ip_bypass(bypass_routes, "policyFakeIpV6" in value, restoring)
    return {
        "version": PLAN_VERSION,
        "mode": "routes",
        "interfaceName": interface_name,
        "addresses": addresses,
        "mtu": mtu,
        "fwmark": FWMARK,
        "tunnelRoutes": tunnel_routes,
        "bypassRoutes": bypass_routes,
        "bypassLan": bypass_lan,
        "externalTunnel": external_tunnel,
        "egressOnly": egress_only,
        "consentHandover": consent_handover,
        **({"handoverIdentity": handover_identity} if handover_identity is not None else {}),
        "dnsServers": dns_servers,
        "bridgeRouteTables": bridge_tables,
        **({"policyFakeIpV6": True} if "policyFakeIpV6" in value else {}),
    }


def validate_fptn_tun_request(value):
    fields = {"version", "mode", "interfaceName"}
    if not isinstance(value, dict) or set(value) not in (fields, fields | {"policyGroupId"}):
        raise HelperError("FPTN TUN request schema is invalid")
    if type(value["version"]) is not int or value["version"] != PLAN_VERSION or value["mode"] != "fptn-tun":
        raise HelperError("FPTN TUN request version or mode is unsupported")
    if value["interfaceName"] != "ozero-fptn":
        raise HelperError("The FPTN TUN interface name is invalid")
    return {
        "version": PLAN_VERSION, "mode": "fptn-tun", "interfaceName": "ozero-fptn",
        **({"policyGroupId": validate_uuid(value["policyGroupId"])} if "policyGroupId" in value else {}),
    }


def validate_urnetwork_tun_request(value):
    fields = {"version", "mode", "interfaceName", "addresses", "mtu"}
    if not isinstance(value, dict) or set(value) not in (fields, fields | {"policyGroupId"}):
        raise HelperError("URnetwork TUN request schema is invalid")
    if type(value["version"]) is not int or value["version"] != PLAN_VERSION or value["mode"] != "urnetwork-tun":
        raise HelperError("URnetwork TUN request version or mode is unsupported")
    if value["interfaceName"] != "ozero-urnet":
        raise HelperError("The URnetwork TUN interface name is invalid")
    mtu = value["mtu"]
    if type(mtu) is not int or not MIN_MTU <= mtu <= MAX_MTU:
        raise HelperError("The URnetwork TUN MTU is invalid")
    addresses = require_list(value["addresses"], 1, MAX_ADDRESSES, "The URnetwork TUN addresses are invalid")
    canonical = []
    for raw in addresses:
        address = parse_address(raw).with_prefixlen
        if address in canonical:
            raise HelperError("The URnetwork TUN addresses contain duplicates")
        canonical.append(address)
    return {
        "version": PLAN_VERSION,
        "mode": "urnetwork-tun",
        "interfaceName": "ozero-urnet",
        "addresses": canonical,
        "mtu": mtu,
        **({"policyGroupId": validate_uuid(value["policyGroupId"])} if "policyGroupId" in value else {}),
    }


def validate_singbox_tun_addresses(raw_addresses):
    addresses = require_list(raw_addresses, 1, 2, "The sing-box TUN addresses are invalid")
    canonical = []
    for raw in addresses:
        try:
            address = ipaddress.ip_interface(raw).with_prefixlen
        except (ValueError, TypeError):
            raise HelperError("The sing-box TUN addresses are invalid") from None
        if address in canonical:
            raise HelperError("The sing-box TUN addresses contain duplicates")
        canonical.append(address)
    if canonical not in (POLICY_TUN_IPV4_ADDRESSES, POLICY_TUN_ADDRESSES):
        raise HelperError("The sing-box TUN addresses are unsupported")
    return canonical


def validate_singbox_tun_parents(value):
    if "parentLeaseId" in value and "parentLeaseIds" in value:
        raise HelperError("The policy TUN parent lease list is ambiguous")
    if "parentLeaseIds" in value:
        parents = [validate_uuid(item) for item in require_list(
            value["parentLeaseIds"], 1, BRIDGE_TABLE_INDEX_COUNT, "Policy TUN parent leases are invalid",
        )]
        if len(set(parents)) != len(parents):
            raise HelperError("Policy TUN parent leases must be unique")
        return {"parentLeaseIds": parents}
    parent_lease_id = value.get("parentLeaseId")
    if parent_lease_id is not None:
        parent_lease_id = validate_uuid(parent_lease_id)
    return {"parentLeaseId": parent_lease_id}


def validate_singbox_tun_request(value):
    fields = {"version", "mode", "interfaceName", "addresses", "mtu"}
    optional_fields = {"parentLeaseId", "parentLeaseIds", "byeDpiLeaseId"}
    if not isinstance(value, dict) or not fields.issubset(value) or not set(value).issubset(fields | optional_fields):
        raise HelperError("sing-box TUN request schema is invalid")
    if type(value["version"]) is not int or value["version"] != PLAN_VERSION or value["mode"] != "singbox-tun":
        raise HelperError("sing-box TUN request version or mode is unsupported")
    if value["interfaceName"] != POLICY_TUN_INTERFACE:
        raise HelperError("The sing-box TUN interface name is invalid")
    if type(value["mtu"]) is not int or value["mtu"] != POLICY_TUN_MTU:
        raise HelperError("The sing-box TUN MTU is invalid")
    canonical = validate_singbox_tun_addresses(value["addresses"])
    parents = validate_singbox_tun_parents(value)
    return {
        "version": PLAN_VERSION,
        "mode": "singbox-tun",
        "interfaceName": POLICY_TUN_INTERFACE,
        "addresses": canonical,
        "mtu": POLICY_TUN_MTU,
        **parents,
        **({"byeDpiLeaseId": validate_uuid(value["byeDpiLeaseId"])} if "byeDpiLeaseId" in value else {}),
    }
