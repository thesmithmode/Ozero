package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"
)

const (
	ipUnicastIf    = 31
	connectTimeout = 8 * time.Second
	controlTimeout = 12 * time.Second
	maxLine        = 4096
	socksUser      = "ozero-tgwss"
)

type startupRequest struct {
	Version        int `json:"version"`
	InterfaceIndex int `json:"interfaceIndex"`
}

type flowRequest struct {
	id       uint64
	decision chan bool
}

type relay struct {
	ctx          context.Context
	cancel       context.CancelFunc
	listener     net.Listener
	interfaceIdx int
	token        []byte
	outMu        sync.Mutex
	flowsMu      sync.Mutex
	flows        map[uint64]*flowRequest
	connections  map[net.Conn]struct{}
	wait         sync.WaitGroup
	nextFlow     atomic.Uint64
}

func main() {
	if len(os.Args) != 2 || os.Args[1] != "run" {
		os.Exit(2)
	}
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "TGWSS underlay helper failed")
		os.Exit(1)
	}
}

func run() error {
	stdin := bufio.NewReaderSize(os.Stdin, maxLine+1)
	line, err := readBoundedLine(stdin)
	if err != nil {
		return err
	}
	var request startupRequest
	if err := json.Unmarshal([]byte(line), &request); err != nil || request.Version != 1 || request.InterfaceIndex <= 0 {
		return errors.New("invalid startup request")
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return err
	}
	token := make([]byte, 32)
	if _, err := rand.Read(token); err != nil {
		listener.Close()
		return err
	}
	ctx, cancel := context.WithCancel(context.Background())
	r := &relay{
		ctx: ctx, cancel: cancel, listener: listener, interfaceIdx: request.InterfaceIndex,
		token: append([]byte(nil), token...), flows: make(map[uint64]*flowRequest), connections: make(map[net.Conn]struct{}),
	}
	port := listener.Addr().(*net.TCPAddr).Port
	if err := r.writeLine("READY " + strconv.Itoa(port) + " " + base64.RawURLEncoding.EncodeToString(token)); err != nil {
		r.shutdown()
		return err
	}
	for index := range token {
		token[index] = 0
	}
	r.wait.Add(1)
	go r.accept()
	commandsDone := make(chan struct{})
	go func() {
		defer close(commandsDone)
		r.readCommands(stdin)
	}()
	<-commandsDone
	r.shutdown()
	r.wait.Wait()
	for index := range r.token {
		r.token[index] = 0
	}
	return nil
}

func readBoundedLine(reader *bufio.Reader) (string, error) {
	line, err := reader.ReadString('\n')
	if err != nil {
		return "", err
	}
	if len(line) > maxLine {
		return "", errors.New("control line is oversized")
	}
	return strings.TrimSuffix(strings.TrimSuffix(line, "\n"), "\r"), nil
}

func (r *relay) readCommands(reader *bufio.Reader) {
	for {
		line, err := readBoundedLine(reader)
		if err != nil {
			return
		}
		parts := strings.Fields(line)
		if len(parts) != 2 || (parts[0] != "ALLOW" && parts[0] != "DENY") {
			return
		}
		id, err := strconv.ParseUint(parts[1], 10, 64)
		if err != nil {
			return
		}
		r.flowsMu.Lock()
		flow := r.flows[id]
		r.flowsMu.Unlock()
		if flow == nil {
			continue
		}
		select {
		case flow.decision <- parts[0] == "ALLOW":
		default:
		}
	}
}

func (r *relay) accept() {
	defer r.wait.Done()
	for {
		connection, err := r.listener.Accept()
		if err != nil {
			return
		}
		if r.ctx.Err() != nil {
			_ = connection.Close()
			return
		}
		r.addConnection(connection)
		if r.ctx.Err() != nil {
			r.removeConnection(connection)
			_ = connection.Close()
			return
		}
		r.wait.Add(1)
		go func() {
			defer r.wait.Done()
			defer r.removeConnection(connection)
			r.handle(connection)
		}()
	}
}

func (r *relay) handle(client net.Conn) {
	defer client.Close()
	_ = client.SetDeadline(time.Now().Add(controlTimeout))
	if err := r.authenticate(client); err != nil {
		return
	}
	remote, err := readConnectRequest(client)
	if err != nil || !isTelegramEndpoint(remote) {
		_ = writeSocksReply(client, 2, nil)
		return
	}
	outbound, err := r.dialTelegram(remote)
	if err != nil {
		_ = writeSocksReply(client, 1, nil)
		return
	}
	relayStreams(client, outbound)
}

