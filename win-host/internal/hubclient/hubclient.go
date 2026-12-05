package hubclient

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/xiaobaodesk/win-host/internal/config"
	"github.com/xiaobaodesk/win-host/internal/netbind"
	"github.com/xiaobaodesk/win-host/internal/protocol"
	"github.com/xiaobaodesk/win-host/internal/security"
	"github.com/xiaobaodesk/win-host/internal/upnp"
)

// RelayHandler is invoked when xb-hub splices a client onto the host's TLS stream via relay_bind.
// The handler takes ownership of conn and fc.
type RelayHandler func(conn net.Conn, fc *protocol.FrameConn, bind protocol.RelayBindMsg)

// Client manages outbound TLS 1.3 signaling + UDP 21116 endpoint reflection to xb-hub.
type Client struct {
	cfg           *config.Config
	hostCertSHA   string
	listenPort    int
	onRelay       RelayHandler
	serverTLS     *tls.Config
	onPunch       func(conn net.Conn, fc *protocol.FrameConn, remote string)
}

func New(cfg *config.Config, hostCertSHA string, onRelay RelayHandler) *Client {
	port := 21118
	if _, pStr, err := net.SplitHostPort(cfg.ListenAddr); err == nil {
		if p, err := strconv.Atoi(pStr); err == nil && p > 0 {
			port = p
		}
	}
	return &Client{
		cfg:         cfg,
		hostCertSHA: hostCertSHA,
		listenPort:  port,
		onRelay:     onRelay,
	}
}

// SetDirectPunchHandler configures the server TLS config and session handler used for
// hub-coordinated bidirectional TCP simultaneous-open P2P connections.
func (c *Client) SetDirectPunchHandler(serverTLS *tls.Config, onPunch func(conn net.Conn, fc *protocol.FrameConn, remote string)) {
	c.serverTLS = serverTLS
	c.onPunch = onPunch
}

// Run maintains a persistent signaling & standby relay connection to xb-hub until ctx is canceled.
func (c *Client) Run(ctx context.Context) {
	backoff := time.Second
	for {
		if ctx.Err() != nil {
			return
		}
		handedOff, err := c.connectAndServe(ctx)
		if handedOff {
			// Stream was handed off to a client relay session; immediately reconnect a fresh standby stream.
			backoff = time.Second
			continue
		}
		if err != nil && ctx.Err() == nil {
			log.Printf("[hubclient] disconnected: %v (retrying in %s)", err, backoff)
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(backoff):
		}
		if backoff < 30*time.Second {
			backoff *= 2
		}
	}
}

func (c *Client) dialAndAuthHub(ctx context.Context) (*tls.Conn, *protocol.FrameConn, error) {
	dialCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	tlsCfg := security.NewPinnedClientTLSConfig(c.cfg.HubCertSHA256)
	if host, _, err := net.SplitHostPort(c.cfg.HubAddr); err == nil && host != "" && net.ParseIP(host) == nil {
		tlsCfg.ServerName = host
	}
	rawConn, err := netbind.DialContext(dialCtx, "tcp", c.cfg.HubAddr, 10*time.Second)
	if err != nil {
		return nil, nil, err
	}
	tlsConn := tls.Client(rawConn, tlsCfg)
	if err := tlsConn.HandshakeContext(dialCtx); err != nil {
		_ = tlsConn.Close()
		return nil, nil, fmt.Errorf("tls handshake: %w", err)
	}

	fc := protocol.NewFrameConn(tlsConn)

	// Authenticate with xb-hub (role=host)
	_ = tlsConn.SetDeadline(time.Now().Add(15 * time.Second))
	f, err := fc.ReadFrame()
	if err != nil {
		_ = tlsConn.Close()
		return nil, nil, fmt.Errorf("read challenge: %w", err)
	}
	if f.Channel != protocol.ChannelCTRL {
		_ = tlsConn.Close()
		return nil, nil, fmt.Errorf("expected CTRL challenge, got 0x%02x", f.Channel)
	}
	var ch protocol.ChallengeMsg
	if err := json.Unmarshal(f.Payload, &ch); err != nil || ch.Type != "challenge" {
		_ = tlsConn.Close()
		return nil, nil, fmt.Errorf("invalid challenge payload")
	}

	secret := c.cfg.HubAuthSecret
	if secret == "" {
		secret = c.cfg.HostPassword
	}
	authMsg := protocol.AuthMsg{
		Type:     "auth",
		DeviceID: c.cfg.HostID,
		Role:     "host",
		HMAC:     security.ComputeAuthHMAC(ch.Nonce, []byte(secret)),
	}
	if err := fc.WriteCTRL(authMsg); err != nil {
		_ = tlsConn.Close()
		return nil, nil, fmt.Errorf("write auth: %w", err)
	}

	resp, err := fc.ReadFrame()
	if err != nil {
		_ = tlsConn.Close()
		return nil, nil, fmt.Errorf("read auth_ok: %w", err)
	}
	var env protocol.CtrlEnvelope
	_ = json.Unmarshal(resp.Payload, &env)
	if env.Type != "auth_ok" {
		_ = tlsConn.Close()
		return nil, nil, fmt.Errorf("hub auth failed: %s", string(resp.Payload))
	}
	_ = tlsConn.SetDeadline(time.Time{})
	return tlsConn, fc, nil
}

