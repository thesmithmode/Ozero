package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"testing"
)

func TestMeasurement(t *testing.T) {
	got, err := measure("../../../" + hook)
	if err != nil {
		t.Fatal(err)
	}
	src, err := os.ReadFile(got.Path)
	if err != nil {
		t.Fatal(err)
	}
	inventory, _ := checkInventory(t, got.Path, src)
	if len(inventory.Lines) != len(got.Lines) || len(inventory.Branches) != len(got.Branches) {
		t.Fatal("measurement lost probes")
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
	_, code := checkInventory(t, underlay, src)
	dir := t.TempDir()
	if err = os.WriteFile(filepath.Join(dir, "main_windows.go"), code, 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(dir, "probe.go"), []byte(fmt.Sprintf(recorder, "hits-")), 0600); err != nil {
		t.Fatal(err)
	}
	args := []string{"test", "-c", "-o", "underlay.test.exe", "main_windows.go", "probe.go"}
	tests, err := filepath.Glob(filepath.Join("../../../", filepath.Dir(underlay), "*_test.go"))
	if err != nil {
		t.Fatal(err)
	}
	for _, test := range tests {
		data, err := os.ReadFile(test)
		if err != nil {
			t.Fatal(err)
		}
		name := filepath.Base(test)
		if err := os.WriteFile(filepath.Join(dir, name), data, 0600); err != nil {
			t.Fatal(err)
		}
		args = append(args, name)
	}
	cmd := exec.Command("go", args...)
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

func checkInventory(t *testing.T, path string, src []byte) (coverage, []byte) {
	t.Helper()
	report, code, err := instrument(path, src)
	if err != nil {
		t.Fatal(err)
	}
	positions := token.NewFileSet()
	original, err := parser.ParseFile(positions, path, src, 0)
	if err != nil {
		t.Fatal(err)
	}
	expected := map[string]int{}
	line := func(n ast.Node) { expected[strconv.Itoa(positions.Position(n.Pos()).Line)]++ }
	edge := func(n ast.Node, outcome string) {
		pos := positions.Position(n.Pos())
		key := fmt.Sprintf("%d:%d:%s", pos.Line, pos.Column, outcome)
		if expected[key] != 0 {
			t.Fatalf("duplicate edge %s", key)
		}
		expected[key]++
	}
	pair := func(n ast.Node) { edge(n, "true"); edge(n, "false") }
	last := func(e ast.Expr) ast.Expr {
		for {
			b, ok := ast.Unparen(e).(*ast.BinaryExpr)
			if !ok || (b.Op != token.LAND && b.Op != token.LOR) {
				return e
			}
			e = b.Y
		}
	}
	predicate := func(e ast.Expr) { leaf := last(e); line(leaf); pair(leaf) }
	ast.Inspect(original, func(n ast.Node) bool {
		switch v := n.(type) {
		case *ast.BlockStmt:
			for _, s := range v.List {
				line(s)
			}
		case *ast.SwitchStmt:
			hasDefault := false
			for _, stmt := range v.Body.List {
				arm := stmt.(*ast.CaseClause)
				hasDefault = hasDefault || arm.List == nil
				if v.Tag == nil {
					for _, cond := range arm.List {
						predicate(cond)
					}
				}
			}
			if !hasDefault {
				edge(v, "case")
			}
		case *ast.CaseClause:
			edge(v, "case")
			for _, s := range v.Body {
				line(s)
			}
		case *ast.CommClause:
			edge(v, "case")
			for _, s := range v.Body {
				line(s)
			}
		case *ast.RangeStmt:
			pair(v)
		case *ast.IfStmt:
			predicate(v.Cond)
		case *ast.ForStmt:
			if v.Cond != nil {
				predicate(v.Cond)
			}
		case *ast.BinaryExpr:
			if v.Op == token.LAND || v.Op == token.LOR {
				predicate(v.X)
			}
		case *ast.AssignStmt:
			for _, rhs := range v.Rhs {
				if last(rhs) != rhs {
					line(last(rhs))
				}
			}
		}
		return true
	})
	if report.Path != path || len(report.Lines) == 0 || len(report.Branches) == 0 {
		t.Fatalf("invalid inventory for %s", path)
	}
	registered := map[string]bool{}
	for key := range expected {
		registered[key] = true
	}
	for kind, keys := range []map[string]bool{report.Lines, report.Branches} {
		for key, hit := range keys {
			if !registered[key] || hit || strings.Contains(key, ":") != (kind == 1) {
				t.Errorf("unexpected probe %q or initial hit", key)
			}
			delete(registered, key)
		}
	}
	if len(registered) != 0 {
		t.Errorf("unregistered probes %v", registered)
	}
	generated, err := parser.ParseFile(token.NewFileSet(), path, code, 0)
	if err != nil {
		t.Fatal(err)
	}
	ast.Inspect(generated, func(n ast.Node) bool {
		call, ok := n.(*ast.CallExpr)
		if !ok {
			return true
		}
		name, ok := call.Fun.(*ast.Ident)
		if !ok {
			return true
		}
		count := 0
		switch name.Name {
		case "ozeroHit", "ozeroValue":
			count = 1
		case "ozeroDecision":
			count = 3
		}
		for _, arg := range call.Args[:count] {
			key, err := strconv.Unquote(arg.(*ast.BasicLit).Value)
			if err != nil {
				t.Fatal(err)
			}
			expected[key]--
		}
		return true
	})
	for key, balance := range expected {
		if balance != 0 {
			t.Errorf("probe %s expected minus emitted = %d", key, balance)
		}
	}
	t.Logf("%s: %d lines, %d branches", path, len(report.Lines), len(report.Branches))
	return report, code
}

func TestSwitchEvaluation(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "main.go")
	source := `package main
func check(n int, log func(int) int) int {
 switch log(n) {
 case 1:
  return 1
 case 2, 3:
  return 2
 }
 switch {
 case log(4) == 4 && log(5) == n:
  return 5
 case log(6) == n || log(7) == n:
  return 6
 }
 switch n {
 default:
  return 8
 case 9:
  panic("unreachable")
 }
}
`
	tests := `package main
import ("testing";"reflect")
func TestSwitch(t *testing.T){
 for _,tc:=range []struct{n,want int;calls []int}{
 {1,1,[]int{1}}, {3,2,[]int{3}}, {5,5,[]int{5,4,5}},
 {6,6,[]int{6,4,5,6}}, {8,8,[]int{8,4,5,6,7}},
 }{
  var calls []int
  got:=check(tc.n,func(v int)int{calls=append(calls,v);return v})
  if got!=tc.want||!reflect.DeepEqual(calls,tc.calls){t.Fatalf("input %d: result %d, calls %v", tc.n,got,calls)}
 }
}
`
	checkInventory(t, path, []byte(source))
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
	expected := map[string]bool{
		"3:2:case": true, "4:2:case": true, "6:2:case": true,
		"9:2:case": true, "10:2:case": true, "12:2:case": true,
		"10:7:true": true, "10:7:false": false, "10:22:true": true, "10:22:false": true,
		"12:7:true": true, "12:7:false": true, "12:22:true": false, "12:22:false": true,
		"16:2:case": true, "18:2:case": false,
	}
	if !reflect.DeepEqual(report.Branches, expected) {
		t.Fatalf("%v", report.Branches)
	}
}

func TestCollectorRetainsFailedRunWithoutPublishingIt(t *testing.T) {
	dir := t.TempDir()
	fixture := func(name, result string) string {
		t.Helper()
		d := filepath.Join(dir, name)
		if err := os.Mkdir(d, 0755); err != nil {
			t.Fatal(err)
		}
		path := filepath.Join(d, "main.go")
		if err := os.WriteFile(path, []byte("package main\nfunc probe(x bool) {\nif x {\nreturn\n}\n}\n"), 0600); err != nil {
			t.Fatal(err)
		}
		test := "package main\nimport \"testing\"\nfunc TestProbe(t *testing.T){ probe(true); " + result + " }\n"
		if err := os.WriteFile(filepath.Join(d, "main_test.go"), []byte(test), 0600); err != nil {
			t.Fatal(err)
		}
		return path
	}
	fail := fixture("fail", "t.Fatal(\"intentional failure\")")
	pass := fixture("pass", "")
	second := fixture("second", "")
	absent := filepath.Join(dir, "missing.go")
	out := filepath.Join(dir, "reports", "go.json")
	read := func() measurementReport {
		t.Helper()
		data, err := os.ReadFile(out)
		if err != nil {
			t.Fatal(err)
		}
		var report measurementReport
		if err := json.Unmarshal(data, &report); err != nil {
			t.Fatal(err)
		}
		return report
	}
	if err := collect(out, []string{pass, second}); err != nil {
		t.Fatal(err)
	}
	if r := read(); !r.Complete || len(r.Files) != 2 || len(r.PartialFiles) != 0 || len(r.Failures) != 0 {
		t.Fatalf("success: %+v", r)
	}

	err := collect(out, []string{fail, pass})
	var exit *exec.ExitError
	if !errors.As(err, &exit) || exit.ExitCode() == 0 {
		t.Fatalf("lost test failure: %v", err)
	}
	r := read()
	if r.Complete || r.Files == nil || len(r.Files) != 0 || len(r.PartialFiles) != 2 || len(r.Failures) != 1 || r.Failures[fail] == "" {
		t.Fatalf("partial: %+v", r)
	}
	for i, path := range []string{fail, pass} {
		f := r.PartialFiles[i]
		if f.Path != path || !f.Lines["4"] || !reflect.DeepEqual(f.Branches, map[string]bool{"3:4:true": true, "3:4:false": false}) {
			t.Fatalf("incorrect measured probes: %+v", f)
		}
	}

	err = collect(out, []string{absent, fail})
	if !errors.Is(err, os.ErrNotExist) || !errors.As(err, &exit) {
		t.Fatalf("lost independent failures: %v", err)
	}
	r = read()
	if r.Complete || len(r.Files) != 0 || len(r.PartialFiles) != 1 || r.PartialFiles[0].Path != fail || len(r.Failures) != 2 {
		t.Fatalf("missing source: %+v", r)
	}
}

func TestInvalidProbeLogCannotSupplyPartialMeasurements(t *testing.T) {
	for _, contents := range []string{"", "1\n2", "1\n3\n", "1\n\n"} {
		dir := t.TempDir()
		if err := os.WriteFile(filepath.Join(dir, "hits-1"), []byte(contents), 0600); err != nil {
			t.Fatal(err)
		}
		got, err := readHits(dir, coverage{Path: "source.go", Lines: map[string]bool{"1": false, "2": false}})
		if err == nil || got.Path != "" {
			t.Errorf("accepted corrupt log %q: %+v", contents, got)
		}
	}
}

func TestCollectorReturnsBothMeasurementAndOutputErrors(t *testing.T) {
	dir := t.TempDir()
	err := collect(dir, []string{filepath.Join(dir, "missing.go")})
	if !errors.Is(err, os.ErrNotExist) || !strings.Contains(err.Error(), "write coverage report:") {
		t.Fatalf("missing output or source failure: %v", err)
	}
}
