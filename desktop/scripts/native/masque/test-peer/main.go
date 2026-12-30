// Loopback-only test peer for installed usque; optional inherited channel reaches a restricted runner relay.
package main

import (
	"bufio"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	connectip "github.com/Diniboy1123/connect-ip-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/yosida95/uritemplate/v3"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

var (
	eventMu sync.Mutex
	clientIP = netip.MustParseAddr("192.0.2.2")
	serverIP = netip.MustParseAddr("192.0.2.10")
	template = uritemplate.MustNew("https://cloudflareaccess.com")
	destinationPort uint16 = 18080
	httpsChannel net.Conn
	httpsOnce sync.Once
	policyFixture bool
	listenHost = "127.0.0.1"
)

// Events contain only fixed labels and the public loopback port.
func event(format string, args ...any) {
	eventMu.Lock()
	defer eventMu.Unlock()
	fmt.Printf(format+"\n", args...)
}

func must[T any](value T, err error) T {
	if err != nil {
		panic("fixture initialization failed")
	}
	return value
}

func publicPEM(key *ecdsa.PrivateKey) string {
	der := must(x509.MarshalPKIXPublicKey(&key.PublicKey))
	return string(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der}))
}

func writeConfig(dir, name string, client, pin *ecdsa.PrivateKey) {
	der := must(x509.MarshalECPrivateKey(client))
	config := map[string]string{
		"private_key": base64.StdEncoding.EncodeToString(der),
		"endpoint_pub_key": publicPEM(pin),
		"endpoint_v4": listenHost, "endpoint_h2_v4": listenHost,
		"ipv4": clientIP.String(), "ipv6": "fd00::2", "id": "local-fixture",
	}
	data := must(json.Marshal(config))
	if os.WriteFile(filepath.Join(dir, name), data, 0600) != nil {
		panic("fixture configuration failed")
	}
}

func allowedPacket(packet []byte) bool {
	if len(packet) < 20 || packet[0]>>4 != 4 || packet[9] != 6 {
		return false
	}
	header := int(packet[0]&15) * 4
	if header < 20 || len(packet) < header+20 ||
		binary.BigEndian.Uint16(packet[6:8])&0x3fff != 0 {
		return false
	}
	return netip.AddrFrom4([4]byte(packet[12:16])) == clientIP &&
		netip.AddrFrom4([4]byte(packet[16:20])) == serverIP &&
		binary.BigEndian.Uint16(packet[header+2:header+4]) == destinationPort
}