func (c *Client) openRelayStream(ctx context.Context, bind protocol.RelayBindMsg) {
	if c.onRelay == nil {
		return
	}
	relayConn, relayFC, err := c.dialAndAuthHub(ctx)
	if err != nil {
		log.Printf("[hubclient] relay dial/auth failed (session=%s): %v", bind.SessionID, err)
		return
	}

	_ = relayConn.SetDeadline(time.Now().Add(15 * time.Second))
	if err := relayFC.WriteCTRL(map[string]any{
		"type":       "relay_bind",
		"role":       "host",
		"session_id": bind.SessionID,
	}); err != nil {
		_ = relayConn.Close()
		log.Printf("[hubclient] relay_bind write failed (session=%s): %v", bind.SessionID, err)
		return
	}

	resp, err := relayFC.ReadFrame()
	if err != nil {
		_ = relayConn.Close()
		log.Printf("[hubclient] relay_ready read failed (session=%s): %v", bind.SessionID, err)
		return
	}
	var env protocol.CtrlEnvelope
	if err := json.Unmarshal(resp.Payload, &env); err != nil || env.Type != "relay_ready" {
		_ = relayConn.Close()
		log.Printf("[hubclient] expected relay_ready (session=%s), got: %s", bind.SessionID, string(resp.Payload))
		return
	}
	_ = relayConn.SetDeadline(time.Time{})

	log.Printf("[hubclient] relay_ready (session=%s), handing off fresh TLS stream", bind.SessionID)
	c.onRelay(relayConn, relayFC, bind)
}

func (c *Client) connectAndServe(ctx context.Context) (handedOff bool, err error) {
	tlsConn, fc, err := c.dialAndAuthHub(ctx)
	if err != nil {
		return false, err
	}

	// 2. Collect local endpoints + UDP 21116 reflection and register with xb-hub
	endpoints := c.discoverEndpoints(ctx)
	if err := fc.WriteCTRL(protocol.PeerRegisterMsg{
		Type:      "peer_register",
		HostID:    c.cfg.HostID,
		Endpoints: endpoints,
		CertSHA:   c.hostCertSHA,
	}); err != nil {
		_ = tlsConn.Close()
		return false, fmt.Errorf("peer_register: %w", err)
	}
	log.Printf("[hubclient] registered host %s with %d endpoints", c.cfg.HostID, len(endpoints))

	// 3. Keepalive ticker (10s) & local interface monitor (8s)
	lastSig := localInterfaceIPsSignature()
	stopBG := make(chan struct{})
	defer close(stopBG)
	go func() {
		pingTicker := time.NewTicker(10 * time.Second)
		ifaceTicker := time.NewTicker(8 * time.Second)
		defer pingTicker.Stop()
		defer ifaceTicker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-stopBG:
				return
			case <-pingTicker.C:
				_ = fc.WriteCTRL(protocol.PingPongMsg{Type: "ping", Ts: time.Now().UnixMilli()})
			case <-ifaceTicker.C:
				sig := localInterfaceIPsSignature()
				if sig != lastSig {
					lastSig = sig
					newEps := c.discoverEndpoints(ctx)
					if err := fc.WriteCTRL(protocol.PeerRegisterMsg{
						Type:      "peer_register",
						HostID:    c.cfg.HostID,
						Endpoints: newEps,
						CertSHA:   c.hostCertSHA,
					}); err == nil {
						log.Printf("[hubclient] local interfaces changed, re-registered %d endpoints", len(newEps))
					}
				}
			}
		}
	}()

	// 4. Control loop waiting for relay_bind or ping/pong
	for {
		if ctx.Err() != nil {
			_ = tlsConn.Close()
			return false, ctx.Err()
		}
		_ = tlsConn.SetReadDeadline(time.Now().Add(25 * time.Second))
		frame, err := fc.ReadFrame()
		if err != nil {
			_ = tlsConn.Close()
			return false, err
		}
		if frame.Channel != protocol.ChannelCTRL {
			continue
		}
		var msgEnv protocol.CtrlEnvelope
		if err := json.Unmarshal(frame.Payload, &msgEnv); err != nil {
			continue
		}
		switch msgEnv.Type {
		case "ping":
			_ = fc.WriteCTRL(protocol.PingPongMsg{Type: "pong", Ts: time.Now().UnixMilli()})
		case "relay_bind":
			var bind protocol.RelayBindMsg
			_ = json.Unmarshal(frame.Payload, &bind)
			log.Printf("[hubclient] relay_bind requested (session=%s), opening fresh relay stream", bind.SessionID)
			go c.openRelayStream(ctx, bind)
		case "punch_offer":
			var offer punchOfferMsg
			if err := json.Unmarshal(frame.Payload, &offer); err == nil && offer.PunchID != "" {
				c.handlePunchOffer(ctx, fc, offer)
			}
		}
	}
}

