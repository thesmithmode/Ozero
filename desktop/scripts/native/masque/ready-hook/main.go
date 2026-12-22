package main

import (
	"crypto/rand"
	"encoding/hex"
	"os"
	"path/filepath"
)

func main() {
	event := os.Getenv("USQUE_EVENT")
	if event != "connect" && event != "disconnect" {
		os.Exit(1)
	}
	marker := os.Getenv("OZERO_MASQUE_READY_FILE")
	if marker == "" {
		os.Exit(1)
	}
	// Invalidate the previous proof before publishing any new revision.
	if err := os.Remove(marker); err != nil && !os.IsNotExist(err) {
		os.Exit(1)
	}
	// Publish by rename so readers never observe a partially written revision.
	revision := marker + ".revision"
	if err := publishRevision(revision); err != nil {
		_ = os.Remove(revision)
		os.Exit(1)
	}
	if event == "connect" {
		if err := os.WriteFile(marker, []byte("ready"), 0o600); err != nil {
			os.Exit(1)
		}
	}
}

func publishRevision(path string) error {
	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return err
	}
	file, err := os.CreateTemp(filepath.Dir(path), ".revision-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	if _, err = file.WriteString(hex.EncodeToString(nonce[:])); err != nil {
		_ = file.Close()
		return err
	}
	if err = file.Close(); err != nil {
		return err
	}
	return os.Rename(file.Name(), path)
}
