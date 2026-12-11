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
		{"disconnect", "disconnect", marker},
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
