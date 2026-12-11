package main

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"strings"
	"testing"
	"time"
)

func loopbackRelay(t *testing.T) *relay {
	t.Helper()
	r := testRelay(t)
	interfaces, err := net.Interfaces()
	if err != nil {
		t.Fatal(err)
	}
	for _, iface := range interfaces {
		if iface.Flags&net.FlagLoopback != 0 && iface.Flags&net.FlagUp != 0 {
			r.interfaceIdx = iface.Index
			break
		}
	}
	if r.interfaceIdx == 0 {
		t.Fatal("no active loopback interface")
	}
	original := telegramIPs
	telegramIPs = map[string]bool{"127.0.0.1": true}
	t.Cleanup(func() { telegramIPs = original })
	return r
}

func captureEvents(t *testing.T) (<-chan string, *os.File) {
	t.Helper()
	reader, writer, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	old := os.Stdout
	os.Stdout = writer
	done := make(chan struct{})
	events := make(chan string, 4)
	go func() {
		defer close(done)
		defer close(events)
		scanner := bufio.NewScanner(reader)
		for scanner.Scan() {
			select {
			case events <- scanner.Text():
			default:
				t.Error("excess relay events")
				return
			}
		}
	}()
	t.Cleanup(func() {
		os.Stdout = old
		writer.Close()
		<-done
		reader.Close()
	})
	return events, writer
}

func nextEvent(t *testing.T, events <-chan string) string {
	t.Helper()
	select {
	case event, ok := <-events:
		if !ok {
			t.Fatal("unexpected end of control stream")
		}
		return event
	case <-time.After(10 * time.Second):
		t.Fatal("missing relay event")
		return ""
	}
}

func startHandler(t *testing.T, r *relay) net.Conn {
	t.Helper()
	server, client := net.Pipe()
	done := make(chan struct{})
	go func() { defer close(done); r.handle(server) }()
	t.Cleanup(func() {
		client.Close()
		r.shutdown()
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			t.Error("relay did not finish")
		}
	})
	if err := client.SetDeadline(time.Now().Add(15 * time.Second)); err != nil {
		t.Fatal(err)
	}
	return client
}

func authenticateClient(t *testing.T, client net.Conn, r *relay) {
	t.Helper()
	exchange := func(send, want []byte) {
		t.Helper()
		if err := writeAll(client, send); err != nil {
			t.Fatal(err)
		}
		got := make([]byte, len(want))
		if _, err := io.ReadFull(client, got); err != nil || !bytes.Equal(got, want) {
			t.Fatalf("reply %v err %v", got, err)
		}
	}
	exchange([]byte{5, 1, 2}, []byte{5, 2})
	exchange(authPacket(socksUser, r.token), []byte{1, 0})
}

func sendConnect(t *testing.T, r *relay, port int) net.Conn {
	t.Helper()
	client := startHandler(t, r)
	authenticateClient(t, client, r)
	if err := writeAll(client, []byte{5, 1, 0, 1, 127, 0, 0, 1, byte(port >> 8), byte(port)}); err != nil {
		t.Fatal(err)
	}
	return client
}

func expectDialFailure(t *testing.T, client net.Conn) {
	t.Helper()
	got, err := io.ReadAll(client)
	if err != nil || !bytes.Equal(got, []byte{5, 1, 0, 1, 0, 0, 0, 0, 0, 0}) {
		t.Fatalf("reply %v err %v", got, err)
	}
}

func listenLoopbackWSS(t *testing.T) *net.TCPListener {
	t.Helper()
	listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 443})
	if err != nil {
		t.Fatalf("loopback port 443 unavailable: %v", err)
	}
	return listener
}

func TestAllowedDialPreservesAnnouncedSocket(t *testing.T) {
	r := loopbackRelay(t)
	listener := listenLoopbackWSS(t)
	defer listener.Close()
	events, output := captureEvents(t)
	announcement := make(chan string, 1)
	go func() {
		defer close(announcement)
		event, ok := <-events
		if !ok {
			return
		}
		if strings.HasPrefix(event, "FLOW 1 ") {
			r.readCommands(bufio.NewReader(strings.NewReader("ALLOW 1\n")))
		}
		announcement <- event
	}()
	conn, err := r.dialTelegram(listener.Addr().(*net.TCPAddr))
	if err != nil {
		output.Close()
		t.Fatalf("dial after %q: %v", <-announcement, err)
	}
	defer conn.Close()
	local := conn.LocalAddr().(*net.TCPAddr)
	want := fmt.Sprintf("FLOW 1 %d 127.0.0.1 %d 127.0.0.1 443", r.interfaceIdx, local.Port)
	select {
	case event := <-announcement:
		if event != want || !local.IP.Equal(net.IPv4(127, 0, 0, 1)) {
			t.Fatalf("announced %q for local socket %v, want %q", event, local, want)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("connected without a flow announcement")
	}
	if err := conn.Close(); err != nil {
		t.Fatal(err)
	}
	if event := nextEvent(t, events); event != "CLOSED 1" {
		t.Fatalf("unexpected event %q", event)
	}
}

func TestLoopbackFlowDecision(t *testing.T) {
	for _, decision := range []string{"DENY", "CANCEL", "ALLOW"} {
		t.Run(decision, func(t *testing.T) {
			r := loopbackRelay(t)
			var listener *net.TCPListener
			if decision == "ALLOW" {
				listener = listenLoopbackWSS(t)
				defer listener.Close()
			}
			events, _ := captureEvents(t)
			client := sendConnect(t, r, 443)
			flow := nextEvent(t, events)
			var port int
			if _, err := fmt.Sscanf(flow, fmt.Sprintf("FLOW 1 %d 127.0.0.1 %%d 127.0.0.1 443", r.interfaceIdx), &port); err != nil || port <= 0 || port > 65535 {
				t.Fatalf("bad event %q", flow)
			}
			if decision == "CANCEL" {
				r.cancel()
			} else {
				r.readCommands(bufio.NewReader(strings.NewReader(decision + " 1\n")))
			}
			if decision != "ALLOW" {
				expectDialFailure(t, client)
			} else {
				reply := make([]byte, 10)
				if _, err := io.ReadFull(client, reply); err != nil || !bytes.Equal(reply, []byte{5, 0, 0, 1, 127, 0, 0, 1, byte(port >> 8), byte(port)}) {
					t.Fatalf("bound reply %v err %v", reply, err)
				}
				if err := listener.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
					t.Fatal(err)
				}
				peer, err := listener.AcceptTCP()
				if err != nil {
					t.Fatal(err)
				}
				defer peer.Close()
				if peer.RemoteAddr().String() != fmt.Sprintf("127.0.0.1:%d", port) {
					t.Fatal("flow tuple differs from accepted peer")
				}
				if err := peer.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
					t.Fatal(err)
				}
				for _, direction := range []struct {
					from, to net.Conn
					message  string
				}{{client, peer, "request"}, {peer, client, "response"}} {
					if err := writeAll(direction.from, []byte(direction.message)); err != nil {
						t.Fatal(err)
					}
					got := make([]byte, len(direction.message))
					if _, err := io.ReadFull(direction.to, got); err != nil || string(got) != direction.message {
						t.Fatalf("relayed %q err %v", got, err)
					}
				}
				peer.Close()
			}
			if event := nextEvent(t, events); event != "CLOSED 1" {
				t.Fatalf("unexpected event %q", event)
			}
			r.flowsMu.Lock()
			defer r.flowsMu.Unlock()
			if len(r.flows) != 0 || len(r.connections) != 0 {
				t.Fatal("flow state retained after close")
			}
		})
	}
}

