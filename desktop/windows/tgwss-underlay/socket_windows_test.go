package main

import (
	"context"
	"errors"
	"io"
	"net"
	"os"
	"syscall"
	"testing"
	"time"
)

func testBoundDialer() flowDialer {
	return flowDialer{ControlContext: func(_ context.Context, socket syscall.Handle) error {
		return syscall.Bind(socket, &syscall.SockaddrInet4{Addr: [4]byte{127, 0, 0, 1}})
	}}
}

func TestBoundDialCancellationBeforeConnect(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	conn, err := testBoundDialer().DialContext(ctx, "tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 443})
	if conn != nil || !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled dial returned %v, %v", conn, err)
	}
}

func boundSocketPair(t *testing.T) (*boundSocket, *net.TCPConn) {
	t.Helper()
	listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := testBoundDialer().DialContext(ctx, "tcp4", listener.Addr().(*net.TCPAddr))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	if err := listener.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	peer, err := listener.AcceptTCP()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { peer.Close() })
	if conn.LocalAddr().String() != peer.RemoteAddr().String() || conn.RemoteAddr().String() != peer.LocalAddr().String() {
		t.Fatal("bound socket addresses changed")
	}
	return conn.(*boundSocket), peer
}

func TestBoundSocketDeadlineAndClose(t *testing.T) {
	conn, peer := boundSocketPair(t)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := conn.SetReadDeadline(time.Now().Add(100 * time.Millisecond)); err != nil {
		t.Fatal(err)
	}
	var b [1]byte
	if _, err := conn.Read(b[:]); !errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatalf("read deadline returned %v", err)
	}
	if err := conn.SetDeadline(time.Time{}); err != nil {
		t.Fatal(err)
	}
	if _, err := peer.Write([]byte{7}); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(conn, b[:]); err != nil || b[0] != 7 {
		t.Fatalf("read after clearing deadline returned %v, %v", b, err)
	}
	done := make(chan error, 1)
	go func() { _, err := conn.Read(b[:]); done <- err }()
	socket := conn
	for {
		socket.mu.Lock()
		pending := socket.read.pending
		socket.mu.Unlock()
		if pending {
			break
		}
		if ctx.Err() != nil {
			t.Fatal("read was never submitted")
		}
		time.Sleep(time.Millisecond)
	}
	if err := conn.SetWriteDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Write([]byte{9}); err != nil {
		t.Fatal(err)
	}
	if err := peer.SetReadDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	var reply [1]byte
	if _, err := io.ReadFull(peer, reply[:]); err != nil || reply[0] != 9 {
		t.Fatalf("concurrent write returned %v, %v", reply, err)
	}
	closed := make(chan error, 1)
	go func() { closed <- conn.Close() }()
	select {
	case err := <-closed:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("close did not finish")
	}
	if err := conn.Close(); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("second close returned %v", err)
	}
	select {
	case err := <-done:
		if !errors.Is(err, net.ErrClosed) {
			t.Fatalf("read after close returned %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("close did not release read")
	}
	if _, err := conn.Write(b[:]); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("write after close returned %v", err)
	}
	if err := peer.SetReadDeadline(time.Now().Add(5 * time.Second)); err != nil {
		t.Fatal(err)
	}
	if _, err := peer.Read(b[:]); err != io.EOF {
		t.Fatalf("peer did not observe close: %v", err)
	}
}

func TestBoundSocketCloseWrite(t *testing.T) {
	conn, peer := boundSocketPair(t)
	deadline := time.Now().Add(5 * time.Second)
	if err := conn.SetDeadline(deadline); err != nil {
		t.Fatal(err)
	}
	if err := peer.SetDeadline(deadline); err != nil {
		t.Fatal(err)
	}
	if err := conn.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	var b [1]byte
	if n, err := peer.Read(b[:]); n != 0 || err != io.EOF {
		t.Fatalf("expected FIN after CloseWrite, got %d %v", n, err)
	}
	if _, err := peer.Write([]byte{11}); err != nil {
		t.Fatal(err)
	}
	if err := peer.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(conn, b[:]); err != nil || b[0] != 11 {
		t.Fatalf("reply after CloseWrite returned %v %v", b, err)
	}
	if n, err := conn.Read(b[:]); n != 0 || err != io.EOF {
		t.Fatalf("remote FIN returned %d %v", n, err)
	}
}

func TestBoundSocketBlockedWrite(t *testing.T) {
	for _, action := range []string{"deadline", "close"} {
		t.Run(action, func(t *testing.T) {
			conn, peer := boundSocketPair(t)
			if err := peer.SetReadBuffer(4096); err != nil {
				t.Fatal(err)
			}
			if err := syscall.SetsockoptInt(conn.socket, syscall.SOL_SOCKET, syscall.SO_SNDBUF, 4096); err != nil {
				t.Fatal(err)
			}
			if err := peer.CloseWrite(); err != nil {
				t.Fatal(err)
			}
			if err := conn.SetReadDeadline(time.Now().Add(5 * time.Second)); err != nil {
				t.Fatal(err)
			}
			if _, err := conn.Read(make([]byte, 1)); err != io.EOF {
				t.Fatalf("remote FIN returned %v", err)
			}
			done := make(chan error, 1)
			go func() {
				payload := make([]byte, 4<<20)
				for {
					if _, err := conn.Write(payload); err != nil {
						done <- err
						return
					}
				}
			}()
			timeout := time.After(5 * time.Second)
			for {
				select {
				case err := <-done:
					t.Fatalf("write failed before cancellation: %v", err)
				case <-timeout:
					t.Fatal("write did not block")
				case <-time.After(10 * time.Millisecond):
				}
				conn.mu.Lock()
				pending := conn.write.pending
				conn.mu.Unlock()
				if pending {
					break
				}
			}
			want := os.ErrDeadlineExceeded
			if action == "deadline" {
				if err := conn.SetWriteDeadline(time.Now()); err != nil {
					t.Fatal(err)
				}
			} else {
				want = net.ErrClosed
				closed := make(chan error, 1)
				go func() { closed <- conn.Close() }()
				select {
				case err := <-closed:
					if err != nil {
						t.Fatal(err)
					}
				case <-time.After(5 * time.Second):
					t.Fatal("close blocked on pending write")
				}
			}
			select {
			case err := <-done:
				if !errors.Is(err, want) {
					t.Fatalf("blocked write returned %v, want %v", err, want)
				}
			case <-time.After(5 * time.Second):
				t.Fatal("write did not stop")
			}
		})
	}
}
