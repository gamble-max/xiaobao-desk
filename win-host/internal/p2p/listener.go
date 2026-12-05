package p2p

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/tls"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/xiaobaodesk/win-host/internal/netbind"
	"github.com/xiaobaodesk/win-host/internal/protocol"
)

// ConnHandler handles an accepted TLS 1.3 P2P client connection.
type ConnHandler func(conn net.Conn, fc *protocol.FrameConn)

type udpSession struct {
	mu      sync.Mutex
	gcm     cipher.AEAD
	maxSeq  uint64
	onInput func([]byte)
}

// Listener runs the dual-stack [::]:21118 TLS 1.3 direct P2P listener
// and optional UDP hole-punch / LAN discovery / authenticated input listener on the same port.
type Listener struct {
	addr        string
	tlsCfg      *tls.Config
	handler     ConnHandler
	hostID      string
	hostName    string
	listenPort  int
	certSHA     string
	udpMu       sync.RWMutex
	udpSessions map[uint64]*udpSession
	onReady     func()
}

func NewListener(addr string, tlsCfg *tls.Config, handler ConnHandler) *Listener {
	return &Listener{
		addr:        addr,
		tlsCfg:      tlsCfg,
		handler:     handler,
		listenPort:  21118,
		udpSessions: make(map[uint64]*udpSession),
	}
}

// SetOnReady registers a callback invoked once the primary TCP listener is bound and ready.
func (l *Listener) SetOnReady(fn func()) {
	l.onReady = fn
}

// ListenPort returns the configured UDP/TCP listen port.
func (l *Listener) ListenPort() int {
	return l.listenPort
}

// RegisterUDPSession registers an authenticated AES-256-GCM UDP input session.
func (l *Listener) RegisterUDPSession(sid uint64, key []byte, onInput func([]byte)) {
	block, err := aes.NewCipher(key)
	if err != nil {
		log.Printf("[p2p] RegisterUDPSession invalid key (sid=%016x): %v", sid, err)
		return
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		log.Printf("[p2p] RegisterUDPSession GCM error (sid=%016x): %v", sid, err)
		return
	}
	l.udpMu.Lock()
	l.udpSessions[sid] = &udpSession{
		gcm:     gcm,
		onInput: onInput,
	}
	l.udpMu.Unlock()
}

// UnregisterUDPSession removes a UDP input session.
func (l *Listener) UnregisterUDPSession(sid uint64) {
	l.udpMu.Lock()
	delete(l.udpSessions, sid)
	l.udpMu.Unlock()
}

// SetAnnounceInfo sets public host identity metadata returned to LAN UDP discovery probes.
func (l *Listener) SetAnnounceInfo(hostID, hostName string, listenPort int, certSHA256 string) {
	l.hostID = hostID
	l.hostName = hostName
	if listenPort > 0 {
		l.listenPort = listenPort
	}
	l.certSHA = certSHA256
}

func isWildcardHost(host string) bool {
	return host == "" || host == "::" || host == "0.0.0.0"
}

type boundV6Entry struct {
	tcpLn   net.Listener
	udpConn *net.UDPConn
	ifIndex uint32
}

func (l *Listener) serveTCP(ctx context.Context, ln net.Listener) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			log.Printf("[p2p] accept error: %v", err)
			continue
		}
		fc := protocol.NewFrameConn(conn)
		go l.handler(conn, fc)
	}
}

// Serve starts the TCP TLS 1.3 listener and UDP hole-punch responder until ctx is canceled.
func (l *Listener) Serve(ctx context.Context) error {
	host, portStr, splitErr := net.SplitHostPort(l.addr)
	port, _ := strconv.Atoi(portStr)
	if runtime.GOOS == "windows" && splitErr == nil && isWildcardHost(host) && port > 0 {
		return l.serveWindowsBypassTUN(ctx, port)
	}

	ln, err := tls.Listen("tcp", l.addr, l.tlsCfg)
	if err != nil {
		return err
	}
	defer ln.Close()
	if l.onReady != nil {
		l.onReady()
	}

	// Also listen on UDP for hole-punch coordination packets
	if udpAddr, err := net.ResolveUDPAddr("udp", l.addr); err == nil {
		if udpConn, err := net.ListenUDP("udp", udpAddr); err == nil {
			defer udpConn.Close()
			go l.serveUDP(ctx, udpConn)
		}
	}

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()

	log.Printf("[p2p] TLS 1.3 dual-stack listener active on %s", l.addr)
	l.serveTCP(ctx, ln)
	return nil
}