type punchOfferMsg struct {
	Type              string   `json:"type"`
	PunchID           string   `json:"punch_id"`
	HostID            string   `json:"host_id"`
	FromDeviceID      string   `json:"from_device_id"`
	Endpoints         []string `json:"endpoints"`
	ClientObservedTCP string   `json:"client_observed_tcp"`
	SamePublicIP      bool     `json:"same_public_ip"`
}

func (c *Client) reflectTCPPunchEndpoint(ctx context.Context, physIP4 net.IP, port4 int) string {
	if physIP4 == nil || port4 <= 0 || c.cfg.HubAddr == "" {
		return ""
	}
	reflectCtx, cancel := context.WithTimeout(ctx, 900*time.Millisecond)
	defer cancel()

	rawConn, err := netbind.DialSimultaneousTCP(reflectCtx, &net.TCPAddr{IP: physIP4, Port: port4}, c.cfg.HubAddr, 900*time.Millisecond)
	if err != nil {
		return ""
	}
	tlsCfg := security.NewPinnedClientTLSConfig(c.cfg.HubCertSHA256)
	if host, _, err := net.SplitHostPort(c.cfg.HubAddr); err == nil && host != "" && net.ParseIP(host) == nil {
		tlsCfg.ServerName = host
	}
	tlsConn := tls.Client(rawConn, tlsCfg)
	defer tlsConn.Close()
	_ = tlsConn.SetDeadline(time.Now().Add(900 * time.Millisecond))
	if err := tlsConn.HandshakeContext(reflectCtx); err != nil {
		return ""
	}

	fc := protocol.NewFrameConn(tlsConn)
	f, err := fc.ReadFrame()
	if err != nil || f.Channel != protocol.ChannelCTRL {
		return ""
	}
	var ch protocol.ChallengeMsg
	if err := json.Unmarshal(f.Payload, &ch); err != nil || ch.Type != "challenge" {
		return ""
	}

	secret := c.cfg.HubAuthSecret
	if secret == "" {
		secret = c.cfg.HostPassword
	}
	authMsg := protocol.AuthMsg{
		Type:     "auth",
		DeviceID: c.cfg.HostID,
		Role:     "host",
		HMAC:     security.ComputeAuthHMAC(ch.Nonce, []byte(secret)),
	}
	if err := fc.WriteCTRL(authMsg); err != nil {
		return ""
	}

	resp, err := fc.ReadFrame()
	if err != nil || resp.Channel != protocol.ChannelCTRL {
		return ""
	}
	var authOK struct {
		Type         string `json:"type"`
		ObservedAddr string `json:"observed_addr"`
	}
	if err := json.Unmarshal(resp.Payload, &authOK); err != nil || authOK.Type != "auth_ok" {
		return ""
	}

	obs := strings.TrimSpace(authOK.ObservedAddr)
	if obs == "" {
		if err := fc.WriteCTRL(map[string]any{"type": "punch_reflect"}); err != nil {
			return ""
		}
		rf, err := fc.ReadFrame()
		if err != nil || rf.Channel != protocol.ChannelCTRL {
			return ""
		}
		var reflectOK struct {
			Type        string `json:"type"`
			ObservedTCP string `json:"observed_tcp"`
		}
		if err := json.Unmarshal(rf.Payload, &reflectOK); err != nil || reflectOK.Type != "punch_reflect_ok" {
			return ""
		}
		obs = strings.TrimSpace(reflectOK.ObservedTCP)
	}

	h, pStr, err := net.SplitHostPort(obs)
	if err != nil {
		return ""
	}
	ip := net.ParseIP(h)
	p, err := strconv.Atoi(pStr)
	if ip == nil || netbind.IsFakeOrUnusableEndpointIP(ip) || err != nil || p <= 0 || p > 65535 {
		return ""
	}
	return net.JoinHostPort(ip.String(), strconv.Itoa(p))
}

