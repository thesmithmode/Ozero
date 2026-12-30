package sdk

import (
    "context"
    "encoding/json"
    "net/netip"

    "github.com/urnetwork/connect"
)

// OzeroSetControlPins installs a per-space snapshot protected by the desktop route lease.
// The map is held only in memory and is never part of NetworkSpaceValues.
func (self *NetworkSpace) OzeroSetControlPins(raw string) bool {
    self.stateLock.Lock()
    key, values, closed := self.key, self.values, self.closed
    self.stateLock.Unlock()
    if closed { return false }
    pins, ok := ozeroParseControlPins(raw, &key, &values)
    if !ok { return false }
    self.stateLock.Lock()
    if self.closed { self.stateLock.Unlock(); return false }
    self.ozeroControlPins = pins
    current := self.values
    self.stateLock.Unlock()
    self.clientStrategy.SetInternalDohSettings(self.ozeroDohSettings(&current))
    return true
}

func ozeroCompatibleControlSpace(key *NetworkSpaceKey, values *NetworkSpaceValues) bool {
    return key != nil && values != nil && key.HostName == "ur.network" &&
        NormalEnvName(key.EnvName) == "main" && values.MigrationHostName == "bringyour.com" &&
        ozeroHasDefaultControlEndpoints(values)
}

func ozeroHasDefaultControlEndpoints(values *NetworkSpaceValues) bool {
    return values.ApiUrl == "" && values.PlatformUrl == "" && values.AltUrl == "" &&
        values.ExtenderDnsName == "" && values.GossipUrl == "" && values.NetExtender == nil && values.SnChain == nil &&
        len(values.ExtenderHosts) == 0 && len(values.ExtenderSeedMirrors) == 0 && values.Vless == nil &&
        len(values.ControlDohUrlsIpv4) == 0 && len(values.ControlDohUrlsIpv6) == 0
}

func ozeroClonePins(pins map[string][]string) map[string][]string {
    if pins == nil { return nil }
    copy := make(map[string][]string, len(pins))
    for host, addresses := range pins { copy[host] = append([]string{}, addresses...) }
    return copy
}

// The manager owns an immutable snapshot before it restores any persisted space.
func NewOzeroPinnedNetworkSpaceManager(storagePath string, raw string) *NetworkSpaceManager {
    key := &NetworkSpaceKey{HostName: "ur.network", EnvName: "main"}
    values := &NetworkSpaceValues{MigrationHostName: "bringyour.com"}
    pins, ok := ozeroParseControlPins(raw, key, values)
    if !ok { return nil }
    return ozeroNewNetworkSpaceManager(context.Background(), storagePath, true, pins)
}

func ozeroParseControlPins(raw string, key *NetworkSpaceKey, values *NetworkSpaceValues) (map[string][]string, bool) {
    if len(raw) == 0 || len(raw) > 65536 || !ozeroCompatibleControlSpace(key, values) { return nil, false }
    var pins map[string][]string
    if json.Unmarshal([]byte(raw), &pins) != nil { return nil, false }
    allowed := ozeroControlPinHosts(key.HostName, values.MigrationHostName)
    if len(pins) != len(allowed) { return nil, false }
    for host, addresses := range pins {
        if !allowed[host] || !ozeroValidControlPinAddresses(addresses) {
            return nil, false
        }
    }
    for _, service := range []string{"api", "connect"} {
        if len(pins[ServiceHostName(key, values, service)]) == 0 { return nil, false }
    }
    return pins, true
}

func ozeroControlPinHosts(host, migrationHost string) map[string]bool {
    allowed := map[string]bool{"ur.io": true, "alt.bringyour.com": true}
    for _, domain := range []string{host, migrationHost} {
        allowed[domain] = true
        for _, service := range []string{"api", "api-v4", "api-v6", "connect", "connect-v4", "connect-v6", "extender", "gossip"} {
            allowed[service+"."+domain] = true
        }
    }
    return allowed
}

func ozeroValidControlPinAddresses(addresses []string) bool {
    if len(addresses) > 64 { return false }
    for _, address := range addresses {
        parsed, err := netip.ParseAddr(address)
        if err != nil || parsed.Zone() != "" || parsed.IsUnspecified() || parsed.String() != address {
            return false
        }
    }
    return true
}

func (self *NetworkSpace) ozeroDohSettings(values *NetworkSpaceValues) *connect.DohSettings {
    settings := spaceControlDohSettings(values)
    self.stateLock.Lock()
    defer self.stateLock.Unlock()
    if self.ozeroControlPins != nil {
        if settings.DnsResolverSettings == nil { settings.DnsResolverSettings = connect.DefaultDnsResolverSettings() }
        pins := make(map[string][]string, len(self.ozeroControlPins))
        for host, addresses := range self.ozeroControlPins { pins[host] = append([]string{}, addresses...) }
        settings.DnsResolverSettings.DohServerHostAddrs = pins
    }
    return settings
}
