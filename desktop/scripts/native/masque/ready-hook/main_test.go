package main

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

func TestConnectPublishesReadyMarker(t *testing.T) {
	marker := filepath.Join(t.TempDir(), "ready marker")
	t.Setenv("USQUE_EVENT", "connect")
	t.Setenv("OZERO_MASQUE_READY_FILE", marker)
	for _, stale := range []bool{false, true} {
		if stale {
			if err := os.WriteFile(marker, []byte("previous session"), 0600); err != nil {
				t.Fatal(err)
			}
		}
		main()
		contents, err := os.ReadFile(marker)
		if err != nil || string(contents) != "ready" {
			t.Fatalf("stale=%v marker=%q err=%v", stale, contents, err)
		}
		info, err := os.Stat(marker)
		if err != nil {
			t.Fatal(err)
		}
		if runtime.GOOS != "windows" && info.Mode().Perm() != 0600 {
			t.Fatalf("marker permissions %v", info.Mode())
		}
	}
}

func TestRejectedReadyEvents(t *testing.T) {
	if os.Getenv("OZERO_TEST_READY_CHILD") == "1" {
		main()
		return
	}
	dir := t.TempDir()
	marker := filepath.Join(dir, "marker")
	if err := os.WriteFile(marker, []byte("pending"), 0600); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ name, event, path string }{
		{"missing event", "", marker},
		{"case sensitive", "Connect", marker},
		{"trailing space", "connect ", marker},
		{"missing marker", "connect", ""},
		{"directory", "connect", dir},
		{"missing parent", "connect", filepath.Join(dir, "missing", "ready")},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestRejectedReadyEvents$")
			cmd.Env = append(os.Environ(), "OZERO_TEST_READY_CHILD=1", "USQUE_EVENT="+tc.event, "OZERO_MASQUE_READY_FILE="+tc.path)
			output, err := cmd.CombinedOutput()
			if err == nil || cmd.ProcessState == nil || cmd.ProcessState.ExitCode() != 1 || len(output) != 0 {
				t.Fatalf("expected silent exit 1, got %v %q", err, output)
			}
			contents, err := os.ReadFile(marker)
			if err != nil || string(contents) != "pending" {
				t.Fatalf("marker=%q err=%v", contents, err)
			}
		})
	}
}

func TestEveryHookPublishesNewRevisionAndDisconnectRemovesReady(t *testing.T) {
	marker := filepath.Join(t.TempDir(), "ready")
	t.Setenv("OZERO_MASQUE_READY_FILE", marker)
	var previous string
	for _, event := range []string{"connect", "disconnect", "connect", "disconnect"} {
		t.Setenv("USQUE_EVENT", event)
		main()
		revision, err := os.ReadFile(marker + ".revision")
		if err != nil || len(revision) != 32 || string(revision) == previous {
			t.Fatalf("event %s: revision %q, err %v", event, revision, err)
		}
		previous = string(revision)
		ready, err := os.ReadFile(marker)
		if event == "disconnect" && !os.IsNotExist(err) {
			t.Fatalf("event %s: expected missing marker, got %q, err %v", event, ready, err)
		}
		if event == "connect" && (err != nil || string(ready) != "ready") {
			t.Fatalf("event %s: ready %q, err %v", event, ready, err)
		}
	}
}

func TestMarkerWriteRecoveryKeepsOtherSessionIntact(t *testing.T) {
	dir := t.TempDir()
	const marker = "сеанс 2/ready marker"
	session := filepath.Join(dir, filepath.Dir(marker))
	other := filepath.Join(dir, "ready marker")
	for _, path := range []string{session, other} {
		if err := os.WriteFile(path, []byte("pending"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	for _, status := range []int{1, 0} {
		if status == 0 {
			if err := os.Remove(session); err != nil {
				t.Fatal(err)
			}
			if err := os.Mkdir(session, 0700); err != nil {
				t.Fatal(err)
			}
		}
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		cmd := exec.CommandContext(ctx, executable, "-test.run=^TestRejectedReadyEvents$")
		cmd.Dir = dir
		cmd.Env = append(os.Environ(), "OZERO_TEST_READY_CHILD=1", "USQUE_EVENT=connect", "OZERO_MASQUE_READY_FILE="+marker)
		output, err := cmd.CombinedOutput()
		cancel()
		if cmd.ProcessState == nil || cmd.ProcessState.ExitCode() != status || (status == 1 && len(output) != 0) {
			t.Fatalf("expected exit %d: %v %q", status, err, output)
		}
		if contents, err := os.ReadFile(other); err != nil || string(contents) != "pending" {
			t.Fatalf("other session changed: %q %v", contents, err)
		}
		if status == 1 {
			if contents, err := os.ReadFile(session); err != nil || string(contents) != "pending" {
				t.Fatalf("blocking file changed: %q %v", contents, err)
			}
		} else if contents, err := os.ReadFile(filepath.Join(dir, marker)); err != nil || string(contents) != "ready" {
			t.Fatalf("retry failed: %q %v", contents, err)
		}
	}
}
