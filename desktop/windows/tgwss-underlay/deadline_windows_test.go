package main

import (
	"errors"
	"io"
	"net"
	"testing"
	"time"
)

// Timer.Stop does not wait for an AfterFunc callback that has already started.
// Replay the saved callback after replacing the deadline, instead of racing
// the scheduler to produce that ordering on Windows.
func TestSupersededReadTimeoutCannotCancelNextOperation(t *testing.T) {
	c, peer := boundSocketPair(t)
	if err := c.SetReadDeadline(time.Now().Add(time.Hour)); err != nil {
		t.Fatal(err)
	}
	stale := c.read.timer
	limit := time.Now().Add(10 * time.Second)
	if err := c.SetReadDeadline(limit); err != nil {
		t.Fatal(err)
	}
	if err := peer.SetDeadline(limit); err != nil {
		t.Fatal(err)
	}
	result := make(chan error, 1)
	var received [1]byte
	go func() { _, err := io.ReadFull(c, received[:]); result <- err }()
	for {
		c.mu.Lock()
		pending := c.read.pending
		c.mu.Unlock()
		if pending {
			break
		}
		select {
		case err := <-result:
			t.Fatalf("read finished before submission: %v", err)
		case <-time.After(time.Millisecond):
			if time.Now().After(limit) {
				t.Fatal("read never became pending")
			}
		}
	}
	if stale.Reset(0) {
		t.Fatal("old read timer remained active after replacement")
	}
	select {
	case err := <-result:
		t.Fatalf("superseded deadline interrupted a new read: %v", err)
	case <-time.After(100 * time.Millisecond):
	}
	if _, err := peer.Write([]byte{77}); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-result:
		if err != nil || received[0] != 77 {
			t.Fatalf("read after stale timeout: %v, %v", received, err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("read did not complete")
	}
}

func TestLateTimeoutAfterCloseDoesNotAffectReplacementSocket(t *testing.T) {
	c, _ := boundSocketPair(t)
	if err := c.SetDeadline(time.Now().Add(time.Hour)); err != nil {
		t.Fatal(err)
	}
	read, write := c.read.timer, c.write.timer
	if err := c.Close(); err != nil {
		t.Fatal(err)
	}
	replacement, peer := boundSocketPair(t)
	limit := time.Now().Add(10 * time.Second)
	if err := replacement.SetDeadline(limit); err != nil {
		t.Fatal(err)
	}
	if err := peer.SetDeadline(limit); err != nil {
		t.Fatal(err)
	}
	if read.Reset(0) || write.Reset(0) {
		t.Fatal("close did not stop both deadlines")
	}
	time.Sleep(100 * time.Millisecond)
	var buf [1]byte
	if _, err := c.Read(buf[:]); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("late timeout changed closed read: %v", err)
	}
	if _, err := c.Write(buf[:]); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("late timeout changed closed write: %v", err)
	}
	if _, err := peer.Write([]byte{42}); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(replacement, buf[:]); err != nil || buf[0] != 42 {
		t.Fatalf("replacement read: %v, %v", buf, err)
	}
}
