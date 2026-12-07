package main

import "os"

func main() {
	if os.Getenv("USQUE_EVENT") != "connect" {
		os.Exit(1)
	}
	marker := os.Getenv("OZERO_MASQUE_READY_FILE")
	if marker == "" {
		os.Exit(1)
	}
	if err := os.WriteFile(marker, []byte("ready"), 0o600); err != nil {
		os.Exit(1)
	}
}
