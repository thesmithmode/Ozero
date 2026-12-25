package sdk

import (
    "context"
    "encoding/json"
    "net/netip"
    "testing"

    "github.com/urnetwork/connect"
)

func ozeroFixturePins(address string) string {
    pins := map[string][]string{"ur.io": {}}
    for _, domain := range []string{"ur.network", "bringyour.com"} {
        pins[domain] = []string{}
        for _, service := range []string{"api", "api-v4", "api-v6", "connect", "connect-v4", "connect-v6", "extender", "gossip"} {
            pins[service+"."+domain] = []string{}
        }
    }
    pins["api.bringyour.com"] = []string{address}
    pins["connect.bringyour.com"] = []string{address}
    data, _ := json.Marshal(pins)
    return string(data)
}

func TestOzeroControlPins(t *testing.T) {
    key := &NetworkSpaceKey{HostName: "ur.network", EnvName: "main"}
    values := &NetworkSpaceValues{MigrationHostName: "bringyour.com"}
    first, ok := ozeroParseControlPins(ozeroFixturePins("192.0.2.1"), key, values)
    if !ok { t.Fatal("valid snapshot rejected") }
    second, ok := ozeroParseControlPins(ozeroFixturePins("192.0.2.2"), key, values)
    if !ok { t.Fatal("second valid snapshot rejected") }
    for _, invalid := range []string{"{}", ozeroFixturePins("not-an-ip"), ozeroFixturePins("0.0.0.0")} {
        if _, ok := ozeroParseControlPins(invalid, key, values); ok { t.Fatal("invalid pins accepted") }
    }
    // No network transports are enabled: even a regression cannot contact a resolver.
    for _, tc := range []struct{ pins map[string][]string; want string }{{first, "192.0.2.1"}, {second, "192.0.2.2"}} {
        space := &NetworkSpace{ozeroControlPins: tc.pins}
        settings := space.ozeroDohSettings(values)
        settings.DnsResolverSettings.EnableRemoteDoh = false
        settings.DnsResolverSettings.EnableLocalDoh = false
        settings.DnsResolverSettings.EnableRemoteDns = false
        settings.DnsResolverSettings.EnableLocalDns = false
        cache := connect.NewDohCache(settings)
        got, authoritative := cache.QueryResult(context.Background(), "A", "api.bringyour.com")
        if !authoritative || len(got) != 1 || got[0] != netip.MustParseAddr(tc.want) {
            t.Fatalf("incorrect pinned A result: %v", got)
        }
        empty, authoritative := cache.QueryResult(context.Background(), "AAAA", "api.bringyour.com")
        if !authoritative || len(empty) != 0 { t.Fatal("empty family fell through") }
        missing, authoritative := cache.QueryResult(context.Background(), "A", "api.ur.network")
        if !authoritative || len(missing) != 0 { t.Fatal("empty host fell through") }
        cache.Close()
    }
}
