package main

import (
	"bufio"
	"context"
	"errors"
	"io"
	"net"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"testing"
	"time"
)

// Winsock initialization belongs to the entire process. Exercise its loss in
// a fresh test binary so other tests and their listeners remain unaffected.
func TestUnavailableWinsockRejectsStartupAndDial(t *testing.T) {
	const child = "OZERO_UNDERLAY_WINSOCK_CHILD"
	if os.Getenv(child) != "1" {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestUnavailableWinsockRejectsStartupAndDial$")
		cmd.Env = append(os.Environ(), child+"=1")
		cmd.Stdin = strings.NewReader("{\"version\":1,\"interfaceIndex\":1}\n")
		out, err := cmd.CombinedOutput()
		if err != nil {
			t.Fatalf("Winsock child failed: %v: %s", err, out)
		}
		if strings.Contains(string(out), "READY ") {
			t.Fatal("startup published readiness without a listener")
		}
		return
	}

	if err := syscall.WSACleanup(); err != nil {
		t.Fatalf("release process Winsock initialization: %v", err)
	}
	const notInitialized = syscall.Errno(10093) // WSANOTINITIALISED
	if err := run(); !errors.Is(err, notInitialized) {
		t.Fatalf("listener failure: %v", err)
	}
	dialer := flowDialer{ControlContext: func(context.Context, syscall.Handle) error {
		t.Fatal("socket setup ran after allocation failed")
		return nil
	}}
	target := &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 443}
	if conn, err := dialer.DialContext(context.Background(), "tcp4", target); conn != nil || !errors.Is(err, notInitialized) {
		t.Fatalf("unavailable Winsock dial: %v, %v", conn, err)
	}
}

func TestRefusedBoundConnectReleasesLocalPort(t *testing.T) {
	// Reserve an ephemeral destination without listening. No unrelated server
	// can take the port between choosing it and attempting the connection.
	reserved, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_STREAM, syscall.IPPROTO_TCP)
	if err != nil {
		t.Fatal(err)
	}
	defer syscall.Closesocket(reserved)
	loopback := [4]byte{127, 0, 0, 1}
	if err := syscall.Bind(reserved, &syscall.SockaddrInet4{Addr: loopback}); err != nil {
		t.Fatal(err)
	}
	dest, err := syscall.Getsockname(reserved)
	if err != nil {
		t.Fatal(err)
	}
	target := &net.TCPAddr{IP: loopback[:], Port: dest.(*syscall.SockaddrInet4).Port}
	var local *net.TCPAddr
	dialer := flowDialer{ControlContext: func(_ context.Context, socket syscall.Handle) error {
		if err := syscall.Bind(socket, &syscall.SockaddrInet4{Addr: loopback}); err != nil {
			return err
		}
		bound, err := syscall.Getsockname(socket)
		if err != nil {
			return err
		}
		local = &net.TCPAddr{IP: loopback[:], Port: bound.(*syscall.SockaddrInet4).Port}
		return nil
	}}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	conn, err := dialer.DialContext(ctx, "tcp4", target)
	if conn != nil {
		conn.Close()
		t.Fatal("connected to a non-listening socket")
	}
	// ConnectEx reports immediate refusal through Winsock. An overlapped
	// completion instead returns the Win32 status via GetOverlappedResult.
	const (
		wsaRefused   = syscall.Errno(10061) // WSAECONNREFUSED
		win32Refused = syscall.Errno(1225)  // ERROR_CONNECTION_REFUSED
	)
	if local == nil || local.Port == 0 || (!errors.Is(err, wsaRefused) && !errors.Is(err, win32Refused)) {
		t.Fatalf("expected peer refusal after bind: local=%v err=%v", local, err)
	}
	listener, err := net.ListenTCP("tcp4", local)
	if err != nil {
		t.Fatalf("failed dial retained %v: %v", local, err)
	}
	listener.Close()
}

