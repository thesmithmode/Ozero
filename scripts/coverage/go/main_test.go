package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"testing"
)

func TestMeasurement(t *testing.T) {
	got, err := measure("../../../" + hook)
	if err != nil {
		t.Fatal(err)
	}
	if len(got.Lines) != 7 || len(got.Branches) != 6 {
		t.Fatalf("%+v", got)
	}
	for _, keys := range []map[string]bool{got.Lines, got.Branches} {
		for key, hit := range keys {
			if !hit {
				t.Errorf("missed %s", key)
			}
		}
	}
}

func TestWindowsCompile(t *testing.T) {
	src, err := os.ReadFile("../../../" + underlay)
	if err != nil {
		t.Fatal(err)
	}
	report, code, err := instrument(underlay, src)
	if err != nil {
		t.Fatal(err)
	}
	if len(report.Lines) != 281 || len(report.Branches) != 187 {
		t.Fatalf("%d lines and %d branches", len(report.Lines), len(report.Branches))
	}
	dir := t.TempDir()
	if err = os.WriteFile(filepath.Join(dir, "main_windows.go"), code, 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(dir, "probe.go"), []byte(fmt.Sprintf(recorder, "hits-")), 0600); err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command("go", "build", "main_windows.go", "probe.go")
	cmd.Dir = dir
	cmd.Env = append(os.Environ(), "GOOS=windows", "CGO_ENABLED=0")
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("%s %v", out, err)
	}
}

func TestShortCircuitAndUncoveredEdges(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "main.go")
	source := `package main
func check(values []int) {
 if len(values) == 0 || values[0] == 1 {
  for range values {
   panic("unreachable")
  }
 }
 select {
 case <-make(chan bool):
  panic("unreachable")
 default:
 }
}
`
	tests := `package main
import "testing"
func TestCheck(t *testing.T){check(nil)}
`
	if err := os.WriteFile(path, []byte(source), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "main_test.go"), []byte(tests), 0600); err != nil {
		t.Fatal(err)
	}
	report, err := measure(path)
	if err != nil {
		t.Fatal(err)
	}
	expected := map[string]bool{"3:5:true": true, "3:5:false": false, "3:25:true": false, "3:25:false": false, "4:3:true": false, "4:3:false": true, "9:2:case": false, "11:2:case": true}
	if !reflect.DeepEqual(expected, report.Branches) {
		t.Fatalf("%+v", report.Branches)
	}
	if !reflect.DeepEqual(report.Lines, map[string]bool{"3": true, "4": true, "5": false, "8": true, "9": false, "10": false, "11": true}) {
		t.Fatalf("%+v", report.Lines)
	}
}
