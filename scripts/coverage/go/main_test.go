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
	inventory := inventoryCheck{t: t, positions: positions, expected: map[string]int{}}
	ast.Inspect(original, inventory.inspect)
	checkRegisteredInventory(t, path, report, inventory.expected)
	checkEmittedInventory(t, path, code, inventory.expected)
	t.Logf("%s: %d lines, %d branches", path, len(report.Lines), len(report.Branches))
	return report, code
}

type inventoryCheck struct {
	t         *testing.T
	positions *token.FileSet
	expected  map[string]int
}

func (c inventoryCheck) line(n ast.Node) {
	c.expected[strconv.Itoa(c.positions.Position(n.Pos()).Line)]++
}

func (c inventoryCheck) edge(n ast.Node, outcome string) {
	c.t.Helper()
	pos := c.positions.Position(n.Pos())
	key := fmt.Sprintf("%d:%d:%s", pos.Line, pos.Column, outcome)
	if c.expected[key] != 0 {
		c.t.Fatalf("duplicate edge %s", key)
	}
	c.expected[key]++
}

func (c inventoryCheck) pair(n ast.Node) {
	c.t.Helper()
	c.edge(n, "true")
	c.edge(n, "false")
}

func lastInventoryExpr(e ast.Expr) ast.Expr {
	for {
		b, ok := ast.Unparen(e).(*ast.BinaryExpr)
		if !ok || (b.Op != token.LAND && b.Op != token.LOR) {
			return e
		}
		e = b.Y
	}
}

func (c inventoryCheck) predicate(e ast.Expr) {
	c.t.Helper()
	leaf := lastInventoryExpr(e)
	c.line(leaf)
	c.pair(leaf)
}

func (c inventoryCheck) switchStmt(v *ast.SwitchStmt) {
	c.t.Helper()
	hasDefault := false
	for _, stmt := range v.Body.List {
		arm := stmt.(*ast.CaseClause)
		hasDefault = hasDefault || arm.List == nil
		if v.Tag == nil {
			for _, cond := range arm.List {
				c.predicate(cond)
			}
		}
	}
	if !hasDefault {
		c.edge(v, "case")
	}
}

func (c inventoryCheck) inspect(n ast.Node) bool {
	c.t.Helper()
	switch v := n.(type) {
	case *ast.BlockStmt:
		for _, s := range v.List {
			c.line(s)
		}
	case *ast.SwitchStmt:
		c.switchStmt(v)
	case *ast.CaseClause:
		c.edge(v, "case")
		for _, s := range v.Body {
			c.line(s)
		}
	case *ast.CommClause:
		c.edge(v, "case")
		for _, s := range v.Body {
			c.line(s)
		}
	case *ast.RangeStmt:
		c.pair(v)
	case *ast.IfStmt:
		c.predicate(v.Cond)
	case *ast.ForStmt:
		if v.Cond != nil {
			c.predicate(v.Cond)
		}
	case *ast.BinaryExpr:
		c.binaryExpr(v)
	case *ast.AssignStmt:
		c.assignStmt(v)
	}
	return true
}

func (c inventoryCheck) binaryExpr(v *ast.BinaryExpr) {
	c.t.Helper()
	if v.Op == token.LAND || v.Op == token.LOR {
		c.predicate(v.X)
	}
}

func (c inventoryCheck) assignStmt(v *ast.AssignStmt) {
	for _, rhs := range v.Rhs {
		if lastInventoryExpr(rhs) != rhs {
			c.line(lastInventoryExpr(rhs))
		}
	}
}

func checkRegisteredInventory(t *testing.T, path string, report coverage, expected map[string]int) {
	t.Helper()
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
}

func checkEmittedInventory(t *testing.T, path string, code []byte, expected map[string]int) {
	t.Helper()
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
	fail := collectorFixture(t, dir, "fail", "t.Fatal(\"intentional failure\")")
	pass := collectorFixture(t, dir, "pass", "")
	second := collectorFixture(t, dir, "second", "")
	absent := filepath.Join(dir, "missing.go")
	out := filepath.Join(dir, "reports", "go.json")
	if err := collect(out, []string{pass, second}); err != nil {
		t.Fatal(err)
	}
	if r := readCollectorReport(t, out); !r.Complete || len(r.Files) != 2 || len(r.PartialFiles) != 0 || len(r.Failures) != 0 {
		t.Fatalf("success: %+v", r)
	}

	err := collect(out, []string{fail, pass})
	var exit *exec.ExitError
	if !errors.As(err, &exit) || exit.ExitCode() == 0 {
		t.Fatalf("lost test failure: %v", err)
	}
	r := readCollectorReport(t, out)
	checkPartialCollectorReport(t, r, fail, pass)

	err = collect(out, []string{absent, fail})
	if !errors.Is(err, os.ErrNotExist) || !errors.As(err, &exit) {
		t.Fatalf("lost independent failures: %v", err)
	}
	r = readCollectorReport(t, out)
	checkMissingCollectorReport(t, r, fail)
}

func collectorFixture(t *testing.T, dir, name, result string) string {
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

func readCollectorReport(t *testing.T, out string) measurementReport {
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

func checkPartialCollectorReport(t *testing.T, r measurementReport, fail, pass string) {
	t.Helper()
	if r.Complete || r.Files == nil || len(r.Files) != 0 || len(r.PartialFiles) != 2 || len(r.Failures) != 1 || r.Failures[fail] == "" {
		t.Fatalf("partial: %+v", r)
	}
	for i, path := range []string{fail, pass} {
		f := r.PartialFiles[i]
		if f.Path != path || !f.Lines["4"] || !reflect.DeepEqual(f.Branches, map[string]bool{"3:4:true": true, "3:4:false": false}) {
			t.Fatalf("incorrect measured probes: %+v", f)
		}
	}
}

func checkMissingCollectorReport(t *testing.T, r measurementReport, fail string) {
	t.Helper()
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
