def planned_bridge_return_guards(plan):
    # Pinned sing-box Bridge allocates one index per outbound in this process,
    # using the next free address from each documentation-address pool.
    operations = []
    for index in range(len(plan["bridgeRouteTables"])):
        for family, base in ((4, "192.0.2.1"), (6, "2001:db8::1")):
            address = ipaddress.ip_address(base) + index
            operations.append({
                "kind": "bridge_return_guard", "family": family,
                "value": f"{address}/{address.max_prefixlen}",
            })
    return operations


def planned_route_operations(plan, guard_bridge_returns=False):
    if plan.get("egressOnly"):
        return []
    # Remove all Bridge rules before removing the return guards on rollback.
    operations = planned_bridge_return_guards(plan) if guard_bridge_returns else []
    for table_index in plan["bridgeRouteTables"]:
        operations.append({"kind": "bridge_route_table", "value": table_index})
    for family in FAMILIES:
        operations.append({"kind": "guard_route", "family": family})
    for route in plan["tunnelRoutes"]:
        parsed = ipaddress.ip_network(route)
        operations.append({"kind": "tunnel_route", "family": parsed.version, "value": route})
    fake_ip = ipaddress.ip_network(SINGBOX_FAKEIP_INET6_RANGE) if plan.get("policyFakeIpV6") else None
    if fake_ip and "2000::/3" in plan["tunnelRoutes"]:
        operations.append({"kind": "tunnel_route", "family": 6, "value": str(fake_ip)})
    for route in plan["bypassRoutes"]:
        parsed = ipaddress.ip_network(route)
        operations.append({"kind": "bypass_rule", "family": parsed.version, "value": route})
    if plan.get("bypassLan"):
        for route in lan_bypass_networks(plan["tunnelRoutes"]):
            parsed = ipaddress.ip_network(route)
            # A main-table bypass takes priority over the tunnel. Keep the rest of
            # the ULA space local. With IPv6 off the existing unreachable guard
            # covers cached FakeIP addresses instead of forwarding them to the LAN.
            if fake_ip and parsed.version == 6 and fake_ip.subnet_of(parsed):
                for remaining in parsed.address_exclude(fake_ip):
                    operations.append({"kind": "bypass_rule", "family": 6, "value": str(remaining)})
            else:
                operations.append({"kind": "bypass_rule", "family": parsed.version, "value": route})
    for family in FAMILIES:
        operations.append({"kind": "mark_rule", "family": family})
    for family in FAMILIES:
        operations.append({"kind": "tunnel_rule", "family": family})
    if plan.get("dnsServers"):
        operations.append({"kind": "dns", "servers": plan["dnsServers"]})
    return operations


def planned_tgwss_route_operations(interface_name, full_fallback=False, ipv6_enabled=False):
    if full_fallback:
        # A guarded device-specific default is visible only to the reserved
        # marked sockets; the system's unmarked default is never changed.
        operations = []
        for family in (4, 6) if ipv6_enabled else (4,):
            prefix = "0.0.0.0/0" if family == 4 else "::/0"
            operations.extend((
                {"kind": "tgwss_guard_route", "family": family},
                {"kind": "tgwss_target_route", "family": family, "value": prefix},
                {"kind": "tgwss_mark_rule", "family": family},
            ))
        return operations
    operations = [{"kind": "tgwss_guard_route", "family": 4}]
    operations.extend(
        {"kind": "tgwss_target_route", "family": 4, "value": address + "/32"}
        for address in sorted(TGWSS_SOCKS_IPS | {TGWSS_WARP_DOH_IP}, key=lambda value: int(ipaddress.IPv4Address(value)))
    )
    operations.append({"kind": "tgwss_mark_rule", "family": 4})
    return operations