func echo(conn net.Conn) {
	if httpsChannel != nil {
		httpsOnce.Do(func() { forwardHTTPS(conn) })
		_ = conn.Close()
		return
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
	line, err := bufio.NewReaderSize(conn, 128).ReadString('\n')
	if err != nil || len(line) != len("OZERO-MASQUE:")+64+1 ||
		!strings.HasPrefix(line, "OZERO-MASQUE:") {
		return
	}
	if _, err := hex.DecodeString(line[len("OZERO-MASQUE:"):len(line)-1]); err != nil {
		return
	}
	if _, err := conn.Write([]byte("ECHO:" + line)); err == nil {
		event("TRANSFER")
	}
}

func serveEcho(listener net.Listener) {
	for {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		go echo(conn)
	}
}

// The inherited Unix channel reaches a runner relay restricted to github.com:443.
// The peer itself has no external route. Only one TCP connection is admitted.
func forwardHTTPS(conn net.Conn) {
	defer conn.Close()
	defer httpsChannel.Close()
	_ = conn.SetDeadline(time.Now().Add(30 * time.Second))
	_ = httpsChannel.SetDeadline(time.Now().Add(30 * time.Second))
	if policyFixture {
		var address [4]byte
		if _, err := io.ReadFull(httpsChannel, address[:]); err != nil {
			event("ERROR https-address")
			return
		}
	}
	if _, err := httpsChannel.Write([]byte("H")); err != nil {
		event("ERROR https-relay")
		return
	}
	done := make(chan struct{})
	go func() {
		_, _ = io.Copy(httpsChannel, io.LimitReader(conn, 256*1024))
		close(done)
	}()
	_, err := io.Copy(conn, io.LimitReader(httpsChannel, 256*1024))
	_ = conn.Close()
	_ = httpsChannel.Close()
	<-done
	if err != nil {
		event("ERROR https-relay")
		return
	}
	event("HTTPS_RELAYED")
}

func handleTunnel(w http.ResponseWriter, r *http.Request) {
	req, err := connectip.ParseRequest(r, template, "cf-connect-ip")
	if err != nil {
		event("ERROR request")
		http.Error(w, "invalid CONNECT-IP", http.StatusBadRequest)
		return
	}
	dev, tunNet, err := netstack.CreateNetTUN([]netip.Addr{serverIP}, nil, 1280)
	if err != nil {
		http.Error(w, "netstack unavailable", http.StatusInternalServerError)
		event("ERROR netstack")
		return
	}
	defer dev.Close()
	listener, err := tunNet.ListenTCPAddrPort(netip.AddrPortFrom(serverIP, destinationPort))
	if err != nil {
		http.Error(w, "listener unavailable", http.StatusInternalServerError)
		event("ERROR listener")
		return
	}
	defer listener.Close()
	proxy := &connectip.Proxy{}
	tunnel, err := proxy.Proxy(w, req)
	if err != nil {
		event("ERROR proxy")
		return
	}
	defer tunnel.Close()
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	err = tunnel.AssignAddresses(ctx, []netip.Prefix{netip.PrefixFrom(clientIP, 32)})
	if err == nil {
		err = tunnel.AdvertiseRoute(ctx, []connectip.IPRoute{{StartIP: serverIP, EndIP: serverIP, IPProtocol: 6}})
	}
	cancel()
	if err != nil {
		event("ERROR capsules")
		return
	}
	event("CONNECT")
	go serveEcho(listener)
	go func() {
		buf := make([]byte, 1280)
		sizes := make([]int, 1)
		for {
			_, err := dev.Read([][]byte{buf}, sizes, 0)
			if err != nil {
				return
			}
			if _, err = tunnel.WritePacket(buf[:sizes[0]]); err != nil {
				return
			}
		}
	}()
	buf := make([]byte, 1280)
	for {
		n, err := tunnel.ReadPacket(buf, false)
		if err != nil {
			return
		}
		if !allowedPacket(buf[:n]) {
			continue
		}
		if _, err = dev.Write([][]byte{buf[:n]}, 0); err != nil {
			return
		}
	}
}

func configureHTTPSRelay(fdText string) {
	if fdText == "" {
		return
	}
	fd := must(strconv.Atoi(fdText))
	file := os.NewFile(uintptr(fd), "https-channel")
	if file == nil {
		panic("missing fixture channel")
	}
	channel := must(net.FileConn(file))
	_ = file.Close()
	if _, ok := channel.(*net.UnixConn); !ok {
		_ = channel.Close()
		panic("invalid fixture channel")
	}
	httpsChannel = channel
	destinationPort = 443
}

func configurePolicyFixture() {
	if os.Getenv("OZERO_MASQUE_POLICY_FIXTURE") != "1" {
		return
	}
	interfaces := must(net.Interfaces())
	peer := must(net.InterfaceByName("lab1"))
	addresses := must(peer.Addrs())
	found := false
	for _, address := range addresses {
		if address.String() == "192.0.2.2/30" {
			found = true
		}
	}
	if httpsChannel == nil || len(interfaces) != 2 || !found {
		panic("policy fixture requires an isolated peer namespace")
	}
	policyFixture = true
	listenHost = "192.0.2.2"
	clientIP = netip.MustParseAddr("10.254.254.2")
	serverIP = netip.MustParseAddr("203.0.113.14")
}

func fixtureTLSConfig(dir string) *tls.Config {
	client := must(ecdsa.GenerateKey(elliptic.P256(), rand.Reader))
	server := must(ecdsa.GenerateKey(elliptic.P256(), rand.Reader))
	wrong := must(ecdsa.GenerateKey(elliptic.P256(), rand.Reader))
	writeConfig(dir, "valid.json", client, server)
	writeConfig(dir, "wrong.json", client, wrong)
	now := time.Now()
	certTemplate := &x509.Certificate{
		SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "local MASQUE fixture"},
		NotBefore: now.Add(-time.Hour), NotAfter: now.Add(time.Hour),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der := must(x509.CreateCertificate(rand.Reader, certTemplate, certTemplate, &server.PublicKey, server))
	return &tls.Config{
		MinVersion: tls.VersionTLS13,
		Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: server}},
		ClientAuth: tls.RequireAnyClientCert,
		VerifyPeerCertificate: func(raw [][]byte, _ [][]*x509.Certificate) error {
			if len(raw) != 1 {
				return errors.New("invalid client certificate")
			}
			cert, err := x509.ParseCertificate(raw[0])
			if err != nil {
				return err
			}
			pub, ok := cert.PublicKey.(*ecdsa.PublicKey)
			if !ok || !pub.Equal(&client.PublicKey) {
				return errors.New("unexpected client key")
			}
			return nil
		},
		GetConfigForClient: func(_ *tls.ClientHelloInfo) (*tls.Config, error) {
			event("HANDSHAKE")
			return nil, nil
		},
	}
}

func startH3Server(address string, tlsConfig *tls.Config) (int, func()) {
	udp := must(net.ListenPacket("udp4", address))
	port := udp.LocalAddr().(*net.UDPAddr).Port
	server := &http3.Server{
		TLSConfig: tlsConfig, EnableDatagrams: true,
		AdditionalSettings: map[uint64]uint64{0x276: 1},
		Handler: http.HandlerFunc(handleTunnel),
	}
	go func() {
		if err := server.Serve(udp); err != nil && !errors.Is(err, http.ErrServerClosed) {
			event("ERROR serve")
		}
	}()
	return port, func() {
		_ = server.Close()
		_ = udp.Close()
	}
}

type fixtureServer struct {
	port      int
	startOn   func(string, *tls.Config) (int, func())
	tlsConfig *tls.Config
	close     func()
}

func (s *fixtureServer) start() {
	address := net.JoinHostPort(listenHost, strconv.Itoa(s.port))
	s.port, s.close = s.startOn(address, s.tlsConfig)
	event("READY %d", s.port)
}

func (s *fixtureServer) stop() {
	if s.close != nil {
		s.close()
		s.close = nil
	}
}

func main() {
	if len(os.Args) != 3 || (os.Args[2] != "h3" && os.Args[2] != "h2") {
		os.Exit(1)
	}
	startOn := startH3Server
	if os.Args[2] == "h2" {
		startOn = startH2Server
	}
	configureHTTPSRelay(os.Getenv("OZERO_MASQUE_HTTPS_FD"))
	configurePolicyFixture()
	server := fixtureServer{startOn: startOn, tlsConfig: fixtureTLSConfig(os.Args[1])}
	defer server.stop()
	server.start()
	scanner := bufio.NewScanner(os.Stdin)
	for scanner.Scan() {
		switch scanner.Text() {
		case "stop":
			server.stop()
			event("STOPPED")
		case "start":
			if server.close != nil {
				event("ERROR duplicate-start")
				return
			}
			server.start()
		case "quit":
			return
		default:
			event("ERROR command")
			return
		}
	}
}