func relayStreams(client, outbound net.Conn) {
	defer outbound.Close()
	_ = client.SetDeadline(time.Time{})
	bound, ok := outbound.LocalAddr().(*net.TCPAddr)
	if !ok || bound.IP.To4() == nil {
		return
	}
	if err := writeSocksReply(client, 0, bound); err != nil {
		return
	}
	closed := make(chan struct{})
	go func() {
		_, _ = io.Copy(outbound, client)
		if socket, ok := outbound.(interface{ CloseWrite() error }); ok {
			_ = socket.CloseWrite()
		}
		close(closed)
	}()
	_, _ = io.Copy(client, outbound)
	_ = outbound.SetWriteDeadline(time.Now())
	_ = client.Close()
	<-closed
}

func (r *relay) authenticate(client net.Conn) error {
	var header [2]byte
	if _, err := io.ReadFull(client, header[:]); err != nil || header[0] != 5 || header[1] == 0 {
		return errors.New("invalid SOCKS greeting")
	}
	methods := make([]byte, int(header[1]))
	if _, err := io.ReadFull(client, methods); err != nil {
		return err
	}
	method := byte(0xff)
	for _, value := range methods {
		if value == 2 {
			method = 2
		}
	}
	if err := writeAll(client, []byte{5, method}); err != nil || method != 2 {
		return errors.New("SOCKS authentication is required")
	}
	var auth [2]byte
	if _, err := io.ReadFull(client, auth[:]); err != nil || auth[0] != 1 || auth[1] == 0 {
		return errors.New("invalid SOCKS authentication")
	}
	user := make([]byte, int(auth[1]))
	if _, err := io.ReadFull(client, user); err != nil {
		return err
	}
	var passwordLength [1]byte
	if _, err := io.ReadFull(client, passwordLength[:]); err != nil || passwordLength[0] == 0 {
		return errors.New("invalid SOCKS credential")
	}
	password := make([]byte, int(passwordLength[0]))
	if passwordLength[0] != 32 {
		return errors.New("invalid SOCKS credential length")
	}
	if _, err := io.ReadFull(client, password); err != nil {
		return err
	}
	accepted := subtle.ConstantTimeCompare(user, []byte(socksUser)) == 1 &&
		subtle.ConstantTimeCompare(password, r.token) == 1
	for index := range password {
		password[index] = 0
	}
	status := byte(1)
	if accepted {
		status = 0
	}
	if err := writeAll(client, []byte{1, status}); err != nil || !accepted {
		return errors.New("SOCKS credential rejected")
	}
	return nil
}

func readConnectRequest(client net.Conn) (*net.TCPAddr, error) {
	var header [4]byte
	if _, err := io.ReadFull(client, header[:]); err != nil || header[0] != 5 || header[1] != 1 || header[2] != 0 || header[3] != 1 {
		return nil, errors.New("only IPv4 SOCKS CONNECT is supported")
	}
	var address [4]byte
	if _, err := io.ReadFull(client, address[:]); err != nil {
		return nil, err
	}
	var portBytes [2]byte
	if _, err := io.ReadFull(client, portBytes[:]); err != nil {
		return nil, err
	}
	return &net.TCPAddr{IP: net.IPv4(address[0], address[1], address[2], address[3]), Port: int(binary.BigEndian.Uint16(portBytes[:]))}, nil
}