def validate_bridge_host_state(value):
    if not isinstance(value, dict) or value.get("phase") not in ("captured", "mutating", "restoring", "restored"):
        raise HelperError("The Bridge host journal is invalid")
    phase = value["phase"]
    if set(value) != ({"sysctls", "phase", "restoreLinks", "restoreRedirects"} if phase == "restoring" else {"sysctls", "phase"}):
        raise HelperError("The Bridge host journal is invalid")
    records = require_list(value["sysctls"], 0, 3 * (MAX_BRIDGE_HOST_LINKS + 1) + 3,
                           "The Bridge host journal is invalid")
    identities = {}
    seen = {}
    for record in records:
        if not isinstance(record, dict):
            raise HelperError("The Bridge host journal is invalid")
        kind, name, original = record.get("kind"), record.get("name"), record.get("original")
        if kind in ("ipv4Forward", "ipv4AcceptRedirects"):
            if set(record) != {"kind", "original"} or type(original) is not int or original not in (0, 1):
                raise HelperError("The Bridge host journal is invalid")
        elif kind in ("ipv4LinkForward", "ipv6Forward", "ipv6AcceptRa"):
            if not isinstance(name, str) or re.fullmatch(r"[A-Za-z0-9_.-]{1,15}", name) is None:
                raise HelperError("The Bridge host journal is invalid")
            if type(original) is not int or original not in ((1,) if kind == "ipv6AcceptRa" else (0, 1)):
                raise HelperError("The Bridge host journal is invalid")
            fields = {"kind", "name", "original"}
            if name in ("all", "default"):
                if kind != "ipv6Forward" and name == "all":
                    raise HelperError("The Bridge host journal is invalid")
            else:
                index = record.get("ifindex")
                if name in (".", "..") or type(index) is not int or not 0 < index <= 2147483647:
                    raise HelperError("The Bridge host journal is invalid")
                if identities.setdefault(name, index) != index:
                    raise HelperError("The Bridge host journal is invalid")
                fields.add("ifindex")
            if set(record) != fields:
                raise HelperError("The Bridge host journal is invalid")
        else:
            raise HelperError("The Bridge host journal is invalid")
        if (kind, name) in seen:
            raise HelperError("The Bridge host journal is invalid")
        seen[kind, name] = original
    ipv4 = {(kind, name) for kind, name in seen if kind.startswith("ipv4")}
    ipv6 = set(seen) - ipv4
    if ("ipv4Forward", None) not in seen or ("ipv6Forward", "all") not in seen:
        raise HelperError("The Bridge host journal is invalid")
    if seen["ipv4Forward", None] == 0:
        if ("ipv4LinkForward", "default") not in seen or ("ipv4AcceptRedirects", None) not in seen:
            raise HelperError("The Bridge host journal is invalid")
    elif ipv4 != {("ipv4Forward", None)}:
        raise HelperError("The Bridge host journal is invalid")
    if seen["ipv6Forward", "all"] == 0:
        if ("ipv6Forward", "default") not in seen or any(
            kind == "ipv6AcceptRa" and ("ipv6Forward", name) not in seen for kind, name in ipv6
        ):
            raise HelperError("The Bridge host journal is invalid")
    elif ipv6 != {("ipv6Forward", "all")}:
        raise HelperError("The Bridge host journal is invalid")
    result = {"sysctls": records, "phase": phase}
    if phase == "restoring":
        restore_links = require_list(value["restoreLinks"], 0, 2 * (MAX_BRIDGE_HOST_LINKS + 1),
                                     "The Bridge host journal is invalid")
        allowed = {kind + ":" + name for (kind, name), original in seen.items()
                   if kind in ("ipv4LinkForward", "ipv6Forward") and name != "all" and original == 1}
        redirects = value["restoreRedirects"]
        if (any(not isinstance(key, str) or key not in allowed for key in restore_links)
                or len(set(restore_links)) != len(restore_links) or type(redirects) is not bool
                or (redirects and seen.get(("ipv4AcceptRedirects", None)) != 0)):
            raise HelperError("The Bridge host journal is invalid")
        result.update(restoreLinks=restore_links, restoreRedirects=redirects)
    return result


def validate_bridge_probe_lookups(value, plan):
    records = require_list(value, 1, len(plan["bridgeRouteTables"]), "The Bridge probe journal is invalid")
    result = []
    seen_parents, seen_names, seen_links = set(), set(), set()
    previous_slot = -1
    for record in records:
        if not isinstance(record, dict) or set(record) != {"slot", "parentUuid", "interfaceName", "linkIndex", "applied"}:
            raise HelperError("The Bridge probe journal is invalid")
        slot, index, applied = record["slot"], record["linkIndex"], record["applied"]
        name = validate_interface_name(record["interfaceName"])
        parent = validate_uuid(record["parentUuid"])
        if (
            type(slot) is not int or not previous_slot < slot < len(plan["bridgeRouteTables"])
            or type(index) is not int or not 0 < index <= 2147483647
            or type(applied) is not int or not 0 <= applied <= 3
            or name == POLICY_TUN_INTERFACE or parent in seen_parents or name in seen_names or index in seen_links
        ):
            raise HelperError("The Bridge probe journal is invalid")
        if result and result[-1]["applied"] != 3 and applied != 0:
            raise HelperError("The Bridge probe journal startup order is invalid")
        seen_parents.add(parent)
        seen_names.add(name)
        seen_links.add(index)
        previous_slot = slot
        result.append(dict(record, parentUuid=parent, interfaceName=name))
    return result


def validate_resolved_guard_journal(value, backend, has_dns):
    present = "dnsResolvedGuard" in value
    if backend != "resolved-guarded":
        if present:
            raise HelperError("The resolver guard journal requires its guarded DNS backend")
        return None
    guard = value.get("dnsResolvedGuard")
    if (not isinstance(guard, dict) or set(guard) not in ({"uid"}, {"uid", "fingerprint"})
            or type(guard.get("uid")) is not int or not 0 < guard["uid"] < 0xffffffff):
        raise HelperError("The resolver guard journal is invalid")
    fingerprint = guard.get("fingerprint")
    if ("fingerprint" in guard and (not isinstance(fingerprint, str) or not re.fullmatch(r"[0-9a-f]{64}", fingerprint))
            or value.get("phase") == "active" and (not has_dns or fingerprint is None)):
        raise HelperError("The resolver guard fingerprint is invalid")
    if not has_dns and value.get("phase") not in ("stopping",):
        raise HelperError("The resolver guard journal requires a DNS operation")
    return dict(guard)


