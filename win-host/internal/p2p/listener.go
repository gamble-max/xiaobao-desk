package p2p

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/tls"
	"encoding/binary"
	"encoding/json"
	"log"
	"net"
	"strings"
	"sync"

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

// Serve starts the TCP TLS 1.3 listener and UDP hole-punch responder until ctx is canceled.
func (l *Listener) Serve(ctx context.Context) error {
	ln, err := tls.Listen("tcp", l.addr, l.tlsCfg)
	if err != nil {
		return err
	}
	defer ln.Close()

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
	for {
		conn, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			log.Printf("[p2p] accept error: %v", err)
			continue
		}
		fc := protocol.NewFrameConn(conn)
		go l.handler(conn, fc)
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