func writeSocksReply(client net.Conn, code byte, bound *net.TCPAddr) error {
	if code != 0 || bound == nil || bound.IP.To4() == nil {
		return writeAll(client, []byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
	}
	response := append([]byte{5, 0, 0, 1}, bound.IP.To4()...)
	response = append(response, byte(bound.Port>>8), byte(bound.Port))
	return writeAll(client, response)
}

func writeAll(writer io.Writer, value []byte) error {
	for len(value) != 0 {
		count, err := writer.Write(value)
		if err != nil {
			return err
		}
		if count == 0 {
			return io.ErrShortWrite
		}
		value = value[count:]
	}
	return nil
}

func (r *relay) dialTelegram(remote *net.TCPAddr) (net.Conn, error) {
	if remote.Port != 443 || !isTelegramEndpoint(remote) {
		return nil, errors.New("destination is not an allowed Telegram WSS endpoint")
	}
	ctx, cancel := context.WithTimeout(r.ctx, connectTimeout)
	defer cancel()
	localAddress, err := r.selectLocalAddress(ctx, remote)
	if err != nil {
		return nil, err
	}
	id := r.nextFlow.Add(1)
	flow := &flowRequest{id: id, decision: make(chan bool, 1)}
	dialer := flowDialer{
		ControlContext: func(ctx context.Context, handle syscall.Handle) error {
			if err := setPhysicalInterface(handle, r.interfaceIdx); err != nil {
				return err
			}
			if err := syscall.Bind(handle, &syscall.SockaddrInet4{Addr: localAddress}); err != nil {
				return err
			}
			bound, err := syscall.Getsockname(handle)
			if err != nil {
				return err
			}
			local, ok := bound.(*syscall.SockaddrInet4)
			if !ok || local.Port == 0 || local.Addr != localAddress {
				return errors.New("bound socket did not return the selected IPv4 tuple")
			}
			if err := r.registerFlow(flow); err != nil {
				return err
			}
			defer r.unregisterFlow(id)
			event := fmt.Sprintf("FLOW %d %d %s %d %s %d", id, r.interfaceIdx,
				net.IP(local.Addr[:]).String(), local.Port, remote.IP.String(), remote.Port)
			if err := r.writeLine(event); err != nil {
				return err
			}
			select {
			case allowed := <-flow.decision:
				if !allowed {
					return errors.New("WFP denied the Telegram flow")
				}
				return ctx.Err()
			case <-ctx.Done():
				return ctx.Err()
			}
		},
	}
	connection, err := dialer.DialContext(ctx, "tcp4", remote)
	return r.finishDial(ctx, id, connection, err)
}

// Register before checking cancellation so shutdown cannot miss a completed dial.
func (r *relay) finishDial(ctx context.Context, id uint64, connection net.Conn, err error) (net.Conn, error) {
	if err == nil {
		r.addConnection(connection)
		if err = ctx.Err(); err == nil {
			return &flowConn{Conn: connection, relay: r, id: id}, nil
		}
		r.removeConnection(connection)
		_ = connection.Close()
	}
	_ = r.writeLine(fmt.Sprintf("CLOSED %d", id))
	return nil, err
}

// net.Dialer binds again after ControlContext on Windows, invalidating an already bound WFP flow.
type flowDialer struct {
	ControlContext func(context.Context, syscall.Handle) error
}

func (d flowDialer) DialContext(ctx context.Context, network string, remote *net.TCPAddr) (net.Conn, error) {
	if network != "tcp4" || remote.IP.To4() == nil {
		return nil, errors.New("expected TCP over IPv4")
	}
	target := &syscall.SockaddrInet4{Port: remote.Port}
	copy(target.Addr[:], remote.IP.To4())
	handle, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_STREAM, syscall.IPPROTO_TCP)
	if err != nil {
		return nil, err
	}
	syscall.CloseOnExec(handle)
	if err := d.ControlContext(ctx, handle); err != nil {
		syscall.Closesocket(handle)
		return nil, err
	}
	bound, err := syscall.Getsockname(handle)
	if err != nil {
		syscall.Closesocket(handle)
		return nil, err
	}
	local, ok := bound.(*syscall.SockaddrInet4)
	if !ok || local.Port == 0 {
		syscall.Closesocket(handle)
		return nil, errors.New("missing TCP binding")
	}
	c := &boundSocket{
		socket: handle,
		local:  &net.TCPAddr{IP: net.IP(local.Addr[:]), Port: local.Port},
		remote: remote,
	}
	if err := c.connect(ctx, target); err != nil {
		c.Close()
		return nil, err
	}
	return c, nil
}

type socketOperation struct {
	serial           sync.Mutex
	op               syscall.Overlapped
	deadline         time.Time
	timer            *time.Timer
	pending, expired bool
}

type boundSocket struct {
	socket        syscall.Handle
	local, remote *net.TCPAddr
	read, write   socketOperation
	mu            sync.Mutex
	closed        bool
}

func (c *boundSocket) LocalAddr() net.Addr  { return c.local }
func (c *boundSocket) RemoteAddr() net.Addr { return c.remote }

var (
	kernel32            = syscall.NewLazyDLL("kernel32.dll")
	createEvent         = kernel32.NewProc("CreateEventW")
	getOverlappedResult = kernel32.NewProc("GetOverlappedResult")
)

func (op *socketOperation) prepare() error {
	event, _, err := createEvent.Call(0, 1, 0, 0)
	if event == 0 {
		return err
	}
	op.op = syscall.Overlapped{HEvent: syscall.Handle(event)}
	return nil
}

// Cancellation only requests completion. Wait for this operation before releasing its pinned buffers.
func (op *socketOperation) wait(socket syscall.Handle) (int, error) {
	var count uint32
	ok, _, err := getOverlappedResult.Call(uintptr(socket), uintptr(unsafe.Pointer(&op.op)), uintptr(unsafe.Pointer(&count)), 1)
	if ok == 0 {
		return 0, err
	}
	return int(count), nil
}

