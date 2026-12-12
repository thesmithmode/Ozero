package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"testing"
	"time"
)

// Expose only net.Conn, as a transport wrapper without TCP half-close support would.
type streamEndpoint struct {
	net.Conn
	local net.Addr
}

func (s streamEndpoint) LocalAddr() net.Addr { return s.local }

func TestInvalidOutboundTupleClosesWithoutSocksSuccess(t *testing.T) {
	for _, address := range []net.Addr{
		&net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 5555},
		&net.TCPAddr{IP: net.IPv6loopback, Port: 5555},
	} {
		t.Run(address.Network(), func(t *testing.T) {
			client, server := net.Pipe()
			outbound, peer := net.Pipe()
			defer client.Close()
			defer peer.Close()
			limit := time.Now().Add(5 * time.Second)
			client.SetDeadline(limit)
			peer.SetDeadline(limit)
			done := make(chan struct{})
			go func() {
				defer close(done)
				defer server.Close()
				relayStreams(server, streamEndpoint{outbound, address})
			}()
			for _, socket := range []net.Conn{client, peer} {
				if n, err := socket.Read(make([]byte, 1)); n != 0 || err != io.EOF {
					t.Fatalf("unusable tuple %v: got %d bytes, %v", address, n, err)
				}
			}
			<-done
		})
	}
}

func TestRelayWithoutHalfCloseDrainsAndStops(t *testing.T) {
	client, server := net.Pipe()
	outbound, peer := net.Pipe()
	defer client.Close()
	defer peer.Close()
	limit := time.Now().Add(5 * time.Second)
	client.SetDeadline(limit)
	peer.SetDeadline(limit)
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer server.Close()
		relayStreams(server, streamEndpoint{outbound, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0xffff}})
	}()
	var reply [10]byte
	if _, err := io.ReadFull(client, reply[:]); err != nil || reply != [10]byte{5, 0, 0, 1, 127, 0, 0, 1, 255, 255} {
		t.Fatalf("SOCKS reply %v: %v", reply, err)
	}
	for _, pair := range [][2]net.Conn{{client, peer}, {peer, client}} {
		payload := []byte("last frame")
		if _, err := pair[0].Write(payload); err != nil {
			t.Fatal(err)
		}
		got := make([]byte, len(payload))
		if _, err := io.ReadFull(pair[1], got); err != nil || !bytes.Equal(got, payload) {
			t.Fatalf("relay %q: %v", got, err)
		}
	}
	peer.Close()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("peer EOF left stream copy blocked")
	}
	if n, err := client.Read(make([]byte, 1)); n != 0 || err != io.EOF {
		t.Fatalf("client after relay shutdown: %d bytes, %v", n, err)
	}
}

func TestCompletedDialCancelledBeforeHandoffReleasesSocketAndAllowsRetry(t *testing.T) {
	r := testRelay(t)
	events, _ := captureEvents(t)
	cancelled, cancel := context.WithCancel(r.ctx)
	conn, peer := boundSocketPair(t)
	cancel()
	if socket, err := r.finishDial(cancelled, 1, conn, nil); socket != nil || !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled handoff: %v %v", socket, err)
	}
	if line := nextEvent(t, events); line != "CLOSED 1" || len(r.connections) != 0 {
		t.Fatalf("cancelled handoff emitted %q and retained %d sockets", line, len(r.connections))
	}
	peer.SetReadDeadline(time.Now().Add(5 * time.Second))
	if n, err := peer.Read(make([]byte, 1)); n != 0 || err != io.EOF {
		t.Fatalf("cancelled peer: %d %v", n, err)
	}

	retry, nextPeer := boundSocketPair(t)
	socket, err := r.finishDial(r.ctx, 2, retry, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer socket.Close()
	if _, ok := r.connections[retry]; !ok {
		t.Fatal("replacement socket missing from relay")
	}
	socket.SetWriteDeadline(time.Now().Add(5 * time.Second))
	nextPeer.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := socket.Write([]byte("ok")); err != nil {
		t.Fatal(err)
	}
	var response [2]byte
	if _, err := io.ReadFull(nextPeer, response[:]); err != nil || string(response[:]) != "ok" {
		t.Fatalf("retry: %q %v", response, err)
	}
	if err := socket.Close(); err != nil {
		t.Fatal(err)
	}
	if line := nextEvent(t, events); line != "CLOSED 2" || len(r.connections) != 0 {
		t.Fatalf("retry emitted %q and retained %d sockets", line, len(r.connections))
	}
}
