package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"os"
	"strings"
	"syscall"
	"testing"
	"time"
)

type cancellationCheckpoint struct {
	context.Context
	reached func() bool
	cancel  context.CancelFunc
}

func (c cancellationCheckpoint) Err() error {
	if c.reached() {
		c.cancel()
	}
	return c.Context.Err()
}

func TestCancelAfterAcceptRegistration(t *testing.T) {
	r := testRelay(t)
	server, client := net.Pipe()
	defer client.Close()
	defer server.Close()
	r.ctx = cancellationCheckpoint{r.ctx, func() bool { _, registered := r.connections[server]; return registered }, r.cancel}
	r.listener = &cancellingListener{Listener: r.listener, ready: server, cancel: func() {}}
	r.wait.Add(1)
	r.accept()
	r.wait.Wait()
	_ = client.SetDeadline(time.Now().Add(time.Second))
	if _, err := client.Read(make([]byte, 1)); err != io.EOF || len(r.connections) != 0 || r.ctx.Err() == nil {
		t.Fatalf("cancelled accept left %d connections, read error %v", len(r.connections), err)
	}
}

func TestCancelAtFlowRegistration(t *testing.T) {
	r := loopbackRelay(t)
	events, _ := captureEvents(t)
	r.ctx = cancellationCheckpoint{r.ctx, func() bool { return r.nextFlow.Load() != 0 }, r.cancel}
	conn, err := r.dialTelegram(&net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 443})
	if conn != nil || err == nil || err.Error() != "underlay relay is closed" {
		t.Fatalf("registration returned %v, %v", conn, err)
	}
	if event := nextEvent(t, events); event != "CLOSED 1" || len(r.flows) != 0 || len(r.connections) != 0 {
		t.Fatalf("cancelled registration emitted %q or retained state", event)
	}
}

func TestClientGoneBeforeConnectReply(t *testing.T) {
	r := loopbackRelay(t)
	listener := listenLoopbackWSS(t)
	defer listener.Close()
	events, _ := captureEvents(t)
	client := sendConnect(t, r, 443)
	if event := nextEvent(t, events); !strings.HasPrefix(event, "FLOW 1 ") {
		t.Fatalf("unexpected announcement %q", event)
	}
	if err := client.Close(); err != nil {
		t.Fatal(err)
	}
	r.readCommands(bufio.NewReader(strings.NewReader("ALLOW 1\n")))
	if err := listener.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	peer, err := listener.AcceptTCP()
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	if event := nextEvent(t, events); event != "CLOSED 1" {
		t.Fatalf("unexpected event %q", event)
	}
	if err := peer.SetReadDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	if n, err := peer.Read(make([]byte, 1)); n != 0 || err != io.EOF {
		t.Fatalf("peer after failed reply: %d %v", n, err)
	}
}

func TestCredentialReplyFailure(t *testing.T) {
	r := testRelay(t)
	server, client := net.Pipe()
	defer server.Close()
	defer client.Close()
	if err := server.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- r.authenticate(server) }()
	if err := writeAll(client, []byte{5, 1, 2}); err != nil {
		t.Fatal(err)
	}
	var selected [2]byte
	if _, err := io.ReadFull(client, selected[:]); err != nil || selected != [2]byte{5, 2} {
		t.Fatalf("method %v, %v", selected, err)
	}
	if err := writeAll(client, authPacket(socksUser, r.token)); err != nil {
		t.Fatal(err)
	}
	client.Close()
	if err := <-done; err == nil || err.Error() != "SOCKS credential rejected" {
		t.Fatalf("failed status write: %v", err)
	}
}

func TestMissingIPv4ReplyAddress(t *testing.T) {
	for _, addr := range []*net.TCPAddr{nil, {IP: net.IPv6loopback, Port: 443}} {
		c := clientScript(nil)
		if err := writeSocksReply(c, 0, addr); err != nil || !bytes.Equal(c.output.Bytes(), []byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0}) {
			t.Fatalf("reply for %v: %v, %v", addr, c.output.Bytes(), err)
		}
	}
}

func TestUnsupportedHalfClose(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	c := flowConn{Conn: a}
	if err := c.CloseWrite(); !errors.Is(err, errors.ErrUnsupported) {
		t.Fatalf("half-close: %v", err)
	}
}