def validate_route_state(value, lease_id):
    if isinstance(value, dict) and "dnsGuardFingerprint" in value:
        fingerprint = value["dnsGuardFingerprint"]
        if not isinstance(fingerprint, str) or not re.fullmatch(r"[0-9a-f]{64}", fingerprint):
            raise HelperError("The DNS guard fingerprint is invalid")
        if value.get("dnsBackend") != "nftables":
            raise HelperError("The DNS guard fingerprint requires its nftables lease")
        state = validate_route_state({key: item for key, item in value.items() if key != "dnsGuardFingerprint"}, lease_id)
        state["dnsGuardFingerprint"] = fingerprint
        return state
    if isinstance(value, dict) and "preserveOnConflict" in value:
        preserve = value["preserveOnConflict"]
        if type(preserve) is not bool or value.get("phase") != "stopping":
            raise HelperError("The route lease state is invalid")
        state = validate_route_state({key: item for key, item in value.items() if key != "preserveOnConflict"}, lease_id)
        state["preserveOnConflict"] = preserve
        return state
    if isinstance(value, dict) and "linkIndex" in value:
        index = value["linkIndex"]
        if type(index) is not int or not 0 < index <= 2147483647:
            raise HelperError("The route lease link identity is invalid")
        state = validate_route_state({key: item for key, item in value.items() if key != "linkIndex"}, lease_id)
        state["linkIndex"] = index
        return state
    old_fields = {"version", "uuid", "uid", "hevUuid", "mode", "phase", "plan", "applied"}
    fields = {"version", "uuid", "uid", "tunnelUuid", "mode", "phase", "plan", "applied"}
    handoff_fields = fields | {"handoffConnections"}
    backend_fields = fields | {"dnsBackend"}
    if not isinstance(value, dict):
        raise HelperError("The route lease state is invalid")
    guard_bridge_returns = value.get("bridgeReturnGuards", False)
    if "bridgeReturnGuards" in value and guard_bridge_returns is not True:
        raise HelperError("The route lease Bridge guard journal is invalid")
    allowed_fields = set(value) - {"bridgeReturnGuards", "bridgeHostState", "bridgeProbeLookups", "dnsResolvedGuard", "startupGuardUuid"}
    if allowed_fields not in (old_fields, fields, handoff_fields, backend_fields, backend_fields | {"handoffConnections"}):
        raise HelperError("The route lease state is invalid")
    tunnel_uuid = value.get("tunnelUuid", value.get("hevUuid"))
    if (
        type(value["version"]) is not int
        or value["version"] != STATE_VERSION
        or value["mode"] != "routes"
        or value["uuid"] != lease_id
        or type(value["uid"]) is not int
        or value["uid"] <= 0
        or not isinstance(tunnel_uuid, str)
        or value["phase"] not in {"starting", "active", "stopping"}
    ):
        raise HelperError("The route lease state is invalid")
    tunnel_uuid = validate_uuid(tunnel_uuid)
    if tunnel_uuid == lease_id:
        raise HelperError("The route lease state is invalid")
    # Older journals have no FakeIP flag. Rebuild exactly the operations they installed.
    plan = validate_routes_request(value["plan"], restoring=True)
    if guard_bridge_returns and not plan["bridgeRouteTables"]:
        raise HelperError("The route lease Bridge guard journal is invalid")
    if "bridgeHostState" in value and not guard_bridge_returns:
        raise HelperError("The Bridge host journal requires its guarded route lease")
    bridge_host = validate_bridge_host_state(value["bridgeHostState"]) if "bridgeHostState" in value else None
    if "bridgeProbeLookups" in value and not guard_bridge_returns:
        raise HelperError("The Bridge probe journal requires its guarded route lease")
    bridge_probes = validate_bridge_probe_lookups(value["bridgeProbeLookups"], plan) if "bridgeProbeLookups" in value else None
    if bridge_probes and any(record["parentUuid"] in (lease_id, tunnel_uuid) for record in bridge_probes):
        raise HelperError("The Bridge probe parent lease identity is invalid")
    expected = planned_route_operations(plan, guard_bridge_returns)
    applied = value["applied"]
    if not isinstance(applied, list) or len(applied) > len(expected) or applied != expected[: len(applied)]:
        raise HelperError("The route lease state is invalid")
    if value["phase"] == "active" and applied != expected:
        raise HelperError("The route lease state is invalid")
    dns_backend = value.get("dnsBackend")
    has_dns_backend = "dnsBackend" in value
    has_applied_dns = any(op["kind"] == "dns" for op in applied)
    if dns_backend not in (None, "resolved", "nftables", "resolved-guarded") or (
        has_applied_dns and has_dns_backend and dns_backend is None
    ):
        raise HelperError("The route lease state is invalid")
    result = {
        "version": STATE_VERSION,
        "uuid": lease_id,
        "uid": value["uid"],
        "tunnelUuid": tunnel_uuid,
        "mode": "routes",
        "phase": value["phase"],
        "plan": plan,
        "applied": applied,
        **({"bridgeReturnGuards": True} if guard_bridge_returns else {}),
        **({"bridgeHostState": bridge_host} if bridge_host is not None else {}),
        **({"bridgeProbeLookups": bridge_probes} if bridge_probes is not None else {}),
    }
    if "startupGuardUuid" in value:
        guard_uuid = validate_uuid(value["startupGuardUuid"])
        if (guard_uuid in (lease_id, tunnel_uuid) or plan["bridgeRouteTables"] or plan["consentHandover"] or
                (plan["externalTunnel"] and plan["interfaceName"] != POLICY_TUN_INTERFACE)):
            raise HelperError("The route startup guard identity is invalid")
        result["startupGuardUuid"] = guard_uuid
    if has_dns_backend or not has_applied_dns:
        result["dnsBackend"] = dns_backend
    resolved_guard = validate_resolved_guard_journal(value, dns_backend, has_applied_dns)
    if resolved_guard is not None:
        result["dnsResolvedGuard"] = resolved_guard
    if "handoffConnections" in value:
        result["handoffConnections"] = validate_handoff_connections(value["handoffConnections"])
    else:
        result["handoffConnections"] = []
    return result


