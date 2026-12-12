package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"io"
	"net"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"testing"
	"time"
)

func testRelay(t *testing.T) *relay {
	t.Helper()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	r := &relay{ctx: ctx, cancel: cancel, listener: listener, flows: make(map[uint64]*flowRequest), connections: make(map[net.Conn]struct{}), token: make([]byte, 32)}
	t.Cleanup(r.shutdown)
	return r
}

func pendingFlow(t *testing.T, r *relay, id uint64) *flowRequest {
	t.Helper()
	f := &flowRequest{id: id, decision: make(chan bool, 1)}
	if err := r.registerFlow(f); err != nil {
		t.Fatal(err)
	}
	return f
}

func expectDecision(t *testing.T, f *flowRequest, want bool) {
	t.Helper()
	select {
	case got := <-f.decision:
		if got != want {
			t.Fatalf("flow %d got %v", f.id, got)
		}
	default:
		t.Fatalf("flow %d undecided", f.id)
	}
}

func TestCommandRouting(t *testing.T) {
	r := testRelay(t)
	first := pendingFlow(t, r, 1)
	second := pendingFlow(t, r, 2)
	removed := pendingFlow(t, r, 3)
	r.unregisterFlow(3)
	r.readCommands(bufio.NewReader(strings.NewReader("ALLOW 3\nDENY 4\n DENY\t2\r\nALLOW 1\nDENY 1\n")))
	expectDecision(t, first, true)
	expectDecision(t, second, false)
	if len(removed.decision) != 0 {
		t.Fatal("stale flow received a decision")
	}
	for _, invalid := range []string{"", "ALLOW", "ALLOW 1 2", "UNKNOWN 1", "ALLOW -1", "DENY 18446744073709551616", strings.Repeat("x", maxLine)} {
		r.readCommands(bufio.NewReader(strings.NewReader(invalid + "\nALLOW 1\n")))
		if len(first.decision) != 0 {
			t.Fatalf("continued after invalid command of length %d", len(invalid))
		}
	}
}

func TestShutdownReleasesPendingOperations(t *testing.T) {
	r := testRelay(t)
	pending := pendingFlow(t, r, 1)
	decided := pendingFlow(t, r, 2)
	decided.decision <- true
	client, peer := net.Pipe()
	defer peer.Close()
	r.addConnection(client)
	r.shutdown()
	expectDecision(t, pending, false)
	expectDecision(t, decided, true)
	if r.ctx.Err() == nil || r.registerFlow(&flowRequest{id: 3}) == nil {
		t.Fatal("relay still accepts flows")
	}
	_ = peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := peer.Read(make([]byte, 1)); err != io.EOF {
		t.Fatalf("connection still open: %v", err)
	}
}

func TestFlowCloseEmitsOneEvent(t *testing.T) {
	r := testRelay(t)
	client, peer := net.Pipe()
	defer peer.Close()
	r.addConnection(client)
	conn := flowConn{Conn: client, relay: r, id: 42}
	events, err := os.CreateTemp(t.TempDir(), "events")
	if err != nil {
		t.Fatal(err)
	}
	defer events.Close()
	original := os.Stdout
	defer func() { os.Stdout = original }()
	os.Stdout = events
	for i := 0; i < 2; i++ {
		if err := conn.Close(); err != nil {
			t.Fatal(err)
		}
	}
	os.Stdout = original
	got, err := os.ReadFile(events.Name())
	if err != nil || string(got) != "CLOSED 42\n" || len(r.connections) != 0 {
		t.Fatalf("events=%q connections=%d err=%v", got, len(r.connections), err)
	}
}

