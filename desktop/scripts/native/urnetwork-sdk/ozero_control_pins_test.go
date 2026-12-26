package sdk

import (
    "context"
    "encoding/json"
    "net/netip"
    "os"
    "path/filepath"
    "strings"
    "testing"

    "github.com/urnetwork/connect"
)

func ozeroFixturePins(address string) string {
    pins := map[string][]string{"ur.io": {}, "alt.bringyour.com": {}}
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
    ipv6, ok := ozeroParseControlPins(ozeroFixturePins("2001:db8::1"), key, values)
    if !ok || ipv6["api.bringyour.com"][0] != "2001:db8::1" { t.Fatal("canonical IPv6 rejected") }
    if _, ok := ozeroParseControlPins(ozeroFixturePins("2001:0db8:0:0:0:0:0:1"), key, values); ok {
        t.Fatal("noncanonical IPv6 accepted")
    }
    ozeroTestPinnedManager(t, first, key)
    alternate := ozeroFixturePins("192.0.2.1")
    var altMap map[string][]string
    if err := json.Unmarshal([]byte(alternate), &altMap); err != nil { t.Fatal(err) }
    altMap["alt.bringyour.com"] = []string{"198.51.100.4"}
    encoded, err := json.Marshal(altMap)
    if err != nil { t.Fatal(err) }
    withAlt, ok := ozeroParseControlPins(string(encoded), key, values)
    if !ok || withAlt["alt.bringyour.com"][0] != "198.51.100.4" { t.Fatal("alternate pin rejected") }
    altSettings := (&NetworkSpace{ozeroControlPins: withAlt}).ozeroDohSettings(values)
    altSettings.DnsResolverSettings.EnableRemoteDoh = false
    altSettings.DnsResolverSettings.EnableLocalDoh = false
    altSettings.DnsResolverSettings.EnableRemoteDns = false
    altSettings.DnsResolverSettings.EnableLocalDns = false
    altCache := connect.NewDohCache(altSettings)
    alt, authoritative := altCache.QueryResult(context.Background(), "A", "alt.bringyour.com")
    if !authoritative || len(alt) != 1 || alt[0] != netip.MustParseAddr("198.51.100.4") {
        t.Fatal("alternate pin was not served")
    }
    altV6, authoritative := altCache.QueryResult(context.Background(), "AAAA", "alt.bringyour.com")
    if !authoritative || len(altV6) != 0 { t.Fatal("empty alternate IPv6 fell through") }
    altCache.Close()
    altMap["alt.ur.network"] = []string{"198.51.100.5"}
    encoded, err = json.Marshal(altMap)
    if err != nil { t.Fatal(err) }
    if _, ok := ozeroParseControlPins(string(encoded), key, values); ok { t.Fatal("unknown host accepted") }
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
        alt, authoritative := cache.QueryResult(context.Background(), "A", "alt.bringyour.com")
        if !authoritative || len(alt) != 0 { t.Fatal("empty alternate host fell through") }
        cache.Close()
    }
}