def validate_handoff_connections(value):
    if not isinstance(value, list) or len(value) > 8:
        raise HelperError("The NetworkManager handover lease is invalid")
    if any(isinstance(connection, dict) and "unit" in connection for connection in value):
        if len(value) != 1:
            raise HelperError("A systemd handover can journal only one VPN")
        return [validate_systemd_vpn_handoff(value[0])]
    connections = []
    seen = set()
    for connection in value:
        if not isinstance(connection, dict) or set(connection) != {"uuid", "type", "device"}:
            raise HelperError("The NetworkManager handover lease is invalid")
        connection_uuid = validate_uuid(connection["uuid"])
        connection_type = connection["type"]
        device = connection["device"]
        if (
            connection_uuid in seen
            or connection_type not in {"vpn", "wireguard"}
            or not isinstance(device, str)
            or not re.fullmatch(r"[A-Za-z0-9_.-]{1,15}", device)
        ):
            raise HelperError("The NetworkManager handover lease is invalid")
        seen.add(connection_uuid)
        connections.append({"uuid": connection_uuid, "type": connection_type, "device": device})
    return connections


def validate_native_tun_identity(value):
    required = value.get("nativeIdentityRequired", False)
    if "nativeIdentityRequired" in value and required is not True:
        raise HelperError("The native TUN identity journal is invalid")
    index = value.get("linkIndex")
    if "linkIndex" in value and (type(index) is not int or not 0 < index <= 2147483647):
        raise HelperError("The native TUN link identity is invalid")
    if required and value["phase"] == "active" and index is None:
        raise HelperError("The active native TUN link identity is missing")
    return {
        **({"nativeIdentityRequired": True} if required else {}),
        **({"linkIndex": index} if index is not None else {}),
    }


def validate_fptn_tun_state(value, lease_id):
    fields = {"version", "uuid", "uid", "mode", "phase", "interfaceName"}
    if not isinstance(value, dict) or set(value) - {"nativeIdentityRequired", "linkIndex"} not in (
        fields, fields | {"policyGroupId"}
    ):
        raise HelperError("The FPTN TUN lease state is invalid")
    if (
        type(value["version"]) is not int
        or value["version"] != STATE_VERSION
        or value["uuid"] != lease_id
        or type(value["uid"]) is not int
        or value["uid"] <= 0
        or value["mode"] != "fptn-tun"
        or value["phase"] not in {"starting", "active", "stopping"}
        or value["interfaceName"] != "ozero-fptn"
    ):
        raise HelperError("The FPTN TUN lease state is invalid")
    return {
        "version": STATE_VERSION,
        "uuid": lease_id,
        "uid": value["uid"],
        "mode": "fptn-tun",
        "phase": value["phase"],
        "interfaceName": "ozero-fptn",
        **({"policyGroupId": validate_uuid(value["policyGroupId"])} if "policyGroupId" in value else {}),
        **validate_native_tun_identity(value),
    }