func TestLoopbackRelayRejectsUnsupportedDestination(t *testing.T) {
	r := testRelay(t)
	r.wait.Add(1)
	go r.accept()
	dial := func() net.Conn {
		c, err := net.DialTimeout("tcp4", r.listener.Addr().String(), 5*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		if err := c.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
			t.Fatal(err)
		}
		return c
	}
	client := dial()
	request := append([]byte{5, 1, 2}, authPacket(socksUser, r.token)...)
	request = append(request, 5, 1, 0, 1, 127, 0, 0, 1, 1, 187)
	if err := writeAll(client, request); err != nil {
		t.Fatal(err)
	}
	reply, err := io.ReadAll(client)
	if err != nil || !bytes.Equal(reply, []byte{5, 2, 1, 0, 5, 2, 0, 1, 0, 0, 0, 0, 0, 0}) {
		t.Fatalf("reply=%v err=%v", reply, err)
	}
	stalled := dial()
	if err := writeAll(stalled, []byte{5, 1, 2}); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(stalled, make([]byte, 2)); err != nil {
		t.Fatal(err)
	}
	r.shutdown()
	done := make(chan struct{})
	go func() { r.wait.Wait(); close(done) }()
	select {
	case <-done:
		if len(r.connections) != 0 || r.nextFlow.Load() != 0 {
			t.Fatal("unexpected connections or flows")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("shutdown blocked during authentication")
	}
}

func TestStartupProtocol(t *testing.T) {
	if os.Getenv("OZERO_UNDERLAY_TEST_CHILD") == "1" {
		os.Args = []string{"helper", os.Getenv("OZERO_UNDERLAY_TEST_ACTION")}
		switch os.Args[1] {
		case "missing":
			os.Args = os.Args[:1]
		case "closed-output":
			os.Args[1] = "run"
			if err := os.Stdout.Close(); err != nil {
				t.Fatal(err)
			}
		}
		main()
		os.Exit(0)
	}
	valid := "{\"version\":1,\"interfaceIndex\":1}\n"
	for _, tc := range []struct {
		name, action, input string
		status              int
	}{
		{"usage", "bad", "", 2},
		{"missing argument", "missing", "", 2},
		{"closed output", "closed-output", valid, 1},
		{"incomplete frame", "run", strings.TrimSpace(valid), 1},
		{"negative index", "run", "{\"version\":1,\"interfaceIndex\":-1}\n", 1},
		{"index type", "run", "{\"version\":1,\"interfaceIndex\":\"1\"}\n", 1},
		{"padded frame", "run", strings.Repeat(" ", maxLine-len(valid)) + valid, 0},
		{"empty", "run", "", 1},
		{"malformed", "run", "{\n", 1},
		{"unsupported version", "run", "{\"version\":2,\"interfaceIndex\":1}\n", 1},
		{"missing interface", "run", "{\"version\":1}\n", 1},
		{"oversize", "run", strings.Repeat("x", maxLine) + "\n", 1},
		{"end of input", "run", valid, 0},
		{"invalid command", "run", valid + "STOP\n", 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestStartupProtocol$")
			cmd.Env = append(os.Environ(), "OZERO_UNDERLAY_TEST_CHILD=1", "OZERO_UNDERLAY_TEST_ACTION="+tc.action)
			cmd.Stdin = strings.NewReader(tc.input)
			var stderr bytes.Buffer
			cmd.Stderr = &stderr
			output, err := cmd.Output()
			if cmd.ProcessState == nil || cmd.ProcessState.ExitCode() != tc.status {
				t.Fatalf("unexpected exit: %v", err)
			}
			if tc.status != 0 {
				if len(output) != 0 || (tc.status == 1 && strings.TrimSpace(stderr.String()) != "TGWSS underlay helper failed") {
					t.Fatal("unexpected failure output")
				}
				return
			}
			parts := strings.Fields(string(output))
			if len(parts) != 3 || parts[0] != "READY" || stderr.Len() != 0 {
				t.Fatal("invalid startup response")
			}
			port, err := strconv.Atoi(parts[1])
			if err != nil || port < 1 || port > 65535 {
				t.Fatal("invalid port")
			}
			token, err := base64.RawURLEncoding.DecodeString(parts[2])
			if err != nil || len(token) != 32 {
				t.Fatal("invalid credential format")
			}
		})
	}
}

func TestHelperShutdownDuringClientHandshake(t *testing.T) {
	for _, stop := range []string{"eof", "invalid command"} {
		t.Run(stop, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestStartupProtocol$")
			cmd.Env = append(os.Environ(), "OZERO_UNDERLAY_TEST_CHILD=1", "OZERO_UNDERLAY_TEST_ACTION=run")
			stdin, err := cmd.StdinPipe()
			if err != nil {
				t.Fatal(err)
			}
			defer stdin.Close()
			stdout, err := cmd.StdoutPipe()
			if err != nil {
				t.Fatal(err)
			}
			if err := cmd.Start(); err != nil {
				t.Fatal(err)
			}
			defer func() {
				if cmd.ProcessState == nil {
					cancel()
					_ = cmd.Wait()
				}
			}()
			if _, err := io.WriteString(stdin, "{\"version\":1,\"interfaceIndex\":1}\n"); err != nil {
				t.Fatal(err)
			}
			reader := bufio.NewReader(stdout)
			line, err := reader.ReadString('\n')
			fields := strings.Fields(line)
			if err != nil || len(fields) != 3 || fields[0] != "READY" {
				t.Fatalf("missing READY event: %v", err)
			}
			token, err := base64.RawURLEncoding.DecodeString(fields[2])
			if err != nil || len(token) != 32 {
				t.Fatal("invalid READY token")
			}
			client, err := net.DialTimeout("tcp4", "127.0.0.1:"+fields[1], 5*time.Second)
			if err != nil {
				t.Fatal(err)
			}
			defer client.Close()
			if err := client.SetDeadline(time.Now().Add(8 * time.Second)); err != nil {
				t.Fatal(err)
			}
			// Wait for authentication to finish so shutdown must release a live
			// client waiting for CONNECT. No destination is ever submitted.
			if err := writeAll(client, append([]byte{5, 1, 2}, authPacket(socksUser, token)...)); err != nil {
				t.Fatal(err)
			}
			var reply [4]byte
			if _, err := io.ReadFull(client, reply[:]); err != nil || reply != [4]byte{5, 2, 1, 0} {
				t.Fatalf("authentication reply %v: %v", reply, err)
			}
			if stop == "eof" {
				err = stdin.Close()
			} else {
				_, err = io.WriteString(stdin, "STOP\n")
			}
			if err != nil {
				t.Fatal(err)
			}
			if n, err := client.Read(reply[:]); n != 0 || err != io.EOF {
				t.Fatalf("expected clean client close, got %d bytes: %v", n, err)
			}
			if output, err := io.ReadAll(reader); err != nil || len(output) != 0 {
				t.Fatalf("unexpected events during shutdown (%d bytes): %v", len(output), err)
			}
			if err := cmd.Wait(); err != nil {
				t.Fatalf("helper exit: %v", err)
			}
		})
	}
}