func TestDialRequiresBoundIPv4(t *testing.T) {
	for _, tc := range []struct {
		network string
		ip      net.IP
		control bool
	}{
		{"tcp6", net.IPv4(127, 0, 0, 1), false},
		{"tcp4", net.IPv6loopback, false},
		{"tcp4", net.IPv4(127, 0, 0, 1), true},
	} {
		called := false
		d := flowDialer{ControlContext: func(context.Context, syscall.Handle) error { called = true; return nil }}
		conn, err := d.DialContext(context.Background(), tc.network, &net.TCPAddr{IP: tc.ip, Port: 443})
		if conn != nil || err == nil || called != tc.control {
			t.Fatalf("%s %v: conn=%v err=%v control=%v", tc.network, tc.ip, conn, err, called)
		}
	}
}

func TestSocketEarlyReturns(t *testing.T) {
	c, _ := boundSocketPair(t)
	if err := c.SetDeadline(time.Now().Add(-time.Second)); err != nil {
		t.Fatal(err)
	}
	for _, transfer := range []func([]byte) (int, error){c.Read, c.Write} {
		if n, err := transfer(nil); n != 0 || err != nil {
			t.Fatalf("empty transfer: %d %v", n, err)
		}
		if n, err := transfer([]byte{1}); n != 0 || !errors.Is(err, os.ErrDeadlineExceeded) {
			t.Fatalf("expired transfer: %d %v", n, err)
		}
	}
	if err := c.Close(); err != nil {
		t.Fatal(err)
	}
	for _, err := range []error{c.CloseWrite(), c.SetDeadline(time.Time{})} {
		if !errors.Is(err, net.ErrClosed) {
			t.Fatalf("operation after close: %v", err)
		}
	}
}

func TestSocketEventAllocationFailure(t *testing.T) {
	original := createEvent
	defer func() { createEvent = original }()
	// Same four arguments, but initial count 1 exceeds the semaphore's maximum 0.
	createEvent = kernel32.NewProc("CreateSemaphoreW")
	c := boundSocket{socket: syscall.InvalidHandle}
	const invalidParameter = syscall.Errno(87)
	if err := c.connect(context.Background(), &syscall.SockaddrInet4{}); !errors.Is(err, invalidParameter) {
		t.Fatalf("connect event: %v", err)
	}
	if n, err := c.Read(make([]byte, 1)); n != 0 || !errors.Is(err, invalidParameter) {
		t.Fatalf("read event: %d %v", n, err)
	}
}

func TestInvalidSocketSubmission(t *testing.T) {
	c := boundSocket{socket: syscall.InvalidHandle}
	if err := c.connect(context.Background(), &syscall.SockaddrInet4{Port: -1}); !errors.Is(err, syscall.EINVAL) {
		t.Fatalf("invalid port: %v", err)
	}
	if n, err := c.Write([]byte{1}); n != 0 || err == nil || errors.Is(err, net.ErrClosed) {
		t.Fatalf("send on invalid socket: %d %v", n, err)
	}
}

type cancelOnSubscription struct {
	context.Context
	cancel context.CancelFunc
}

func (c cancelOnSubscription) Done() <-chan struct{} {
	c.cancel()
	return c.Context.Done()
}

func TestCancelWhileConnectPending(t *testing.T) {
	listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	parent, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ctx := cancelOnSubscription{parent, cancel}
	conn, err := testBoundDialer().DialContext(ctx, "tcp4", listener.Addr().(*net.TCPAddr))
	if conn != nil {
		conn.Close()
		if parent.Err() == nil {
			t.Skip("ConnectEx completed synchronously")
		}
	}
	if conn != nil || !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled connect: %v %v", conn, err)
	}
}

func TestCancelledReadIsNotTimeout(t *testing.T) {
	c, peer := boundSocketPair(t)
	result := make(chan error, 1)
	go func() { _, err := c.Read(make([]byte, 1)); result <- err }()
	timeout := time.After(5 * time.Second)
	for {
		c.mu.Lock()
		pending := c.read.pending
		var err error
		if pending {
			err = syscall.CancelIoEx(c.socket, &c.read.op)
		}
		c.mu.Unlock()
		if err != nil {
			t.Fatal(err)
		}
		if pending {
			break
		}
		select {
		case <-timeout:
			t.Fatal("read was never submitted")
		case err := <-result:
			t.Fatalf("read completed before cancellation: %v", err)
		case <-time.After(time.Millisecond):
		}
	}
	select {
	case err := <-result:
		if !errors.Is(err, syscall.ERROR_OPERATION_ABORTED) {
			t.Fatalf("external read cancellation: %v", err)
		}
	case <-timeout:
		t.Fatal("pending read did not return")
	}
	if err := c.SetReadDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	if _, err := peer.Write([]byte{7}); err != nil {
		t.Fatal(err)
	}
	var b [1]byte
	if n, err := c.Read(b[:]); n != 1 || err != nil || b[0] != 7 {
		t.Fatalf("read after cancellation: %d %v %v", n, b, err)
	}
}
