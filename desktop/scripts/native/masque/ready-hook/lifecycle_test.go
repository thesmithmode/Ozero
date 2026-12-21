package main

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

func TestLateEventsCannotPublishIntoRetiredSession(t *testing.T) {
	const child = "OZERO_READY_LIFECYCLE_CHILD"
	if os.Getenv(child) == "1" {
		main()
		return
	}
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	root := t.TempDir()
	invoke := func(event, marker string, status int) {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		cmd := exec.CommandContext(ctx, executable, "-test.run=^TestLateEventsCannotPublishIntoRetiredSession$")
		cmd.Dir = root
		cmd.Env = append(os.Environ(), child+"=1", "USQUE_EVENT="+event, "OZERO_MASQUE_READY_FILE="+marker)
		out, err := cmd.CombinedOutput()
		if cmd.ProcessState == nil || cmd.ProcessState.ExitCode() != status || (status == 1 && len(out) != 0) {
			t.Fatalf("event %q: expected exit %d: %v %q", event, status, err, out)
		}
	}
	oldDir := filepath.Join(root, "first")
	newDir := filepath.Join(root, "second")
	old := filepath.Join(oldDir, "ready")
	next := filepath.Join(newDir, "ready")
	if err := os.Mkdir(oldDir, 0700); err != nil {
		t.Fatal(err)
	}
	invoke("connect", old, 0)
	if b, err := os.ReadFile(old); err != nil || string(b) != "ready" {
		t.Fatalf("first marker: %q %v", b, err)
	}
	if err := os.Remove(old); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(old + ".revision"); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(oldDir); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(newDir, 0700); err != nil {
		t.Fatal(err)
	}
	invoke("connect", old, 1)
	for _, path := range []string{oldDir, next, filepath.Join(root, "ready")} {
		if _, err := os.Stat(path); !os.IsNotExist(err) {
			t.Fatalf("late event left %s: %v", path, err)
		}
	}
	invoke("connect", next, 0)
	invoke("disconnect", old, 1)
	if b, err := os.ReadFile(next); err != nil || string(b) != "ready" {
		t.Fatalf("replacement marker: %q %v", b, err)
	}
}