func (c *boundSocket) connect(ctx context.Context, target *syscall.SockaddrInet4) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := c.write.prepare(); err != nil {
		return err
	}
	op := &c.write.op
	defer syscall.CloseHandle(op.HEvent)
	var pinned runtime.Pinner
	pinned.Pin(op)
	defer pinned.Unpin()
	err := syscall.ConnectEx(c.socket, target, nil, 0, nil, op)
	if err == syscall.ERROR_IO_PENDING {
		done := make(chan struct{})
		stop := context.AfterFunc(ctx, func() {
			defer close(done)
			_ = syscall.CancelIoEx(c.socket, op)
		})
		_, err = c.write.wait(c.socket)
		if !stop() {
			<-done
		}
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if err != nil {
		return err
	}
	return syscall.Setsockopt(c.socket, syscall.SOL_SOCKET, syscall.SO_UPDATE_CONNECT_CONTEXT, nil, 0)
}

func (c *boundSocket) SetDeadline(t time.Time) error {
	return c.setDeadline(t, &c.read, &c.write)
}

func (c *boundSocket) SetReadDeadline(t time.Time) error {
	return c.setDeadline(t, &c.read)
}

func (c *boundSocket) SetWriteDeadline(t time.Time) error {
	return c.setDeadline(t, &c.write)
}

func (c *boundSocket) setDeadline(t time.Time, ops ...*socketOperation) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return net.ErrClosed
	}
	for _, op := range ops {
		if op.timer != nil {
			op.timer.Stop()
			op.timer = nil
		}
		op.deadline = t
		if !t.IsZero() {
			op.timer = time.AfterFunc(time.Until(t), func() {
				c.mu.Lock()
				defer c.mu.Unlock()
				if !c.closed && op.pending && op.deadline == t {
					op.expired = true
					_ = syscall.CancelIoEx(c.socket, &op.op)
				}
			})
		}
	}
	return nil
}

func (c *boundSocket) Read(p []byte) (int, error) {
	return c.transfer(&c.read, p)
}

func (c *boundSocket) Write(p []byte) (int, error) {
	return c.transfer(&c.write, p)
}

func (c *boundSocket) transfer(op *socketOperation, p []byte) (int, error) {
	op.serial.Lock()
	defer op.serial.Unlock()
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return 0, net.ErrClosed
	}
	if len(p) == 0 {
		return 0, nil
	}
	if !op.deadline.IsZero() && !time.Now().Before(op.deadline) {
		return 0, os.ErrDeadlineExceeded
	}
	buf := syscall.WSABuf{Len: uint32(min(len(p), 1<<30)), Buf: &p[0]}
	if err := op.prepare(); err != nil {
		return 0, err
	}
	defer syscall.CloseHandle(op.op.HEvent)
	var flags uint32
	var pinned runtime.Pinner
	pinned.Pin(&p[0])
	pinned.Pin(&op.op)
	pinned.Pin(&flags)
	defer pinned.Unpin()
	var err error
	if op == &c.read {
		err = syscall.WSARecv(c.socket, &buf, 1, nil, &flags, &op.op, nil)
	} else {
		err = syscall.WSASend(c.socket, &buf, 1, nil, 0, &op.op, nil)
	}
	if err != nil && err != syscall.ERROR_IO_PENDING {
		return 0, err
	}
	op.pending, op.expired = true, false
	c.mu.Unlock()
	n, err := op.wait(c.socket)
	c.mu.Lock()
	op.pending = false
	switch {
	case c.closed:
		return n, net.ErrClosed
	case err != nil && op.expired:
		return n, os.ErrDeadlineExceeded
	case err != nil:
		return n, err
	case op == &c.read && n == 0:
		return 0, io.EOF
	case op == &c.write && n < len(p):
		return n, io.ErrShortWrite
	}
	return n, nil
}

func (c *boundSocket) CloseWrite() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return net.ErrClosed
	}
	return syscall.Shutdown(c.socket, syscall.SHUT_WR)
}

func (c *boundSocket) Close() error {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return net.ErrClosed
	}
	c.closed = true
	for _, op := range []*socketOperation{&c.read, &c.write} {
		if op.timer != nil {
			op.timer.Stop()
		}
		if op.pending {
			_ = syscall.CancelIoEx(c.socket, &op.op)
		}
	}
	c.mu.Unlock()

	// Keep the socket alive until both cancelled operations have completed.
	c.read.serial.Lock()
	c.write.serial.Lock()
	err := syscall.Closesocket(c.socket)
	c.write.serial.Unlock()
	c.read.serial.Unlock()
	return err
}

