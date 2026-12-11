package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"go/ast"
	"go/format"
	"go/parser"
	"go/token"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
)

const hook = "desktop/scripts/native/masque/ready-hook/main.go"
const underlay = "desktop/windows/tgwss-underlay/main_windows.go"

type coverage struct {
	Path     string          `json:"path"`
	Lines    map[string]bool `json:"lines"`
	Branches map[string]bool `json:"branches"`
}

type meter struct {
	coverage
	positions *token.FileSet
	handled   map[*ast.BinaryExpr]bool
}

func (m *meter) line(p token.Pos) string {
	key := strconv.Itoa(m.positions.Position(p).Line)
	m.Lines[key] = false
	return key
}

func (m *meter) branch(p token.Pos, outcome string) string {
	pos := m.positions.Position(p)
	key := fmt.Sprintf("%d:%d:%s", pos.Line, pos.Column, outcome)
	m.Branches[key] = false
	return key
}

func literal(s string) ast.Expr {
	return &ast.BasicLit{Kind: token.STRING, Value: strconv.Quote(s)}
}

func hit(key string) ast.Stmt {
	return &ast.ExprStmt{X: &ast.CallExpr{Fun: ast.NewIdent("ozeroHit"), Args: []ast.Expr{literal(key)}}}
}

func logical(b *ast.BinaryExpr) bool { return b.Op == token.LAND || b.Op == token.LOR }

func (m *meter) predicate(e ast.Expr) ast.Expr {
	if b, ok := ast.Unparen(e).(*ast.BinaryExpr); ok && logical(b) {
		m.handled[b] = true
		b.X = m.predicate(b.X)
		b.Y = m.predicate(b.Y)
		return e
	}
	p := e.Pos()
	return &ast.CallExpr{Fun: ast.NewIdent("ozeroDecision"), Args: []ast.Expr{
		literal(m.line(p)), literal(m.branch(p, "true")), literal(m.branch(p, "false")), e,
	}}
}

func (m *meter) statements(list []ast.Stmt) []ast.Stmt {
	var result []ast.Stmt
	for _, s := range list {
		if !s.Pos().IsValid() {
			result = append(result, s)
			continue
		}
		switch s.(type) {
		case *ast.CommClause, *ast.CaseClause:
			return list
		}
		result = append(result, hit(m.line(s.Pos())), s)
		if r, ok := s.(*ast.RangeStmt); ok {
			r.Body.List = append([]ast.Stmt{hit(m.branch(r.Pos(), "true"))}, r.Body.List...)
			result = append(result, hit(m.branch(r.Pos(), "false")))
		}
	}
	return result
}

func (m *meter) switchArms(s *ast.SwitchStmt) {
	hasDefault := false
	for _, stmt := range s.Body.List {
		arm := stmt.(*ast.CaseClause)
		if arm.List == nil {
			hasDefault = true
		}
		if s.Tag == nil {
			for i, cond := range arm.List {
				arm.List[i] = m.predicate(cond)
			}
		}
		arm.Body = append([]ast.Stmt{hit(m.line(arm.Pos())), hit(m.branch(arm.Pos(), "case"))}, m.statements(arm.Body)...)
	}
	if !hasDefault {
		s.Body.List = append(s.Body.List, &ast.CaseClause{Body: []ast.Stmt{hit(m.branch(s.Pos(), "case"))}})
	}
}

func instrument(path string, src []byte) (coverage, []byte, error) {
	m := meter{coverage{path, map[string]bool{}, map[string]bool{}}, token.NewFileSet(), map[*ast.BinaryExpr]bool{}}
	file, err := parser.ParseFile(m.positions, path, src, parser.ParseComments)
	if err != nil {
		return coverage{}, nil, err
	}
	var unsupported error
	ast.Inspect(file, func(n ast.Node) bool {
		switch v := n.(type) {
		case *ast.SwitchStmt:
			m.switchArms(v)
		case *ast.TypeSwitchStmt, *ast.LabeledStmt:
			unsupported = fmt.Errorf("unsupported control flow at %s", m.positions.Position(n.Pos()))
			return false
		case *ast.BranchStmt:
			if v.Tok != token.CONTINUE {
				unsupported = fmt.Errorf("unsupported jump at %s", m.positions.Position(n.Pos()))
			}
		case *ast.BlockStmt:
			v.List = m.statements(v.List)
		case *ast.CommClause:
			v.Body = append([]ast.Stmt{hit(m.line(v.Pos())), hit(m.branch(v.Pos(), "case"))}, m.statements(v.Body)...)
		case *ast.IfStmt:
			v.Cond = m.predicate(v.Cond)
		case *ast.ForStmt:
			if v.Cond != nil {
				v.Cond = m.predicate(v.Cond)
			}
		case *ast.BinaryExpr:
			if logical(v) && !m.handled[v] {
				v.X = m.predicate(v.X)
				v.Y = &ast.CallExpr{Fun: ast.NewIdent("ozeroValue"), Args: []ast.Expr{literal(m.line(v.Y.Pos())), v.Y}}
			}
		}
		return true
	})
	if unsupported != nil {
		return coverage{}, nil, unsupported
	}
	var buf bytes.Buffer
	err = format.Node(&buf, m.positions, file)
	return m.coverage, buf.Bytes(), err
}