func TestFlowAnnouncementFailure(t *testing.T) {
	r := loopbackRelay(t)
	_, output := captureEvents(t)
	if err := output.Close(); err != nil {
		t.Fatal(err)
	}
	client := sendConnect(t, r, 443)
	expectDialFailure(t, client)
	r.flowsMu.Lock()
	defer r.flowsMu.Unlock()
	if r.nextFlow.Load() != 1 || len(r.flows) != 0 || len(r.connections) != 0 {
		t.Fatal("failed announcement did not release flow")
	}
}

func TestRejectedDialDoesNotAllocateFlow(t *testing.T) {
	for _, tc := range []struct {
		name   string
		port   int
		cancel bool
	}{
		{"wrong port", 80, false}, {"cancelled route probe", 443, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r := loopbackRelay(t)
			if tc.cancel {
				r.cancel()
			}
			client := sendConnect(t, r, tc.port)
			expectDialFailure(t, client)
			if r.nextFlow.Load() != 0 {
				t.Fatal("unexpected flow allocation")
			}
		})
	}
}

type closeFailure struct{ net.Conn }

func (c closeFailure) Close() error {
	c.Conn.Close()
	return io.ErrUnexpectedEOF
}

func TestClosePreservesTransportError(t *testing.T) {
	r := testRelay(t)
	_, output := captureEvents(t)
	if err := output.Close(); err != nil {
		t.Fatal(err)
	}
	for _, broken := range []bool{false, true} {
		client, peer := net.Pipe()
		defer peer.Close()
		if broken {
			client = closeFailure{client}
		}
		r.addConnection(client)
		c := flowConn{Conn: client, relay: r, id: 7}
		err := c.Close()
		if err == nil || errors.Is(err, io.ErrUnexpectedEOF) != broken || len(r.connections) != 0 {
			t.Fatalf("broken=%v err=%v", broken, err)
		}
		if err := c.Close(); err != nil {
			t.Fatalf("repeated close: %v", err)
		}
	}
}

type cancellingListener struct {
	net.Listener
	ready  net.Conn
	cancel func()
}

func (l *cancellingListener) Accept() (net.Conn, error) {
	l.cancel()
	return l.ready, nil
}

func TestShutdownBetweenAcceptAndRegistration(t *testing.T) {
	r := testRelay(t)
	server, client := net.Pipe()
	defer client.Close()
	r.listener = &cancellingListener{Listener: r.listener, ready: server, cancel: r.cancel}
	r.wait.Add(1)
	r.accept()
	r.wait.Wait()
	_ = client.SetDeadline(time.Now().Add(time.Second))
	if _, err := client.Read(make([]byte, 1)); err != io.EOF || len(r.connections) != 0 {
		t.Fatalf("unreleased accepted socket: %v", err)
	}
}

func TestHandleMalformedRequests(t *testing.T) {
	for _, tc := range []struct {
		name          string
		authenticate  bool
		request, want []byte
	}{
		{"no authentication", false, []byte{5, 1, 0}, []byte{5, 255}},
		{"unsupported command", true, []byte{5, 2, 0, 1}, []byte{5, 2, 0, 1, 0, 0, 0, 0, 0, 0}},
		{"unsupported address type", true, []byte{5, 1, 0, 4}, []byte{5, 2, 0, 1, 0, 0, 0, 0, 0, 0}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r := testRelay(t)
			client := startHandler(t, r)
			if tc.authenticate {
				authenticateClient(t, client, r)
			}
			if err := writeAll(client, tc.request); err != nil {
				t.Fatal(err)
			}
			got, err := io.ReadAll(client)
			if err != nil || !bytes.Equal(got, tc.want) || r.nextFlow.Load() != 0 {
				t.Fatalf("reply %v err %v", got, err)
			}
		})
	}
}