def validate_urnetwork_tun_state(value, lease_id):
    fields = {"version", "uuid", "uid", "mode", "phase", "interfaceName", "addresses", "mtu"}
    if not isinstance(value, dict) or set(value) - {"nativeIdentityRequired", "linkIndex"} not in (
        fields, fields | {"policyGroupId"}
    ):
        raise HelperError("The URnetwork TUN lease state is invalid")
    request = validate_urnetwork_tun_request({
        "version": PLAN_VERSION,
        "mode": "urnetwork-tun",
        "interfaceName": value.get("interfaceName"),
        "addresses": value.get("addresses"),
        "mtu": value.get("mtu"),
    })
    if (
        type(value["version"]) is not int
        or value["version"] != STATE_VERSION
        or value["uuid"] != lease_id
        or type(value["uid"]) is not int
        or value["uid"] <= 0
        or value["mode"] != "urnetwork-tun"
        or value["phase"] not in {"starting", "active", "stopping"}
    ):
        raise HelperError("The URnetwork TUN lease state is invalid")
    return {
        "version": STATE_VERSION,
        "uuid": lease_id,
        "uid": value["uid"],
        "mode": "urnetwork-tun",
        "phase": value["phase"],
        "interfaceName": request["interfaceName"],
        "addresses": request["addresses"],
        "mtu": request["mtu"],
        **({"policyGroupId": validate_uuid(value["policyGroupId"])} if "policyGroupId" in value else {}),
        **validate_native_tun_identity(value),
    }


def policy_parent_journal(value, lease_id):
    if "parentUuids" in value:
        parents = [validate_uuid(item) for item in require_list(
            value["parentUuids"], 1, BRIDGE_TABLE_INDEX_COUNT, "Policy TUN parent leases are invalid",
        )]
        if len(set(parents)) != len(parents) or lease_id in parents:
            raise HelperError("Policy TUN parent leases are invalid")
        return {"parentUuids": parents}
    parent = value["parentUuid"]
    if parent is not None:
        parent = validate_uuid(parent)
        if parent == lease_id:
            raise HelperError("Policy TUN parent leases are invalid")
    return {"parentUuid": parent}


def policy_parent_ids(state):
    # Older installed helpers journaled one parent. Never invalidate their
    # active records during package upgrade or crash recovery.
    return state.get("parentUuids", [state["parentUuid"]] if state.get("parentUuid") is not None else [])


def validate_singbox_tun_state(value, lease_id):
    fields = {"version", "uuid", "uid", "mode", "phase", "interfaceName", "addresses", "mtu"}
    optional = {"byeDpiUuid", "classifierUuid", "classifierAuxiliary"}
    if not isinstance(value, dict) or set(value) - optional not in (fields | {"parentUuid"}, fields | {"parentUuids"}):
        raise HelperError("The sing-box TUN lease state is invalid")
    parents = policy_parent_journal(value, lease_id)
    byedpi = validate_uuid(value["byeDpiUuid"]) if "byeDpiUuid" in value else None
    if byedpi is not None and (byedpi == lease_id or byedpi in policy_parent_ids(parents)):
        raise HelperError("The sing-box TUN ByeDPI lease identity is invalid")
    classifier = validate_uuid(value["classifierUuid"]) if "classifierUuid" in value else None
    if classifier is not None and classifier in {lease_id, byedpi, *policy_parent_ids(parents)}:
        raise HelperError("The sing-box classifier lease identity is invalid")
    request = validate_singbox_tun_request({
        "version": PLAN_VERSION,
        "mode": "singbox-tun",
        "interfaceName": value.get("interfaceName"),
        "addresses": value.get("addresses"),
        "mtu": value.get("mtu"),
    })
    auxiliary = value.get("classifierAuxiliary")
    if "classifierAuxiliary" in value and (
        classifier is None or request["addresses"] != POLICY_TUN_ADDRESSES
        or not isinstance(auxiliary, dict) or set(auxiliary) != {"table", "linkIndex"}
        or type(auxiliary["table"]) is not int or auxiliary["table"] != CLASSIFIER_IPV6_ROUTE_TABLE
        or type(auxiliary["linkIndex"]) is not int or not 0 < auxiliary["linkIndex"] <= 0x7fffffff
    ):
        raise HelperError("The sing-box classifier auxiliary route lease is invalid")
    if (
        type(value["version"]) is not int
        or value["version"] != STATE_VERSION
        or value["uuid"] != lease_id
        or type(value["uid"]) is not int
        or value["uid"] <= 0
        or value["mode"] != "singbox-tun"
        or value["phase"] not in {"starting", "active", "stopping"}
    ):
        raise HelperError("The sing-box TUN lease state is invalid")
    return {
        "version": STATE_VERSION,
        "uuid": lease_id,
        "uid": value["uid"],
        "mode": "singbox-tun",
        "phase": value["phase"],
        "interfaceName": request["interfaceName"],
        "addresses": request["addresses"],
        "mtu": request["mtu"],
        **parents,
        **({"byeDpiUuid": byedpi} if byedpi is not None else {}),
        **({"classifierUuid": classifier} if classifier is not None else {}),
        **({"classifierAuxiliary": auxiliary} if auxiliary is not None else {}),
    }