// A cancelled context and a disabled upstream extender client forbid network I/O.
func ozeroTestPinnedManager(t *testing.T, pins map[string][]string, key *NetworkSpaceKey) {
    t.Helper()
    old := SetExtenderNetworkClientEnabled(false)
    defer SetExtenderNetworkClientEnabled(old)
    oldNode, oldProvider := extenderNodeEnabled, extenderProvideRoleEnabled
    extenderNodeEnabled, extenderProvideRoleEnabled = false, false
    defer func() { extenderNodeEnabled, extenderProvideRoleEnabled = oldNode, oldProvider }()
    oldSeed := extenderSeedLoopDisabled.Swap(true)
    defer extenderSeedLoopDisabled.Store(oldSeed)
    previousConnectSettings := newNetworkSpaceConnectSettings
    newNetworkSpaceConnectSettings = func() *connect.ConnectSettings {
        settings := connect.DefaultConnectSettings()
        settings.Log = nil
        return settings
    }
    defer func() { newNetworkSpaceConnectSettings = previousConnectSettings }()
    previousConfigure := controlDohSettingsConfigure
    controlDohSettingsConfigure = func(settings *connect.DohSettings) { settings.DnsResolverSettings = nil }
    defer func() { controlDohSettingsConfigure = previousConfigure }()
    ctx, cancel := context.WithCancel(context.Background())
    cancel()
    storage := t.TempDir()
    values := &NetworkSpaceValues{
        Bundled: true, NetExposeServerIps: true, NetExposeServerHostNames: true,
        LinkHostName: "ur.io", MigrationHostName: "bringyour.com", Wallet: "solana",
    }
    unpinned := ozeroNewNetworkSpaceManager(ctx, "", true, nil)
    if unpinned == nil { t.Fatal("ordinary manager rejected") }
    unpinnedSpace := unpinned.UpdateNetworkSpaceValues(key, values)
    ozeroAssertSafeLoggers(t, unpinnedSpace)
    unpinned.Close()
    manager := ozeroNewNetworkSpaceManager(ctx, storage, true, pins)
    if manager == nil { t.Fatal("fresh manager rejected") }
    space := manager.UpdateNetworkSpaceValues(key, values)
    if space == nil { t.Fatal("fresh space rejected") }
    ozeroAssertApiPins(t, space, "192.0.2.1")
    manager.Close()
    file := filepath.Join(storage, ".network_spaces")
    persisted, err := os.ReadFile(file)
    if err != nil { t.Fatal(err) }
    if strings.Contains(string(persisted), "192.0.2.1") { t.Fatal("pins leaked to persisted space") }
    restored := ozeroNewNetworkSpaceManager(ctx, storage, true, pins)
    if restored == nil { t.Fatal("previous Ozero space rejected") }
    restoredSpace := restored.GetNetworkSpace(key)
    if restoredSpace == nil { t.Fatal("previous Ozero space not restored") }
    ozeroAssertApiPins(t, restoredSpace, "192.0.2.1")
    updated := restored.UpdateNetworkSpaceValues(key, values)
    if updated == nil { t.Fatal("previous Ozero space cannot update") }
    ozeroAssertApiPins(t, updated, "192.0.2.1")
    beforeUpdate, err := os.ReadFile(file)
    if err != nil { t.Fatal(err) }
    badValues := *values
    badValues.AltUrl = "https://other.invalid"
    if restored.UpdateNetworkSpaceValues(key, &badValues) != nil { t.Fatal("incompatible update accepted") }
    if updated.applyInPlaceValues(&badValues) { t.Fatal("incompatible in-place update accepted") }
    if restored.MigrateNetworkSpace(key, &NetworkSpaceKey{HostName: "other.invalid", EnvName: "main"}) {
        t.Fatal("incompatible migration accepted")
    }
    afterUpdate, err := os.ReadFile(file)
    if err != nil || string(afterUpdate) != string(beforeUpdate) { t.Fatal("rejected update changed stored state") }
    ozeroAssertApiPins(t, restored.GetNetworkSpace(key), "192.0.2.1")
    restored.Close()
    incompatible := networkSpaceManagerState{NetworkSpaces: []*networkSpaceState{
        {Key: *key, Values: *values},
        {Key: *key, Values: NetworkSpaceValues{MigrationHostName: "bringyour.com", ApiUrl: "https://other.invalid"}},
    }}
    data, err := json.Marshal(incompatible)
    if err != nil { t.Fatal(err) }
    if err := os.WriteFile(file, data, 0600); err != nil { t.Fatal(err) }
    created := 0
    hook := func() { created++ }
    testingExtenderDirectoryBuilt.Store(&hook)
    defer testingExtenderDirectoryBuilt.Store(nil)
    if bad := ozeroNewNetworkSpaceManager(ctx, storage, true, pins); bad != nil {
        bad.Close()
        t.Fatal("incompatible restored space accepted")
    }
    if created != 0 { t.Fatal("incompatible restore constructed a space before refusal") }
    after, err := os.ReadFile(file)
    if err != nil || string(after) != string(data) { t.Fatal("incompatible state was changed") }
}

func ozeroAssertApiPins(t *testing.T, space *NetworkSpace, address string) {
    t.Helper()
    if space == nil || space.GetApi() == nil || space.GetApi().clientStrategy != space.clientStrategy {
        t.Fatal("API does not use the pinned client strategy")
    }
    ozeroAssertSafeLoggers(t, space)
    settings := space.GetApi().clientStrategy.DohSettings()
    if settings == nil || settings.DnsResolverSettings == nil ||
        len(settings.DnsResolverSettings.DohServerHostAddrs["api.bringyour.com"]) != 1 ||
        settings.DnsResolverSettings.DohServerHostAddrs["api.bringyour.com"][0] != address {
        t.Fatal("API strategy lacks the initial pinned address")
    }
}

func ozeroAssertSafeLoggers(t *testing.T, space *NetworkSpace) {
    t.Helper()
    if space == nil || space.log == nil || space.clientStrategySettings == nil ||
        space.clientStrategySettings.Log == nil || space.clientStrategySettings.ConnectSettings.Log == nil {
        t.Fatal("space and client settings must carry a safe logger")
    }
}
