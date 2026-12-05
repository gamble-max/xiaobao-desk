package session

import (
	"encoding/json"
	"net"
	"strings"
	"testing"

	"github.com/xiaobaodesk/win-host/internal/config"
	"github.com/xiaobaodesk/win-host/internal/protocol"
	"github.com/xiaobaodesk/win-host/internal/security"
)

func TestEnableTerminalFalseBlocksConPTY(t *testing.T) {
	srvConn, cliConn := net.Pipe()
	defer srvConn.Close()
	defer cliConn.Close()

	srvFC := protocol.NewFrameConn(srvConn)
	cliFC := protocol.NewFrameConn(cliConn)

	cfg := &config.Config{
		HostPassword:   "TestStrongPassword!123",
		EnableTerminal: false,
		FileRootDir:    t.TempDir(),
	}

	done := make(chan struct{})
	go func() {
		defer close(done)
		HandleConnection(srvConn, srvFC, cfg, nil, nil, "test")
	}()

	// Complete challenge-response authentication as client.
	chFrame, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read challenge: %v", err)
	}
	var ch protocol.ChallengeMsg
	if err := json.Unmarshal(chFrame.Payload, &ch); err != nil {
		t.Fatalf("unmarshal challenge: %v", err)
	}

	hmacHex := security.ComputeAuthHMAC(ch.Nonce, []byte(cfg.HostPassword))
	if err := cliFC.WriteCTRL(protocol.AuthMsg{
		Type:     "auth",
		DeviceID: "test-device",
		Role:     "client",
		HMAC:     hmacHex,
	}); err != nil {
		t.Fatalf("write auth: %v", err)
	}

	authResp, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read auth_ok: %v", err)
	}
	var env protocol.CtrlEnvelope
	if err := json.Unmarshal(authResp.Payload, &env); err != nil || env.Type != "auth_ok" {
		t.Fatalf("expected auth_ok, got %s", string(authResp.Payload))
	}

	// Send TermOpen when EnableTerminal == false.
	if err := cliFC.WriteSubcmdJSON(protocol.ChannelTERM, protocol.TermOpen, protocol.TermSizeMsg{Cols: 80, Rows: 24}); err != nil {
		t.Fatalf("write TermOpen: %v", err)
	}
	termResp, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read TermOpen response: %v", err)
	}
	if termResp.Channel != protocol.ChannelTERM || len(termResp.Payload) < 2 || termResp.Payload[0] != protocol.TermStdout {
		t.Fatalf("expected ChannelTERM TermStdout error message, got ch=0x%02x", termResp.Channel)
	}
	if !strings.Contains(string(termResp.Payload[1:]), "disabled") {
		t.Fatalf("expected explicit disabled message, got %q", string(termResp.Payload[1:]))
	}

	// Send TermStdin when EnableTerminal == false.
	if err := cliFC.WriteSubcmdBytes(protocol.ChannelTERM, protocol.TermStdin, []byte("whoami\r\n")); err != nil {
		t.Fatalf("write TermStdin: %v", err)
	}
	stdinResp, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read TermStdin response: %v", err)
	}
	if stdinResp.Channel != protocol.ChannelTERM || len(stdinResp.Payload) < 2 || stdinResp.Payload[0] != protocol.TermStdout {
		t.Fatalf("expected ChannelTERM TermStdout disabled message, got ch=0x%02x", stdinResp.Channel)
	}
	if !strings.Contains(string(stdinResp.Payload[1:]), "disabled") {
		t.Fatalf("expected explicit disabled message for TermStdin, got %q", string(stdinResp.Payload[1:]))
	}

	_ = cliFC.Close()
	<-done
}

func TestPingEchoesExactTimestamp(t *testing.T) {
	srvConn, cliConn := net.Pipe()
	defer srvConn.Close()
	defer cliConn.Close()

	srvFC := protocol.NewFrameConn(srvConn)
	cliFC := protocol.NewFrameConn(cliConn)

	cfg := &config.Config{
		HostPassword:   "TestStrongPassword!123",
		EnableTerminal: false,
		FileRootDir:    t.TempDir(),
	}

	done := make(chan struct{})
	go func() {
		defer close(done)
		HandleConnection(srvConn, srvFC, cfg, nil, nil, "test-ping")
	}()

	chFrame, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read challenge: %v", err)
	}
	var ch protocol.ChallengeMsg
	_ = json.Unmarshal(chFrame.Payload, &ch)

	hmacHex := security.ComputeAuthHMAC(ch.Nonce, []byte(cfg.HostPassword))
	_ = cliFC.WriteCTRL(protocol.AuthMsg{
		Type:     "auth",
		DeviceID: "test-device",
		Role:     "client",
		HMAC:     hmacHex,
	})
	if _, err := cliFC.ReadFrame(); err != nil {
		t.Fatalf("read auth_ok: %v", err)
	}

	const wantTs int64 = 1732500123456
	if err := cliFC.WriteCTRL(protocol.PingPongMsg{Type: "ping", Ts: wantTs}); err != nil {
		t.Fatalf("write ping: %v", err)
	}
	pongFrame, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read pong: %v", err)
	}
	var pong protocol.PingPongMsg
	if err := json.Unmarshal(pongFrame.Payload, &pong); err != nil {
		t.Fatalf("unmarshal pong: %v", err)
	}
	if pong.Type != "pong" || pong.Ts != wantTs {
		t.Fatalf("expected pong with ts=%d, got type=%q ts=%d", wantTs, pong.Type, pong.Ts)
	}

	_ = cliFC.Close()
	<-done
}

type mockUDPRegistrar struct {
	registeredSID   uint64
	registeredKey   []byte
	unregisteredSID uint64
	calledReg       bool
	calledUnreg     bool
}