def validate_hev_state(value, lease_id):
    fields = {
        "version",
        "uuid",
        "uid",
        "mode",
        "phase",
        "interfaceName",
        "configName",
        "pid",
        "startTicks",
    }
    if not isinstance(value, dict) or set(value) != fields:
        raise HelperError("The HEV lease state is invalid")
    if (
        type(value["version"]) is not int
        or value["version"] != STATE_VERSION
        or value["uuid"] != lease_id
        or type(value["uid"]) is not int
        or value["uid"] <= 0
        or value["mode"] != "hev"
        or value["phase"] not in {"starting", "active", "failed", "stopping", "untracked"}
    ):
        raise HelperError("The HEV lease state is invalid")
    interface_name = validate_interface_name(value["interfaceName"])
    if value["configName"] != "hev-" + lease_id + ".yaml":
        raise HelperError("The HEV lease state is invalid")
    pid = value["pid"]
    start_ticks = value["startTicks"]
    if pid is not None and (type(pid) is not int or pid <= 1):
        raise HelperError("The HEV lease state is invalid")
    if start_ticks is not None and (type(start_ticks) is not int or start_ticks < 0):
        raise HelperError("The HEV lease state is invalid")
    if value["phase"] == "untracked":
        if pid is None or start_ticks is not None:
            raise HelperError("An untracked lease must contain only the child PID")
    elif (pid is None) != (start_ticks is None):
        raise HelperError("The HEV lease state is invalid")
    if value["phase"] in {"active", "failed"} and pid is None:
        raise HelperError("The HEV lease state is invalid")
    return {
        "version": STATE_VERSION,
        "uuid": lease_id,
        "uid": value["uid"],
        "mode": "hev",
        "phase": value["phase"],
        "interfaceName": interface_name,
        "configName": value["configName"],
        "pid": pid,
        "startTicks": start_ticks,
    }