func appendEndpointWithNATPrediction(dst []string, ep string, predictNext bool) []string {
	ep = strings.TrimSpace(ep)
	if ep == "" {
		return dst
	}
	addUnique := func(s []string, cand string) []string {
		for _, existing := range s {
			if existing == cand {
				return s
			}
		}
		return append(s, cand)
	}
	dst = addUnique(dst, ep)
	if predictNext {
		if h, pStr, err := net.SplitHostPort(ep); err == nil {
			if p, err := strconv.Atoi(pStr); err == nil && p > 0 && p < 65535 {
				dst = addUnique(dst, net.JoinHostPort(h, strconv.Itoa(p+1)))
			}
		}
	}
	return dst
}

func (c *Client) handlePunchOffer(ctx context.Context, fc *protocol.FrameConn, offer punchOfferMsg) {
	if c.serverTLS == nil || c.onPunch == nil {
		return
	}
	_, _, physIP4, physIP6 := netbind.FindPhysicalIPs()
	var port6, port4 int
	var punchEps []string
	if physIP6 != nil {
		if p, err := netbind.ReserveEphemeralTCPPort(physIP6); err == nil && p > 0 {
			port6 = p
			punchEps = append(punchEps, net.JoinHostPort(physIP6.String(), strconv.Itoa(p)))
		}
	}
	if physIP4 != nil {
		if p, err := netbind.ReserveEphemeralTCPPort(physIP4); err == nil && p > 0 {
			port4 = p
			punchEps = append(punchEps, net.JoinHostPort(physIP4.String(), strconv.Itoa(p)))
			if reflectedTCP4 := c.reflectTCPPunchEndpoint(ctx, physIP4, port4); reflectedTCP4 != "" {
				punchEps = appendEndpointWithNATPrediction(punchEps, reflectedTCP4, offer.SamePublicIP)
			}
		}
	}
	punchEps = append(punchEps, c.discoverEndpoints(ctx)...)

	if err := fc.WriteCTRL(map[string]any{
		"type":        "punch_answer",
		"punch_id":    offer.PunchID,
		"host_id":     c.cfg.HostID,
		"cert_sha256": c.hostCertSHA,
		"endpoints":   punchEps,
	}); err != nil {
		log.Printf("[hubclient] write punch_answer failed (punch=%s): %v", offer.PunchID, err)
		return
	}

	targetEps := append([]string(nil), offer.Endpoints...)
	targetEps = appendEndpointWithNATPrediction(targetEps, offer.ClientObservedTCP, offer.SamePublicIP)

	log.Printf("[hubclient] punch_offer (punch=%s) from=%s client_eps=%v -> host_punch_eps=%v",
		offer.PunchID, offer.FromDeviceID, targetEps, punchEps[:minInt(2, len(punchEps))])
	go c.executePunch(ctx, offer.PunchID, port6, port4, physIP6, physIP4, targetEps)
}

func minInt(a, b int) int {
	if a < b {
		return a
	}
	return b
}

