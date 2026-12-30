// HTTP/2 CONNECT-IP test peer for the pinned usque fork. TLS and the
// same userspace IP/TCP stack as the HTTP/3 fixture, never an external route.
package main

import (
	"bufio"
	"crypto/tls"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"time"

	"github.com/quic-go/quic-go/quicvarint"
	"golang.org/x/net/http2"
	"golang.zx2c4.com/wireguard/tun"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

func startH2Server(address string, tlsConfig *tls.Config) (int, func()) {
	tcp := must(net.Listen("tcp4", address))
	port := tcp.Addr().(*net.TCPAddr).Port
	server := &http.Server{
		TLSConfig: tlsConfig.Clone(), Handler: http.HandlerFunc(handleH2Tunnel),
		ReadHeaderTimeout: 5 * time.Second,
	}
	if err := http2.ConfigureServer(server, &http2.Server{}); err != nil {
		_ = tcp.Close()
		_ = server.Close()
		panic("fixture HTTP/2 setup failed")
	}
	go func() {
		if err := server.ServeTLS(tcp, "", ""); err != nil && !errors.Is(err, http.ErrServerClosed) {
			event("ERROR serve")
		}
	}()
	return port, func() {
		_ = server.Close()
	}
}

// The pinned DialH2 uses ordinary CONNECT, not Extended CONNECT. Its type 0
// capsules contain the raw IP packet, with no RFC 9297 datagram Context ID.
func handleH2Tunnel(w http.ResponseWriter, r *http.Request) {
	// This handler is only installed on ServeTLS with HTTP/2 configured.
	// Standard CONNECT has no :scheme, so Go's HTTP/2 Request.TLS may be nil.
	if r.ProtoMajor != 2 || r.Method != http.MethodConnect ||
		r.Host != "cloudflareaccess.com:443" ||
		r.Header.Get("cf-connect-proto") != "cf-connect-ip" ||
		r.Header.Get("pq-enabled") != "false" {
		event("ERROR request")
		http.Error(w, "invalid CONNECT-IP", http.StatusBadRequest)
		return
	}
	dev, tunNet, err := netstack.CreateNetTUN([]netip.Addr{serverIP}, nil, 1280)
	if err != nil {
		event("ERROR netstack")
		http.Error(w, "netstack unavailable", http.StatusInternalServerError)
		return
	}
	// The response writer may not outlive this handler. Close the net stack
	// to unblock its reader and wait for the exact writer before returning.
	var writerDone chan struct{}
	defer func() {
		_ = dev.Close()
		if writerDone != nil {
			<-writerDone
		}
	}()
	listener, err := tunNet.ListenTCPAddrPort(netip.AddrPortFrom(serverIP, destinationPort))
	if err != nil {
		event("ERROR listener")
		http.Error(w, "listener unavailable", http.StatusInternalServerError)
		return
	}
	defer listener.Close()
	controller := http.NewResponseController(w)
	w.WriteHeader(http.StatusOK)
	if err := controller.Flush(); err != nil {
		return
	}
	event("CONNECT")
	go serveEcho(listener)
	writerDone = make(chan struct{})
	go func() {
		defer close(writerDone)
		writeH2Capsules(w, controller, dev)
	}()
	readH2Capsules(r.Body, dev)
}

func writeH2Capsules(w io.Writer, controller *http.ResponseController, dev tun.Device) {
	buf := make([]byte, 1280)
	sizes := make([]int, 1)
	for {
		_, err := dev.Read([][]byte{buf}, sizes, 0)
		if err != nil {
			return
		}
		frame := quicvarint.Append(nil, 0)
		frame = quicvarint.Append(frame, uint64(sizes[0]))
		frame = append(frame, buf[:sizes[0]]...)
		// A closed or non-reading peer must not leave the handler waiting.
		if err := controller.SetWriteDeadline(time.Now().Add(5 * time.Second)); err != nil {
			return
		}
		if n, err := w.Write(frame); err != nil || n != len(frame) {
			return
		}
		if err := controller.Flush(); err != nil {
			return
		}
		_ = controller.SetWriteDeadline(time.Time{})
	}
}

// Parse bounded capsule records across fragmented or coalesced HTTP/2 DATA frames.
func readH2Capsules(body io.Reader, dev tun.Device) {
	reader := bufio.NewReader(body)
	packet := make([]byte, 1280)
	for {
		capsuleType, err := quicvarint.Read(reader)
		if err != nil {
			return
		}
		length, err := quicvarint.Read(reader)
		if err != nil {
			return
		}
		if capsuleType != 0 || length < 20 || length > uint64(len(packet)) {
			event("ERROR h2-capsule")
			return
		}
		data := packet[:int(length)]
		if _, err := io.ReadFull(reader, data); err != nil {
			return
		}
		if !allowedPacket(data) {
			continue
		}
		if _, err := dev.Write([][]byte{data}, 0); err != nil {
			return
		}
	}
}