func TestIdleWriteExpiryAndPendingReadDeadlineReplacement(t *testing.T) {
	c, peer := boundSocketPair(t)
	limit := time.Now().Add(5 * time.Second)
	if err := peer.SetDeadline(limit); err != nil {
		t.Fatal(err)
	}
	if err := c.SetDeadline(limit); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() {
		var b [1]byte
		_, err := c.Read(b[:])
		done <- err
	}()
	for {
		c.mu.Lock()
		pending := c.read.pending
		c.mu.Unlock()
		if pending {
			break
		}
		select {
		case err := <-done:
			t.Fatalf("read completed before deadline change: %v", err)
		case <-time.After(time.Millisecond):
			if time.Now().After(limit) {
				t.Fatal("read was not submitted")
			}
		}
	}

	// An expired idle write timer must not cancel an in-flight read.
	if err := c.SetWriteDeadline(time.Now()); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-done:
		t.Fatalf("write deadline cancelled the read: %v", err)
	case <-time.After(50 * time.Millisecond):
	}
	if n, err := c.Write([]byte{1}); n != 0 || !errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatalf("idle write deadline: %d %v", n, err)
	}
	if err := c.SetWriteDeadline(time.Time{}); err != nil {
		t.Fatal(err)
	}
	if err := c.SetReadDeadline(time.Now()); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-done:
		if !errors.Is(err, os.ErrDeadlineExceeded) {
			t.Fatalf("read with shortened deadline: %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("read did not observe the new deadline")
	}
	if err := writeAll(c, []byte{2}); err != nil {
		t.Fatal(err)
	}
	var reply [1]byte
	if _, err := io.ReadFull(peer, reply[:]); err != nil || reply[0] != 2 {
		t.Fatalf("recovered write: %v, %v", reply, err)
	}
}

func TestDeniedFlowCannotAuthorizeNextRequest(t *testing.T) {
	r := loopbackRelay(t)
	events, _ := captureEvents(t)
	for _, id := range []string{"1", "2"} {
		client := sendConnect(t, r, 443)
		if event := nextEvent(t, events); !strings.HasPrefix(event, "FLOW "+id+" ") {
			t.Fatalf("unexpected announcement %q", event)
		}
		if id == "2" {
			r.readCommands(bufio.NewReader(strings.NewReader("ALLOW 1\n")))
			r.flowsMu.Lock()
			_, previous := r.flows[1]
			active := r.flows[2]
			r.flowsMu.Unlock()
			if previous || active == nil || len(active.decision) != 0 {
				t.Fatal("a stale approval affected the next request")
			}
		}
		r.readCommands(bufio.NewReader(strings.NewReader("DENY " + id + "\n")))
		expectDialFailure(t, client)
		if event := nextEvent(t, events); event != "CLOSED "+id {
			t.Fatalf("unexpected close %q", event)
		}
		client.Close()
	}
}

// Hold the registry while granting permission: the dialer cannot finish
// unregistering the pending request until the relay has been cancelled.
func TestCancellationRevokesApprovalBeforeConnect(t *testing.T) {
	r := loopbackRelay(t)
	events, _ := captureEvents(t)
	client := sendConnect(t, r, 443)
	if event := nextEvent(t, events); !strings.HasPrefix(event, "FLOW 1 ") {
		t.Fatalf("unexpected announcement %q", event)
	}
	r.flowsMu.Lock()
	flow := r.flows[1]
	if flow == nil {
		r.flowsMu.Unlock()
		t.Fatal("announced flow missing from registry")
	}
	flow.decision <- true
	r.cancel()
	r.flowsMu.Unlock()

	expectDialFailure(t, client)
	if event := nextEvent(t, events); event != "CLOSED 1" {
		t.Fatalf("unexpected event %q", event)
	}
	r.flowsMu.Lock()
	defer r.flowsMu.Unlock()
	if len(r.flows) != 0 || len(r.connections) != 0 {
		t.Fatal("cancelled approval retained a flow or socket")
	}
}