func (l *Listener) serveWindowsBypassTUN(ctx context.Context, port int) error {
	addr4 := fmt.Sprintf("0.0.0.0:%d", port)
	ln4, err := tls.Listen("tcp4", addr4, l.tlsCfg)
	if err != nil {
		return err
	}
	defer ln4.Close()
	if l.onReady != nil {
		l.onReady()
	}

	var udpConn4 *net.UDPConn
	var lnLo6 net.Listener
	var udpLo6 *net.UDPConn

	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		l.serveTCP(ctx, ln4)
	}()

	if udpAddr4, err := net.ResolveUDPAddr("udp4", addr4); err == nil {
		if uc, err := net.ListenUDP("udp4", udpAddr4); err == nil {
			udpConn4 = uc
			defer uc.Close()
			wg.Add(1)
			go func() {
				defer wg.Done()
				l.serveUDP(ctx, uc)
			}()
		}
	}

	// Best-effort loopback ::1 listener for local diagnostics
	addrLo6 := fmt.Sprintf("[::1]:%d", port)
	if l6, err := tls.Listen("tcp6", addrLo6, l.tlsCfg); err == nil {
		lnLo6 = l6
		defer l6.Close()
		wg.Add(1)
		go func() {
			defer wg.Done()
			l.serveTCP(ctx, l6)
		}()
	}
	if udpLo6Addr, err := net.ResolveUDPAddr("udp6", addrLo6); err == nil {
		if u6, err := net.ListenUDP("udp6", udpLo6Addr); err == nil {
			udpLo6 = u6
			defer u6.Close()
			wg.Add(1)
			go func() {
				defer wg.Done()
				l.serveUDP(ctx, u6)
			}()
		}
	}

	activeV6 := make(map[string]*boundV6Entry)
	closeV6Entry := func(e *boundV6Entry) {
		if e == nil {
			return
		}
		if e.tcpLn != nil {
			_ = e.tcpLn.Close()
		}
		if e.udpConn != nil {
			_ = e.udpConn.Close()
		}
	}
	syncV6 := func() {
		desired := make(map[string]netbind.PhysicalIPv6Binding)
		for _, b := range netbind.ListPhysicalPublicIPv6Bindings() {
			desired[b.IP.String()] = b
		}
		for key, cur := range activeV6 {
			d, ok := desired[key]
			if !ok || cur.ifIndex != d.IfIndex {
				closeV6Entry(cur)
				delete(activeV6, key)
			}
		}
		for key, b := range desired {
			if _, exists := activeV6[key]; exists {
				continue
			}
			rawLn, err := netbind.ListenPhysicalIPv6TCP(ctx, b.IP, port, b.IfIndex)
			if err != nil {
				log.Printf("[p2p] physical IPv6 TCP bind [%s]:%d (if=%d %s) failed: %v", key, port, b.IfIndex, b.Name, err)
				continue
			}
			tlsLn := tls.NewListener(rawLn, l.tlsCfg)
			entry := &boundV6Entry{tcpLn: tlsLn, ifIndex: b.IfIndex}
			if uc, uerr := netbind.ListenPhysicalIPv6UDP(ctx, b.IP, port, b.IfIndex); uerr == nil {
				entry.udpConn = uc
				wg.Add(1)
				go func(c *net.UDPConn) {
					defer wg.Done()
					l.serveUDP(ctx, c)
				}(uc)
			}
			activeV6[key] = entry
			wg.Add(1)
			go func(ln net.Listener) {
				defer wg.Done()
				l.serveTCP(ctx, ln)
			}(tlsLn)
			log.Printf("[p2p] physical IPv6 bypass-TUN listener active on [%s]:%d (if=%d %s)", key, port, b.IfIndex, b.Name)
		}
	}

	syncV6()
	log.Printf("[p2p] TLS 1.3 IPv4+physical-IPv6 listener active on :%d", port)

	ticker := time.NewTicker(15 * time.Second)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			_ = ln4.Close()
			if udpConn4 != nil {
				_ = udpConn4.Close()
			}
			if lnLo6 != nil {
				_ = lnLo6.Close()
			}
			if udpLo6 != nil {
				_ = udpLo6.Close()
			}
			for k, e := range activeV6 {
				closeV6Entry(e)
				delete(activeV6, k)
			}
			wg.Wait()
			return nil
		case <-ticker.C:
			syncV6()
		}
	}
}

func (l *Listener) serveUDP(ctx context.Context, conn *net.UDPConn) {
	buf := make([]byte, 4096)
	for {
		if ctx.Err() != nil {
			return
		}
		n, raddr, err := conn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		if n >= 36 && string(buf[0:4]) == "XBU1" {
			sid := binary.BigEndian.Uint64(buf[4:12])
			seq := binary.BigEndian.Uint64(buf[12:20])

			l.udpMu.RLock()
			sess := l.udpSessions[sid]
			l.udpMu.RUnlock()
			if sess == nil {
				continue
			}

			sess.mu.Lock()
			if seq <= sess.maxSeq {
				sess.mu.Unlock()
				continue
			}
			var nonce [12]byte
			copy(nonce[4:], buf[12:20])
			plaintext, err := sess.gcm.Open(nil, nonce[:], buf[20:n], buf[0:20])
			if err != nil {
				sess.mu.Unlock()
				continue
			}
			sess.maxSeq = seq
			onInput := sess.onInput
			sess.mu.Unlock()

			if strings.Contains(string(plaintext), "\"udp_probe\"") {
				var ack [20]byte
				copy(ack[0:4], "XBUA")
				copy(ack[4:12], buf[4:12])
				copy(ack[12:20], buf[12:20])
				_, _ = conn.WriteToUDP(ack[:], raddr)
				continue
			}

			if onInput != nil {
				onInput(plaintext)
			}
			continue
		}
		if n > 0 && n <= 256 {
			msg := strings.TrimSpace(string(buf[:n]))
			if l.certSHA != "" && (strings.Contains(msg, "xb_discover") || msg == "XB_DISCOVER_V1") {
				resp, _ := json.Marshal(map[string]any{
					"type":        "xb_announce",
					"host_id":     l.hostID,
					"name":        l.hostName,
					"port":        l.listenPort,
					"cert_sha256": l.certSHA,
				})
				_, _ = conn.WriteToUDP(resp, raddr)
				continue
			}
			// Echo small hole-punch probe packets
			_, _ = conn.WriteToUDP(buf[:n], raddr)
		}
	}
}
