package main

import (
    "bufio"
    "bytes"
    "context"
    "encoding/json"
    "errors"
    "fmt"
    "io"
    "net"
    "os"
    "os/signal"
    "strings"
    "sync"
    "syscall"
    "time"

    "github.com/Psiphon-Labs/psiphon-tunnel-core/psiphon"
    "github.com/Psiphon-Labs/psiphon-tunnel-core/psiphon/common/protocol"
)

type clientProfile struct {
    PropagationChannelId string
    SponsorId string
    TargetServerEntry string
    EgressRegion string
}

func clientConfig(data []byte) (*psiphon.Config, error) {
    var profile clientProfile
    decoder := json.NewDecoder(bytes.NewReader(data))
    decoder.DisallowUnknownFields()
    if decoder.Decode(&profile) != nil || decoder.Decode(new(any)) != io.EOF {
        return nil, errors.New("invalid profile")
    }
    entry, err := protocol.DecodeServerEntry(profile.TargetServerEntry, "", "")
    if err != nil || net.ParseIP(entry.IpAddress) == nil ||
        strings.TrimSpace(profile.PropagationChannelId) == "" || strings.TrimSpace(profile.SponsorId) == "" {
        return nil, errors.New("invalid profile")
    }
    cfg, err := psiphon.LoadConfig(data)
    if err != nil { return nil, errors.New("invalid profile") }
    cfg.DisableLocalHTTPProxy = true
    cfg.DisableRemoteServerListFetcher = true
    cfg.DisableDSLFetcher = true
    return cfg, nil
}

type readiness struct {
    mu sync.Mutex
    out io.Writer
    cancel context.CancelFunc
    probe func(int) bool
    port int
    tunnels int
    ready bool
}

func (r *readiness) notice(raw []byte) {
    var event struct {
        Type string `json:"noticeType"`
        Data struct { Port int `json:"port"`; Count int `json:"count"` } `json:"data"`
    }
    if json.Unmarshal(raw, &event) != nil { return }
    r.mu.Lock()
    defer r.mu.Unlock()
    switch event.Type {
    case "ListeningSocksProxyPort":
        r.port = event.Data.Port
        if r.port < 1 || r.port > 65535 { r.cancel(); return }
    case "Tunnels":
        r.tunnels = event.Data.Count
        if r.ready && r.tunnels == 0 { r.cancel(); return }
    default:
        return
    }
    if !r.ready && r.port > 0 && r.tunnels > 0 {
        if !r.probe(r.port) { r.cancel(); return }
        r.ready = true
        fmt.Fprintf(r.out, "PSIPHON %d\n", r.port)
    }
}

func socksReady(port int) bool {
    conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), time.Second)
    if err != nil { return false }
    defer conn.Close()
    _ = conn.SetDeadline(time.Now().Add(time.Second))
    if _, err = conn.Write([]byte{5, 1, 0}); err != nil { return false }
    var reply [2]byte
    _, err = io.ReadFull(conn, reply[:])
    return err == nil && reply == [2]byte{5, 0}
}

func run() error {
    input := bufio.NewReader(io.LimitReader(os.Stdin, 1024*1024))
    line, err := input.ReadBytes('\n')
    if err != nil { return errors.New("invalid profile") }
    cfg, err := clientConfig(line)
    if err != nil { return err }
    ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
    defer cancel()
    state := &readiness{out: os.Stdout, cancel: cancel, probe: socksReady}
    if err = psiphon.SetNoticeWriter(psiphon.NewNoticeReceiver(state.notice)); err != nil { return errors.New("startup failed") }
    if err = cfg.Commit(false); err != nil { return errors.New("startup failed") }
    if err = psiphon.OpenDataStore(cfg); err != nil { return errors.New("startup failed") }
    defer psiphon.CloseDataStore()
    controller, err := psiphon.NewController(cfg)
    if err != nil { return errors.New("startup failed") }
    go func() { _, _ = io.Copy(io.Discard, input); cancel() }()
    controller.Run(ctx)
    return nil
}

func main() {
    if run() != nil { os.Exit(1) }
}
