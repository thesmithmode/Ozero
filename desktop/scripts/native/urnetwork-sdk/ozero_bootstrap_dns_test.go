package connect

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"slices"
	"sync/atomic"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
)

type ozeroDohTransport struct {
	answer bool
	calls  atomic.Int32
}

func (transport *ozeroDohTransport) RoundTrip(request *http.Request) (*http.Response, error) {
	transport.calls.Add(1)
	if !transport.answer {
		return nil, errors.New("DoH unavailable")
	}
	wire, err := base64.RawURLEncoding.DecodeString(request.URL.Query().Get("dns"))
	if err != nil {
		return nil, err
	}
	var message dnsmessage.Message
	if err := message.Unpack(wire); err != nil {
		return nil, err
	}
	if len(message.Questions) != 1 || message.Questions[0].Type != dnsmessage.TypeA {
		return nil, errors.New("unexpected DNS question")
	}
	message.Header.Response = true
	message.Header.RecursionAvailable = true
	message.Answers = []dnsmessage.Resource{{
		Header: dnsmessage.ResourceHeader{
			Name: message.Questions[0].Name, Type: dnsmessage.TypeA,
			Class: dnsmessage.ClassINET, TTL: 60,
		},
		Body: &dnsmessage.AResource{A: [4]byte{192, 0, 2, 30}},
	}}
	wire, err = message.Pack()
	if err != nil {
		return nil, err
	}
	return &http.Response{
		StatusCode: http.StatusOK,
		Header:     http.Header{"Content-Type": []string{"application/dns-message"}},
		Body:       io.NopCloser(bytes.NewReader(wire)),
		Request:    request,
	}, nil
}

// Both the encrypted transport and the plain-DNS fallback are in-memory fakes.
func TestOzeroBootstrapDns(t *testing.T) {
	for _, answer := range []bool{false, true} {
		transport := &ozeroDohTransport{answer: answer}
		var plainCalls atomic.Int32
		settings := IngressDohSettings("", nil, nil)
		settings.DohServerStagger = 0
		cache := NewDohCache(internalDohSettings(settings, []string{"example.test"}))
		cache.remoteClient.httpClient = &http.Client{Transport: transport}
		cache.bootstrapLookupIP = func(context.Context, string, string) ([]net.IP, error) {
			plainCalls.Add(1)
			return []net.IP{net.ParseIP("192.0.2.99")}, nil
		}
		addresses, _ := cache.QueryResult(context.Background(), "A", "api.example.test")
		cache.Close()
		if answer && !slices.Equal(addresses, []netip.Addr{netip.MustParseAddr("192.0.2.30")}) {
			t.Fatalf("DoH answer: %v", addresses)
		}
		if !answer && len(addresses) != 0 {
			t.Fatalf("blocked DoH returned %v", addresses)
		}
		if transport.calls.Load() == 0 || plainCalls.Load() != 0 {
			t.Fatalf("DoH calls: %d; plain DNS calls: %d", transport.calls.Load(), plainCalls.Load())
		}
	}
}