func (c *Client) executePunch(
	ctx context.Context,
	punchID string,
	port6, port4 int,
	physIP6, physIP4 net.IP,
	clientEps []string,
) {
	punchCtx, cancel := context.WithTimeout(ctx, 3200*time.Millisecond)
	defer cancel()

	var won atomic.Bool
	var wg sync.WaitGroup

	acceptAndServe := func(raw net.Conn, via string) {
		if !won.CompareAndSwap(false, true) {
			_ = raw.Close()
			return
		}
		cancel()
		if tc, ok := raw.(*net.TCPConn); ok {
			_ = tc.SetNoDelay(true)
			_ = tc.SetWriteBuffer(128 * 1024)
		}
		tlsConn := tls.Server(raw, c.serverTLS)
		hsCtx, hsCancel := context.WithTimeout(ctx, 5*time.Second)
		err := tlsConn.HandshakeContext(hsCtx)
		hsCancel()
		if err != nil {
			_ = tlsConn.Close()
			log.Printf("[hubclient] punch TLS handshake failed (%s, punch=%s): %v", via, punchID, err)
			return
		}
		log.Printf("[hubclient] bidirectional P2P punch succeeded (%s, punch=%s, remote=%s)", via, punchID, raw.RemoteAddr().String())
		c.onPunch(tlsConn, protocol.NewFrameConn(tlsConn), raw.RemoteAddr().String())
	}

	// Keep a SO_REUSEADDR listener open on port6/port4 during the punch window so incoming SYNs
	// never trigger a TCP RST between simultaneous-open attempts.
	var listeners []net.Listener
	startPunchListener := func(ip net.IP, port int, tag string) {
		if ip == nil || port <= 0 {
			return
		}
		network := "tcp4"
		if ip.To4() == nil {
			network = "tcp6"
		}
		ln, err := netbind.ListenReuseTCP(punchCtx, network, net.JoinHostPort(ip.String(), strconv.Itoa(port)))
		if err != nil {
			return
		}
		listeners = append(listeners, ln)
		wg.Add(1)
		go func() {
			defer wg.Done()
			for !won.Load() && punchCtx.Err() == nil {
				c, err := ln.Accept()
				if err != nil {
					return
				}
				acceptAndServe(c, tag)
				return
			}
		}()
	}
	startPunchListener(physIP6, port6, "listen-v6")
	startPunchListener(physIP4, port4, "listen-v4")
	go func() {
		<-punchCtx.Done()
		for _, ln := range listeners {
			_ = ln.Close()
		}
	}()

	for _, ep := range clientEps {
		host, portStr, err := net.SplitHostPort(strings.TrimSpace(ep))
		if err != nil {
			continue
		}
		portNum, err := strconv.Atoi(portStr)
		if err != nil || portNum <= 0 || portNum > 65535 {
			continue
		}
		ip := net.ParseIP(host)
		if ip == nil || netbind.IsFakeOrUnusableEndpointIP(ip) {
			continue
		}
		isV6 := ip.To4() == nil
		target := net.JoinHostPort(ip.String(), portStr)

		if isV6 && physIP6 != nil && port6 > 0 {
			wg.Add(1)
			go func(dst string) {
				defer wg.Done()
				laddr := &net.TCPAddr{IP: physIP6, Port: port6}
				for i := 0; i < 3 && !won.Load() && punchCtx.Err() == nil; i++ {
					conn, err := netbind.DialSimultaneousTCP(punchCtx, laddr, dst, 1200*time.Millisecond)
					if err == nil {
						acceptAndServe(conn, "sim-v6")
						return
					}
				}
			}(target)

			// Also try reverse-connect from ephemeral port 0 in case client opened a passive ServerSocket
			wg.Add(1)
			go func(dst string) {
				defer wg.Done()
				laddr := &net.TCPAddr{IP: physIP6, Port: 0}
				conn, err := netbind.DialSimultaneousTCP(punchCtx, laddr, dst, 1500*time.Millisecond)
				if err == nil {
					acceptAndServe(conn, "rev-v6")
				}
			}(target)
		} else if !isV6 && physIP4 != nil {
			if port4 > 0 {
				wg.Add(1)
				go func(dst string) {
					defer wg.Done()
					laddr := &net.TCPAddr{IP: physIP4, Port: port4}
					for i := 0; i < 3 && !won.Load() && punchCtx.Err() == nil; i++ {
						conn, err := netbind.DialSimultaneousTCP(punchCtx, laddr, dst, 1000*time.Millisecond)
						if err == nil {
							acceptAndServe(conn, "sim-v4")
							return
						}
					}
				}(target)
			}

			wg.Add(1)
			go func(dst string) {
				defer wg.Done()
				laddr := &net.TCPAddr{IP: nil, Port: 0}
				conn, err := netbind.DialSimultaneousTCP(punchCtx, laddr, dst, 1200*time.Millisecond)
				if err == nil {
					acceptAndServe(conn, "rev-v4")
				}
			}(target)
		}
	}
	wg.Wait()
}