def validate_warp_state(value, lease_id):
    if isinstance(value, dict) and "dnsGuardFingerprint" in value:
        fingerprint = value["dnsGuardFingerprint"]
        if not isinstance(fingerprint, str) or re.fullmatch(r"[0-9a-f]{64}", fingerprint) is None:
            raise HelperError("The WARP DNS guard fingerprint is invalid")
        state = validate_warp_state({key: item for key, item in value.items() if key != "dnsGuardFingerprint"}, lease_id)
        if state.get("dnsBackend") != "nftables" or state["dnsApplied"] is not True or state["plan"]["egressOnly"]:
            raise HelperError("The WARP DNS guard fingerprint requires its active nftables DNS lease")
        state["dnsGuardFingerprint"] = fingerprint
        return state
    if isinstance(value, dict) and "egressFamilies" in value:
        state = validate_warp_state({key: item for key, item in value.items() if key != "egressFamilies"}, lease_id)
        families = value["egressFamilies"]
        address_families = {ipaddress.ip_interface(address).version for address in state["plan"]["addresses"]}
        if (
            not state["plan"]["egressOnly"] or not isinstance(families, list)
            or len(families) not in (1, 2) or any(type(family) is not int for family in families)
            or families not in ([4], [6], [4, 6]) or not set(families).issubset(address_families)
        ):
            raise HelperError("The WARP egress peer families are invalid")
        state["egressFamilies"] = families
        return state
    if isinstance(value, dict) and "policyGroupId" in value:
        group = validate_uuid(value["policyGroupId"])
        state = validate_warp_state({key: item for key, item in value.items() if key != "policyGroupId"}, lease_id)
        if not state["plan"]["egressOnly"]:
            raise HelperError("A policy group requires an egress-only WARP lease")
        state["policyGroupId"] = group
        return state
    if isinstance(value, dict) and "preserveOnConflict" in value:
        preserve = value["preserveOnConflict"]
        if type(preserve) is not bool or value.get("phase") != "stopping":
            raise HelperError("The WARP lease state is invalid")
        state = validate_warp_state({key: item for key, item in value.items() if key != "preserveOnConflict"}, lease_id)
        state["preserveOnConflict"] = preserve
        return state
    if isinstance(value, dict) and "linkIndex" in value:
        index = value["linkIndex"]
        if type(index) is not int or not 0 < index <= 2147483647:
            raise HelperError("The route lease link identity is invalid")
        state = validate_warp_state({key: item for key, item in value.items() if key != "linkIndex"}, lease_id)
        state["linkIndex"] = index
        return state
    fields = {
        "version", "uuid", "uid", "mode", "phase", "interfaceName", "socketName", "pid", "startTicks",
        "plan", "dnsServers", "dnsApplied", "applied",
    }
    backend_fields = fields | {"dnsBackend"}
    handoff_fields = fields | {"handoffConnections"}
    if not isinstance(value, dict) or set(value) - {"dnsResolvedGuard"} not in (
        fields, handoff_fields, backend_fields, backend_fields | {"handoffConnections"}
    ):
        raise HelperError("The WARP lease state is invalid")
    if (
        type(value["version"]) is not int
        or value["version"] != STATE_VERSION
        or value["uuid"] != lease_id
        or type(value["uid"]) is not int
        or value["uid"] <= 0
        or value["mode"] != "warp"
        or value["phase"] not in {"starting", "active", "failed", "stopping"}
    ):
        raise HelperError("The WARP lease state is invalid")
    interface_name = validate_interface_name(value["interfaceName"])
    if value["socketName"] != interface_name + ".sock":
        raise HelperError("The WARP lease state is invalid")
    plan_value = value["plan"]
    if not isinstance(plan_value, dict) or plan_value.get("mode") != "routes":
        raise HelperError("The WARP lease state is invalid")
    plan = validate_routes_request(plan_value, allow_egress_only=True)
    if plan["interfaceName"] != interface_name:
        raise HelperError("The WARP lease state is invalid")
    raw_dns = require_list(value["dnsServers"], 1, 8, "The WARP lease state is invalid")
    dns_servers = []
    for raw in raw_dns:
        try:
            canonical = ipaddress.ip_address(raw).compressed
        except (ValueError, TypeError):
            raise HelperError("The WARP lease state is invalid") from None
        dns_servers.append(canonical)
    if len(set(dns_servers)) != len(dns_servers) or type(value["dnsApplied"]) is not bool:
        raise HelperError("The WARP lease state is invalid")
    dns_backend = value.get("dnsBackend")
    has_dns_backend = "dnsBackend" in value
    has_applied_dns = value["dnsApplied"]
    if dns_backend not in (None, "resolved", "nftables", "resolved-guarded") or (
        has_applied_dns and has_dns_backend and dns_backend is None
    ):
        raise HelperError("The WARP lease state is invalid")
    pid = value["pid"]
    start_ticks = value["startTicks"]
    if pid is not None and (type(pid) is not int or pid <= 1):
        raise HelperError("The WARP lease state is invalid")
    if start_ticks is not None and (type(start_ticks) is not int or start_ticks < 0):
        raise HelperError("The WARP lease state is invalid")
    if (pid is None) != (start_ticks is None):
        raise HelperError("The WARP lease state is invalid")
    expected = planned_route_operations(plan)
    applied = value["applied"]
    if not isinstance(applied, list) or len(applied) > len(expected) or applied != expected[: len(applied)]:
        raise HelperError("The WARP lease state is invalid")
    if value["phase"] == "active" and (
        pid is None or applied != expected or (not value["dnsApplied"] and not plan["egressOnly"])
    ):
        raise HelperError("The WARP lease state is invalid")
    result = {
        "version": STATE_VERSION,
        "uuid": lease_id,
        "uid": value["uid"],
        "mode": "warp",
        "phase": value["phase"],
        "interfaceName": interface_name,
        "socketName": value["socketName"],
        "pid": pid,
        "startTicks": start_ticks,
        "plan": plan,
        "dnsServers": dns_servers,
        "dnsApplied": value["dnsApplied"],
        "applied": applied,
    }
    if has_dns_backend or not has_applied_dns:
        result["dnsBackend"] = dns_backend
    resolved_guard = validate_resolved_guard_journal(value, dns_backend, has_applied_dns)
    if resolved_guard is not None:
        if plan["egressOnly"]:
            raise HelperError("An egress-only WARP lease cannot own the resolver guard")
        result["dnsResolvedGuard"] = resolved_guard
    result["handoffConnections"] = validate_handoff_connections(value.get("handoffConnections", []))
    return result


def validate_bydpi_state(value, lease_id):
    fields = {
        "version", "uuid", "uid", "mode", "phase", "listenPort", "pid", "startTicks",
    }
    if not isinstance(value, dict) or set(value) != fields:
        raise HelperError("The ByeDPI lease state is invalid")
    if (
        type(value["version"]) is not int
        or value["version"] != STATE_VERSION
        or value["uuid"] != lease_id
        or type(value["uid"]) is not int
        or value["uid"] <= 0
        or value["mode"] != "byedpi"
        or value["phase"] not in {"starting", "active", "failed", "stopping", "untracked"}
        or type(value["listenPort"]) is not int
        or not 1024 <= value["listenPort"] <= 65535
    ):
        raise HelperError("The ByeDPI lease state is invalid")
    pid = value["pid"]
    start_ticks = value["startTicks"]
    if pid is not None and (type(pid) is not int or pid <= 1):
        raise HelperError("The ByeDPI lease state is invalid")
    if start_ticks is not None and (type(start_ticks) is not int or start_ticks < 0):
        raise HelperError("The ByeDPI lease state is invalid")
    if value["phase"] == "untracked":
        if pid is None or start_ticks is not None:
            raise HelperError("An untracked lease must contain only the child PID")
    elif (pid is None) != (start_ticks is None):
        raise HelperError("The ByeDPI lease state is invalid")
    if value["phase"] in {"active", "failed"} and pid is None:
        raise HelperError("The ByeDPI lease state is invalid")
    return {
        "version": STATE_VERSION,
        "uuid": lease_id,
        "uid": value["uid"],
        "mode": "byedpi",
        "phase": value["phase"],
        "listenPort": value["listenPort"],
        "pid": pid,
        "startTicks": start_ticks,
    }


