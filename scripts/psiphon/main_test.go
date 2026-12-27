package main

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
)

func TestClientProfileCannotControlRuntime(t *testing.T) {
	entry := hex.EncodeToString([]byte(`192.0.2.1    {"ipAddress":"192.0.2.1"}`))
	data := fmt.Sprintf(`{"SponsorId":"test","PropagationChannelId":"owner","TargetServerEntry":%q}`, entry)
	cfg, err := clientConfig([]byte(data))
	if err != nil {
		t.Fatal(err)
	}
	if !cfg.DisableLocalHTTPProxy || cfg.DisableLocalSocksProxy || cfg.ListenInterface != "" ||
		cfg.LocalSocksProxyPort != 0 || !cfg.DisableRemoteServerListFetcher || cfg.TargetServerEntry != entry {
		t.Fatal("expected a single, automatically bound loopback SOCKS listener and the selected server")
	}
	for _, bad := range []string{
		`{}`, data + `{}`, strings.Replace(data, entry, "aa", 1),
		strings.Replace(data, "owner", "", 1), strings.Replace(data, "test", "", 1),
		`{"ListenInterface":"any",` + data[1:], `{"LocalSocksProxyPort":1080,` + data[1:],
		`{"DataRootDirectory":"/tmp",` + data[1:], `{"command":"ignored",` + data[1:],
		strings.Replace(data, entry, hex.EncodeToString([]byte("not a server {")), 1),
		strings.Replace(data, entry, hex.EncodeToString([]byte(`0 0 0 0 {"ipAddress":"invalid"}`)), 1),
	} {
		if _, err := clientConfig([]byte(bad)); err == nil {
			t.Fatal("accepted invalid or unsafe runtime configuration")
		}
	}
}

func TestReadyNeedsPositiveTunnelAndPrivateListener(t *testing.T) {
	var output bytes.Buffer
	stopped := false
	var probes []int
	session := readiness{
		out: &output, cancel: func() { stopped = true },
		probe: func(port int) bool { probes = append(probes, port); return true },
	}
	notice := func(name string, data map[string]int) {
		event, _ := json.Marshal(map[string]any{"noticeType": name, "data": data})
		session.notice(event)
	}
	session.notice([]byte("not a notice"))
	notice("Tunnels", map[string]int{"count": 0})
	notice("ListeningHttpProxyPort", map[string]int{"port": 9050})
	notice("ListeningSocksProxyPort", map[string]int{"port": 12345})
	if output.Len() != 0 || len(probes) > 0 || stopped {
		t.Fatal("listener alone reported readiness")
	}
	notice("Tunnels", map[string]int{"count": 1})
	notice("Tunnels", map[string]int{"count": 2})
	if output.String() != "PSIPHON 12345\n" || len(probes) != 1 || probes[0] != 12345 {
		t.Fatal("expected exactly one authenticated readiness signal")
	}
	notice("Tunnels", map[string]int{"count": 0})
	if !stopped {
		t.Fatal("tunnel loss left the child running")
	}
}

func TestInvalidPortsOrFailedHandshakeNeverSignalReadiness(t *testing.T) {
	for _, port := range []int{0, 65536, 12345} {
		var output bytes.Buffer
		stopped := false
		session := readiness{
			out: &output, cancel: func() { stopped = true },
			probe: func(int) bool { return false },
		}
		session.notice([]byte(fmt.Sprintf(`{"noticeType":"ListeningSocksProxyPort","data":{"port":%d}}`, port)))
		session.notice([]byte(`{"noticeType":"Tunnels","data":{"count":1}}`))
		if output.Len() != 0 || !stopped {
			t.Fatal("did not fail closed")
		}
	}
}