func (c *Client) discoverEndpoints(ctx context.Context) []string {
	seen := make(map[string]struct{})
	var eps []string
	add := func(ep string) {
		if ep == "" {
			return
		}
		if _, ok := seen[ep]; !ok {
			seen[ep] = struct{}{}
			eps = append(eps, ep)
		}
	}

	// Query UDP 21116 endpoint reflection from xb-hub
	if pub := c.reflectUDPEndpoint(ctx); pub != "" {
		if h, _, err := net.SplitHostPort(pub); err == nil {
			if ip := net.ParseIP(h); ip == nil || !netbind.IsFakeOrUnusableEndpointIP(ip) {
				add(pub)
			}
		}
	}

	// Include UPnP IGD mapped external endpoint if available
	if upnpEP := upnp.MappedEndpoint(); upnpEP != "" {
		if h, _, err := net.SplitHostPort(upnpEP); err == nil {
			if ip := net.ParseIP(h); ip == nil || !netbind.IsFakeOrUnusableEndpointIP(ip) {
				add(upnpEP)
			}
		}
	}

	// Enumerate local IPv6 and IPv4 (LAN / Radmin VPN) interfaces, filtering out proxy TUNs & fake IPs
	for _, ip := range collectLocalNonTunIPs() {
		if ip4 := ip.To4(); ip4 != nil {
			add(net.JoinHostPort(ip4.String(), strconv.Itoa(c.listenPort)))
		} else if ip.To16() != nil {
			add(net.JoinHostPort(ip.String(), strconv.Itoa(c.listenPort)))
		}
	}
	return eps
}

func collectLocalNonTunIPs() []net.IP {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	var out []net.IP
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		var ips []net.IP
		for _, addr := range addrs {
			if ipNet, ok := addr.(*net.IPNet); ok {
				ips = append(ips, ipNet.IP)
			}
		}
		if netbind.IsProxyTunInterface(iface.Name, ips) {
			continue
		}
		for _, ip := range ips {
			if netbind.IsFakeOrUnusableEndpointIP(ip) {
				continue
			}
			out = append(out, ip)
		}
	}
	return out
}

func localInterfaceIPsSignature() string {
	ips := collectLocalNonTunIPs()
	strs := make([]string, 0, len(ips))
	for _, ip := range ips {
		strs = append(strs, ip.String())
	}
	sort.Strings(strs)
	return strings.Join(strs, ",")
}

type udpReflectReq struct {
	Type   string `json:"type"`
	HostID string `json:"host_id"`
	Port   int    `json:"port"`
}

type udpReflectResp struct {
	Type     string `json:"type"`
	Endpoint string `json:"endpoint"`
	IP       string `json:"ip"`
	Port     int    `json:"port"`
}

func (c *Client) reflectUDPEndpoint(ctx context.Context) string {
	conn, err := netbind.DialUDP(ctx, c.cfg.HubAddr, 2*time.Second)
	if err != nil {
		return ""
	}
	defer conn.Close()

	_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
	reqBytes, _ := json.Marshal(udpReflectReq{
		Type:   "udp_reflect",
		HostID: c.cfg.HostID,
		Port:   c.listenPort,
	})
	if _, err := conn.Write(reqBytes); err != nil {
		return ""
	}

	buf := make([]byte, 1024)
	n, err := conn.Read(buf)
	if err != nil {
		return ""
	}
	var resp udpReflectResp
	if err := json.Unmarshal(buf[:n], &resp); err == nil {
		if resp.Endpoint != "" {
			return resp.Endpoint
		}
		if resp.IP != "" && resp.Port > 0 {
			return net.JoinHostPort(resp.IP, strconv.Itoa(resp.Port))
		}
	}
	// Fallback if hub echoed plain "ip:port" text
	txt := strings.TrimSpace(string(buf[:n]))
	if _, _, err := net.SplitHostPort(txt); err == nil {
		return txt
	}
	return ""
}