func (r *relay) selectLocalAddress(ctx context.Context, remote *net.TCPAddr) ([4]byte, error) {
	var local [4]byte
	dialer := net.Dialer{
		Timeout: connectTimeout,
		ControlContext: func(_ context.Context, _ string, _ string, raw syscall.RawConn) error {
			var optionErr error
			err := raw.Control(func(fd uintptr) {
				optionErr = setPhysicalInterface(syscall.Handle(fd), r.interfaceIdx)
			})
			if err != nil {
				return err
			}
			return optionErr
		},
	}
	connection, err := dialer.DialContext(ctx, "udp4", net.JoinHostPort(remote.IP.String(), strconv.Itoa(remote.Port)))
	if err != nil {
		return local, err
	}
	defer connection.Close()
	address, ok := connection.LocalAddr().(*net.UDPAddr)
	if !ok || address.IP.To4() == nil {
		return local, errors.New("physical route probe did not select IPv4")
	}
	copy(local[:], address.IP.To4())
	return local, nil
}

func setPhysicalInterface(handle syscall.Handle, interfaceIndex int) error {
	value := uint32(interfaceIndex)
	value = value>>24 | (value>>8)&0x0000ff00 | (value<<8)&0x00ff0000 | value<<24
	return syscall.SetsockoptInt(handle, syscall.IPPROTO_IP, ipUnicastIf, int(value))
}

func (r *relay) registerFlow(flow *flowRequest) error {
	r.flowsMu.Lock()
	defer r.flowsMu.Unlock()
	if r.ctx.Err() != nil {
		return errors.New("underlay relay is closed")
	}
	r.flows[flow.id] = flow
	return nil
}

func (r *relay) unregisterFlow(id uint64) {
	r.flowsMu.Lock()
	delete(r.flows, id)
	r.flowsMu.Unlock()
}

func (r *relay) addConnection(connection net.Conn) {
	r.flowsMu.Lock()
	r.connections[connection] = struct{}{}
	r.flowsMu.Unlock()
}

func (r *relay) removeConnection(connection net.Conn) {
	r.flowsMu.Lock()
	delete(r.connections, connection)
	r.flowsMu.Unlock()
}

func (r *relay) writeLine(line string) error {
	if len(line) > maxLine || strings.ContainsAny(line, "\r\n") {
		return errors.New("invalid control event")
	}
	r.outMu.Lock()
	defer r.outMu.Unlock()
	_, err := fmt.Fprintln(os.Stdout, line)
	return err
}

func (r *relay) shutdown() {
	r.cancel()
	_ = r.listener.Close()
	r.flowsMu.Lock()
	for _, flow := range r.flows {
		select {
		case flow.decision <- false:
		default:
		}
	}
	for connection := range r.connections {
		_ = connection.Close()
	}
	r.flowsMu.Unlock()
}

type flowConn struct {
	net.Conn
	relay *relay
	id    uint64
	once  sync.Once
}

func (c *flowConn) CloseWrite() error {
	if conn, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return conn.CloseWrite()
	}
	return errors.ErrUnsupported
}

func (c *flowConn) Close() error {
	var closeErr error
	c.once.Do(func() {
		closeErr = c.Conn.Close()
		c.relay.removeConnection(c.Conn)
		if err := c.relay.writeLine(fmt.Sprintf("CLOSED %d", c.id)); closeErr == nil {
			closeErr = err
		}
	})
	return closeErr
}

func isTelegramEndpoint(remote *net.TCPAddr) bool {
	if remote == nil || remote.IP.To4() == nil {
		return false
	}
	return telegramIPs[remote.IP.To4().String()]
}

var telegramIPs = map[string]bool{
	"149.154.175.50": true, "149.154.175.51": true, "149.154.175.53": true,
	"149.154.175.54": true, "149.154.175.52": true, "149.154.167.41": true,
	"149.154.174.100": true, "149.154.175.209": true,
	"149.154.167.50": true, "149.154.167.51": true, "149.154.167.220": true,
	"149.154.167.151": true, "149.154.167.222": true, "149.154.167.223": true,
	"149.154.162.123": true, "95.161.76.100": true, "149.154.175.100": true,
	"149.154.175.101": true, "149.154.175.102": true, "149.154.167.91": true,
	"149.154.167.92": true, "149.154.164.250": true, "149.154.166.120": true,
	"149.154.166.121": true, "149.154.167.118": true, "149.154.165.111": true,
	"91.108.56.100": true, "91.108.56.101": true, "91.108.56.116": true,
	"91.108.56.126": true, "149.154.171.5": true, "91.108.56.102": true,
	"91.108.56.128": true, "91.108.56.151": true, "91.105.192.100": true,
}