func (m *mockUDPRegistrar) RegisterUDPSession(sid uint64, key []byte, _ func([]byte)) {
	m.calledReg = true
	m.registeredSID = sid
	m.registeredKey = append([]byte(nil), key...)
}

func (m *mockUDPRegistrar) UnregisterUDPSession(sid uint64) {
	m.calledUnreg = true
	m.unregisteredSID = sid
}

func TestUDPReadySentOnAuth(t *testing.T) {
	srvConn, cliConn := net.Pipe()
	defer srvConn.Close()
	defer cliConn.Close()

	srvFC := protocol.NewFrameConn(srvConn)
	cliFC := protocol.NewFrameConn(cliConn)

	cfg := &config.Config{
		HostPassword:   "TestStrongPassword!123",
		EnableTerminal: false,
		FileRootDir:    t.TempDir(),
	}

	reg := &mockUDPRegistrar{}
	done := make(chan struct{})
	go func() {
		defer close(done)
		HandleConnection(srvConn, srvFC, cfg, nil, reg, "test-udp")
	}()

	chFrame, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read challenge: %v", err)
	}
	var ch protocol.ChallengeMsg
	_ = json.Unmarshal(chFrame.Payload, &ch)

	hmacHex := security.ComputeAuthHMAC(ch.Nonce, []byte(cfg.HostPassword))
	_ = cliFC.WriteCTRL(protocol.AuthMsg{
		Type:     "auth",
		DeviceID: "test-device",
		Role:     "client",
		HMAC:     hmacHex,
	})
	if _, err := cliFC.ReadFrame(); err != nil {
		t.Fatalf("read auth_ok: %v", err)
	}

	udpFrame, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read udp_ready: %v", err)
	}
	var msg struct {
		Type string `json:"type"`
		Port int    `json:"port"`
		SID  string `json:"sid"`
		Key  string `json:"key"`
	}
	if err := json.Unmarshal(udpFrame.Payload, &msg); err != nil {
		t.Fatalf("unmarshal udp_ready: %v", err)
	}
	if msg.Type != "udp_ready" || msg.Port != 21118 || len(msg.SID) != 16 || len(msg.Key) != 64 {
		t.Fatalf("unexpected udp_ready payload: %+v", msg)
	}
	if !reg.calledReg || len(reg.registeredKey) != 32 {
		t.Fatalf("expected RegisterUDPSession to be called with 32-byte key")
	}

	_ = cliFC.Close()
	<-done
	if !reg.calledUnreg || reg.unregisteredSID != reg.registeredSID {
		t.Fatalf("expected UnregisterUDPSession(%d), got called=%v sid=%d", reg.registeredSID, reg.calledUnreg, reg.unregisteredSID)
	}
}

func TestTerminalOnlySessionWithoutMedia(t *testing.T) {
	srvConn, cliConn := net.Pipe()
	defer srvConn.Close()
	defer cliConn.Close()

	srvFC := protocol.NewFrameConn(srvConn)
	cliFC := protocol.NewFrameConn(cliConn)

	cfg := &config.Config{
		HostPassword:   "TestStrongPassword!123",
		EnableTerminal: false,
		FileRootDir:    t.TempDir(),
	}

	reg := &mockUDPRegistrar{}
	done := make(chan struct{})
	go func() {
		defer close(done)
		HandleConnection(srvConn, srvFC, cfg, nil, reg, "test-term-only")
	}()

	chFrame, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read challenge: %v", err)
	}
	var ch protocol.ChallengeMsg
	_ = json.Unmarshal(chFrame.Payload, &ch)

	hmacHex := security.ComputeAuthHMAC(ch.Nonce, []byte(cfg.HostPassword))
	if err := cliFC.WriteCTRL(protocol.AuthMsg{
		Type:     "auth",
		DeviceID: "test-device",
		Role:     "client",
		Mode:     "terminal",
		HMAC:     hmacHex,
	}); err != nil {
		t.Fatalf("write auth: %v", err)
	}
	authResp, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read auth_ok: %v", err)
	}
	var env protocol.CtrlEnvelope
	if err := json.Unmarshal(authResp.Payload, &env); err != nil || env.Type != "auth_ok" {
		t.Fatalf("expected auth_ok, got %s", string(authResp.Payload))
	}

	if reg.calledReg {
		t.Fatalf("expected terminal-only session to skip UDP fast-path registration")
	}

	const wantTs int64 = 1732500999999
	if err := cliFC.WriteCTRL(protocol.PingPongMsg{Type: "ping", Ts: wantTs}); err != nil {
		t.Fatalf("write ping: %v", err)
	}
	pongFrame, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read pong (no udp_ready should precede it): %v", err)
	}
	var pong protocol.PingPongMsg
	if err := json.Unmarshal(pongFrame.Payload, &pong); err != nil || pong.Type != "pong" || pong.Ts != wantTs {
		t.Fatalf("expected pong ts=%d, got %s", wantTs, string(pongFrame.Payload))
	}

	if err := cliFC.WriteSubcmdJSON(protocol.ChannelTERM, protocol.TermOpen, protocol.TermSizeMsg{Cols: 80, Rows: 24}); err != nil {
		t.Fatalf("write TermOpen: %v", err)
	}
	termResp, err := cliFC.ReadFrame()
	if err != nil {
		t.Fatalf("read TermOpen response: %v", err)
	}
	if termResp.Channel != protocol.ChannelTERM || len(termResp.Payload) < 2 || termResp.Payload[0] != protocol.TermStdout {
		t.Fatalf("expected ChannelTERM stdout response, got ch=0x%02x", termResp.Channel)
	}

	_ = cliFC.Close()
	<-done
}