def validate_tgwss_underlay_state(value, lease_id):
    if isinstance(value, dict) and "linkIndex" in value:
        index = value["linkIndex"]
        if type(index) is not int or not 0 < index <= 2147483647:
            raise HelperError("The TGWSS underlay route lease is invalid")
        state = validate_tgwss_underlay_state({key: item for key, item in value.items() if key != "linkIndex"}, lease_id)
        state["linkIndex"] = index
        return state
    fields = {
        "version", "uuid", "uid", "mode", "phase", "interfaceName", "parentUuid", "pid", "startTicks", "applied",
    }
    if not isinstance(value, dict) or set(value) not in (fields, fields | {"fullFallback", "ipv6Enabled"}):
        raise HelperError("The TGWSS underlay route lease is invalid")
    full_fallback = value.get("fullFallback", False)
    ipv6_enabled = value.get("ipv6Enabled", False)
    if "fullFallback" in value and (full_fallback is not True or type(ipv6_enabled) is not bool):
        raise HelperError("The TGWSS underlay route lease is invalid")
    if (
        type(value["version"]) is not int
        or value["version"] != STATE_VERSION
        or value["uuid"] != lease_id
        or type(value["uid"]) is not int
        or value["uid"] <= 0
        or value["mode"] != "tgwss-warp-egress"
        or value["phase"] not in {"starting", "active", "stopping"}
    ):
        raise HelperError("The TGWSS underlay route lease is invalid")
    interface_name = validate_interface_name(value["interfaceName"])
    parent_uuid = validate_uuid(value["parentUuid"])
    pid = value["pid"]
    start_ticks = value["startTicks"]
    if pid is not None and (type(pid) is not int or pid <= 1):
        raise HelperError("The TGWSS underlay route lease is invalid")
    if start_ticks is not None and (type(start_ticks) is not int or start_ticks < 0):
        raise HelperError("The TGWSS underlay route lease is invalid")
    if (pid is None) != (start_ticks is None):
        raise HelperError("The TGWSS underlay route lease is invalid")
    expected = planned_tgwss_route_operations(interface_name, full_fallback, ipv6_enabled)
    legacy = [
        operation for operation in expected
        if not (operation["kind"] == "tgwss_target_route" and operation["value"] == TGWSS_WARP_DOH_IP + "/32")
    ]
    applied = value["applied"]
    if not isinstance(applied, list):
        raise HelperError("The TGWSS underlay route lease is invalid")
    plans = (expected,) if full_fallback else (expected, legacy)
    if not any(len(applied) <= len(plan) and applied == plan[: len(applied)] for plan in plans):
        raise HelperError("The TGWSS underlay route lease is invalid")
    if value["phase"] == "active" and (pid is None or applied not in plans):
        raise HelperError("The TGWSS underlay route lease is invalid")
    return {
        "version": STATE_VERSION,
        "uuid": lease_id,
        "uid": value["uid"],
        "mode": "tgwss-warp-egress",
        "phase": value["phase"],
        "interfaceName": interface_name,
        "parentUuid": parent_uuid,
        "pid": pid,
        "startTicks": start_ticks,
        "applied": applied,
        **({"fullFallback": True, "ipv6Enabled": ipv6_enabled} if full_fallback else {}),
    }


def validate_state(value, lease_id):
    if not isinstance(value, dict):
        raise HelperError("The route lease state is invalid")
    if value.get("dnsBackend") == "resolved-guarded" and (
        type(value.get("linkIndex")) is not int or not 0 < value["linkIndex"] <= 2147483647
    ):
        raise HelperError("The resolver guard link identity is invalid")
    if value.get("mode") == "startup-guard":
        return validate_startup_guard_state(value, lease_id)
    if value.get("mode") == "routes":
        return validate_route_state(value, lease_id)
    if value.get("mode") == "fptn-tun":
        return validate_fptn_tun_state(value, lease_id)
    if value.get("mode") == "urnetwork-tun":
        return validate_urnetwork_tun_state(value, lease_id)
    if value.get("mode") == "singbox-tun":
        return validate_singbox_tun_state(value, lease_id)
    if value.get("mode") == "hev":
        return validate_hev_state(value, lease_id)
    if value.get("mode") == "warp":
        return validate_warp_state(value, lease_id)
    if value.get("mode") == "tgwss-warp-egress":
        return validate_tgwss_underlay_state(value, lease_id)
    if value.get("mode") == "byedpi":
        return validate_bydpi_state(value, lease_id)
    raise HelperError("The route lease state is invalid")
