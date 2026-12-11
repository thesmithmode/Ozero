package main

import (
	"bufio"
	"bytes"
	"errors"
	"io"
	"net"
	"strings"
	"testing"
)

type scriptedConn struct {
	net.Conn
	input      *bytes.Reader
	output     bytes.Buffer
	writeLimit int
	writeError error
}

func (c *scriptedConn) Read(p []byte) (int, error) {
	if len(p) > 1 {
		p = p[:1]
	}
	return c.input.Read(p)
}

func (c *scriptedConn) Write(p []byte) (int, error) {
	if c.writeError != nil {
		return 0, c.writeError
	}
	if len(p) > c.writeLimit {
		p = p[:c.writeLimit]
	}
	return c.output.Write(p)
}

func clientScript(input []byte) *scriptedConn {
	return &scriptedConn{input: bytes.NewReader(input), writeLimit: 1}
}

func authPacket(user string, token []byte) []byte {
	body := append([]byte{1, byte(len(user))}, user...)
	return append(append(body, byte(len(token))), token...)
}

func TestAuthenticationTranscript(t *testing.T) {
	token := bytes.Repeat([]byte{0xa5}, 32)
	r := relay{token: token}
	greeting := []byte{5, 3, 0, 2, 1}
	packet := authPacket(socksUser, token)
	selected := []byte{5, 2}
	for _, tc := range []struct {
		name                  string
		greeting, auth, reply []byte
		accept                bool
	}{
		{"wrong version", []byte{4, 1, 2}, nil, nil, false},
		{"no methods", []byte{5, 0}, nil, nil, false},
		{"anonymous only", []byte{5, 1, 0}, nil, []byte{5, 255}, false},
		{"authentication version", greeting, []byte{2, 1}, selected, false},
		{"empty user", greeting, []byte{1, 0}, selected, false},
		{"empty credential", greeting, authPacket(socksUser, nil), selected, false},
		{"short credential", greeting, authPacket(socksUser, token[:31]), selected, false},
		{"long credential", greeting, authPacket(socksUser, make([]byte, 33)), selected, false},
		{"unknown user", greeting, authPacket("invalid", token), []byte{5, 2, 1, 1}, false},
		{"wrong credential", greeting, authPacket(socksUser, make([]byte, 32)), []byte{5, 2, 1, 1}, false},
		{"accepted", greeting, packet, []byte{5, 2, 1, 0}, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c := clientScript(append(tc.greeting, tc.auth...))
			err := r.authenticate(c)
			if (err == nil) != tc.accept || !bytes.Equal(c.output.Bytes(), tc.reply) {
				t.Fatalf("err=%v response=%v", err, c.output.Bytes())
			}
		})
	}
	full := append(greeting, packet...)
	for i := 0; i < len(full); i++ {
		if r.authenticate(clientScript(full[:i])) == nil {
			t.Fatalf("accepted %d bytes", i)
		}
	}
	c := clientScript(full)
	c.writeError = io.ErrClosedPipe
	if r.authenticate(c) == nil || c.input.Len() != len(packet) {
		t.Fatal("continued after failed method selection")
	}
}

func TestConnectFraming(t *testing.T) {
	request := []byte{5, 1, 0, 1, 192, 0, 2, 9, 0x12, 0x34}
	c := clientScript(append(request, 42))
	addr, err := readConnectRequest(c)
	if err != nil || addr.String() != "192.0.2.9:4660" || c.input.Len() != 1 {
		t.Fatalf("address=%v err=%v remaining=%d", addr, err, c.input.Len())
	}
	for i := 0; i < len(request); i++ {
		if _, err := readConnectRequest(clientScript(request[:i])); err == nil {
			t.Fatalf("accepted %d bytes", i)
		}
	}
	for i, b := range []byte{4, 2, 1, 3} {
		invalid := bytes.Clone(request)
		invalid[i] = b
		if _, err := readConnectRequest(clientScript(invalid)); err == nil {
			t.Fatalf("accepted header %v", invalid[:4])
		}
	}
	for _, tc := range []struct {
		code  byte
		bound *net.TCPAddr
		want  []byte
	}{
		{0, addr, []byte{5, 0, 0, 1, 192, 0, 2, 9, 0x12, 0x34}},
		{2, addr, []byte{5, 2, 0, 1, 0, 0, 0, 0, 0, 0}},
		{1, nil, []byte{5, 1, 0, 1, 0, 0, 0, 0, 0, 0}},
		{0, &net.TCPAddr{IP: net.IPv6loopback}, []byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0}},
	} {
		out := clientScript(nil)
		if err := writeSocksReply(out, tc.code, tc.bound); err != nil || !bytes.Equal(out.output.Bytes(), tc.want) {
			t.Fatalf("reply=%v err=%v", out.output.Bytes(), err)
		}
	}
	c.writeLimit = 0
	if !errors.Is(writeAll(c, request), io.ErrShortWrite) {
		t.Fatal("zero write must stop")
	}
	c.writeError = io.ErrClosedPipe
	if !errors.Is(writeAll(c, request), io.ErrClosedPipe) {
		t.Fatal("lost write error")
	}
}

func TestEndpointScope(t *testing.T) {
	for _, addr := range []*net.TCPAddr{nil, {}, {IP: net.IPv6loopback}, {IP: net.IPv4(127, 0, 0, 1), Port: 443}, {IP: net.IPv4(149, 154, 175, 49), Port: 443}} {
		if isTelegramEndpoint(addr) {
			t.Fatalf("unexpected endpoint %v", addr)
		}
	}
	allowed := &net.TCPAddr{IP: net.IPv4(149, 154, 175, 50), Port: 80}
	if !isTelegramEndpoint(allowed) {
		t.Fatal("missing known address")
	}
	r := relay{}
	for _, addr := range []*net.TCPAddr{allowed, {IP: net.IPv4(127, 0, 0, 1), Port: 443}} {
		if _, err := r.dialTelegram(addr); err == nil {
			t.Fatalf("unexpected dial %v", addr)
		}
	}
}

func TestControlLineBounds(t *testing.T) {
	limit := strings.Repeat("x", maxLine-1)
	for _, tc := range []struct {
		input, want string
		ok          bool
	}{
		{"ALLOW 1\r\nDENY 2\n", "ALLOW 1", true},
		{limit + "\n", limit, true},
		{limit + "\r\n", "", false},
		{"DENY 2", "", false},
		{"", "", false},
	} {
		got, err := readBoundedLine(bufio.NewReaderSize(strings.NewReader(tc.input), 16))
		if got != tc.want || (err == nil) != tc.ok {
			t.Fatalf("length=%d err=%v", len(tc.input), err)
		}
	}
	r := relay{}
	for _, event := range []string{"READY\nFLOW", "FLOW\rCLOSED", limit + "xx"} {
		if r.writeLine(event) == nil {
			t.Fatal("invalid event accepted")
		}
	}
}