const recorder = `package main
import ("sync"; "os"; "strconv")
var ozeroSeen = make(map[string]bool)
var ozeroWrite sync.Mutex
func ozeroHit(key string){
 ozeroWrite.Lock()
 defer ozeroWrite.Unlock()
 if ozeroSeen[key]{return}
 ozeroSeen[key]=true
 f,err:=os.OpenFile(%q+strconv.Itoa(os.Getpid()),os.O_APPEND|os.O_CREATE|os.O_WRONLY,0600)
 if err!=nil{panic(err)}
 if _,err=f.WriteString(key+"\n");err!=nil{panic(err)}
 if err=f.Close();err!=nil{panic(err)}
}
func ozeroValue(line string,value bool)bool{ozeroHit(line);return value}
func ozeroDecision(line,t,f string,value bool)bool{
 ozeroHit(line)
 if value{ozeroHit(t)}else{ozeroHit(f)}
 return value
}
`

func measure(path string) (coverage, error) {
	var empty coverage
	source, err := os.ReadFile(path)
	if err != nil {
		return empty, err
	}
	report, modified, err := instrument(path, source)
	if err != nil {
		return empty, err
	}
	dir, err := os.MkdirTemp("", "ozero-go-")
	if err != nil {
		return empty, err
	}
	defer os.RemoveAll(dir)
	files := map[string][]byte{
		filepath.Base(path): modified,
		"probe.go":          []byte(fmt.Sprintf(recorder, filepath.Join(dir, "hits-"))),
		"go.mod":            []byte("module ozero.local/measurement\n\ngo 1.22\n"),
	}
	tests, err := filepath.Glob(filepath.Join(filepath.Dir(path), "*_test.go"))
	if err != nil {
		return empty, err
	}
	if len(tests) == 0 {
		return empty, fmt.Errorf("missing tests for %s", path)
	}
	for _, test := range tests {
		data, err := os.ReadFile(test)
		if err != nil {
			return empty, err
		}
		files[filepath.Base(test)] = data
	}
	for name, data := range files {
		if err := os.WriteFile(filepath.Join(dir, name), data, 0600); err != nil {
			return empty, err
		}
	}
	cmd := exec.Command("go", "test", "-count=1", ".")
	cmd.Dir = dir
	cmd.Env = append(os.Environ(), "GOWORK=off", "GO111MODULE=on")
	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	// The recorder flushes each probe before returning, even when a test
	// subsequently fails. Keep those hits for diagnosis only.
	testErr := cmd.Run()
	hits, err := readHits(dir, report)
	return hits, errors.Join(testErr, err)
}

func readHits(dir string, report coverage) (coverage, error) {
	var empty coverage
	entries, err := os.ReadDir(dir)
	if err != nil {
		return empty, err
	}
	found := false
	for _, entry := range entries {
		if !strings.HasPrefix(entry.Name(), "hits-") {
			continue
		}
		data, err := os.ReadFile(filepath.Join(dir, entry.Name()))
		if err != nil {
			return empty, err
		}
		if len(data) == 0 || data[len(data)-1] != '\n' {
			return empty, fmt.Errorf("truncated probe log %s", entry.Name())
		}
		for _, key := range strings.Split(string(data[:len(data)-1]), "\n") {
			target := report.Lines
			if strings.Contains(key, ":") {
				target = report.Branches
			}
			if _, ok := target[key]; !ok {
				return empty, fmt.Errorf("unknown probe %q", key)
			}
			target[key] = true
			found = true
		}
	}
	if !found {
		return empty, fmt.Errorf("no hits for %s", report.Path)
	}
	return report, nil
}

type measurementReport struct {
	Complete     bool              `json:"complete"`
	Files        []coverage        `json:"files"`
	PartialFiles []coverage        `json:"partial_files,omitempty"`
	Failures     map[string]string `json:"failures,omitempty"`
}

func run(out string) error {
	return collect(out, []string{hook, underlay})
}

func collect(out string, targets []string) error {
	report := measurementReport{Files: []coverage{}, Failures: make(map[string]string)}
	var failures []error
	for _, path := range targets {
		result, err := measure(path)
		if err != nil {
			failures = append(failures, fmt.Errorf("%s: %w", path, err))
			report.Failures[path] = err.Error()
		}
		if result.Path != "" {
			report.Files = append(report.Files, result)
		}
	}
	report.Complete = len(failures) == 0
	if !report.Complete {
		// Even readers unaware of "complete" must reject partial data.
		report.PartialFiles, report.Files = report.Files, []coverage{}
	}
	if err := writeReport(out, report); err != nil {
		failures = append(failures, fmt.Errorf("write coverage report: %w", err))
	}
	return errors.Join(failures...)
}

func writeReport(out string, report measurementReport) error {
	data, err := json.MarshalIndent(report, "", "  ")
	if err != nil {
		return err
	}
	if err = os.MkdirAll(filepath.Dir(out), 0755); err != nil {
		return err
	}
	return os.WriteFile(out, data, 0644)
}

func main() {
	out := flag.String("out", "go.json", "JSON output path")
	flag.Parse()
	if err := run(*out); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
