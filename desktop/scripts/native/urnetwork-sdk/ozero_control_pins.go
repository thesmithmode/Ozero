package sdk

import (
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

func ozeroParseControlPins(raw string, key *NetworkSpaceKey, values *NetworkSpaceValues) (map[string][]string, bool) {
    if len(raw) == 0 || len(raw) > 65536 || key.HostName != "ur.network" ||
        NormalEnvName(key.EnvName) != "main" || values.MigrationHostName != "bringyour.com" ||
        values.ApiUrl != "" || values.PlatformUrl != "" { return nil, false }
    var pins map[string][]string
    if json.Unmarshal([]byte(raw), &pins) != nil { return nil, false }
    allowed := map[string]bool{}
    for _, domain := range []string{key.HostName, values.MigrationHostName} {
        allowed[domain] = true
        for _, service := range []string{"api", "api-v4", "api-v6", "connect", "connect-v4", "connect-v6", "extender", "gossip"} {
            allowed[service+"."+domain] = true
        }
    }
    allowed["ur.io"] = true
    if len(pins) != len(allowed) { return nil, false }
    for host, addresses := range pins {
        if !allowed[host] || len(addresses) > 64 { return nil, false }
        for _, address := range addresses {
            parsed, err := netip.ParseAddr(address)
            if err != nil || parsed.Zone() != "" || parsed.IsUnspecified() || parsed.String() != address {
                return nil, false
            }
        }
    }
    for _, service := range []string{"api", "connect"} {
        if len(pins[ServiceHostName(key, values, service)]) == 0 { return nil, false }
    }
    return pins, true
}

func (self *NetworkSpace) ozeroDohSettings(values *NetworkSpaceValues) *connect.DohSettings {
    settings := spaceControlDohSettings(values)
    self.stateLock.Lock()
    defer self.stateLock.Unlock()
    if self.ozeroControlPins != nil {
        pins := make(map[string][]string, len(self.ozeroControlPins))
        for host, addresses := range self.ozeroControlPins { pins[host] = append([]string{}, addresses...) }
        settings.DnsResolverSettings.DohServerHostAddrs = pins
    }
    return settings
}
