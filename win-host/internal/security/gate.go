package security

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"sync"
	"time"

	"github.com/xiaobaodesk/win-host/internal/protocol"
)

const (
	hostMaxAuthFailures   = 5
	hostAuthFailWindow    = 5 * time.Minute
	hostAuthBlockDuration = 5 * time.Minute
)

type hostAuthFailRecord struct {
	failures     int
	firstFailure time.Time
	blockedUntil time.Time
}

type authRateLimiter struct {
	mu      sync.Mutex
	records map[string]*hostAuthFailRecord
}

func newAuthRateLimiter() *authRateLimiter {
	return &authRateLimiter{
		records: make(map[string]*hostAuthFailRecord),
	}
}

func isSkippableRateLimitIP(ip string) bool {
	if ip == "" {
		return true
	}
	parsed := net.ParseIP(ip)
	return parsed != nil && parsed.IsLoopback()
}

func (l *authRateLimiter) isBlocked(ip string, now time.Time) bool {
	if isSkippableRateLimitIP(ip) {
		return false
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	rec, ok := l.records[ip]
	if !ok {
		return false
	}
	if !rec.blockedUntil.IsZero() && now.Before(rec.blockedUntil) {
		return true
	}
	if !rec.blockedUntil.IsZero() && !now.Before(rec.blockedUntil) {
		delete(l.records, ip)
	}
	return false
}

func (l *authRateLimiter) recordFailure(ip string, now time.Time) bool {
	if isSkippableRateLimitIP(ip) {
		return false
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	rec, ok := l.records[ip]
	if !ok {
		rec = &hostAuthFailRecord{firstFailure: now}
		l.records[ip] = rec
	} else if !rec.blockedUntil.IsZero() && now.Before(rec.blockedUntil) {
		return true
	} else if now.Sub(rec.firstFailure) > hostAuthFailWindow {
		rec.failures = 0
		rec.firstFailure = now
		rec.blockedUntil = time.Time{}
	}
	rec.failures++
	if rec.failures >= hostMaxAuthFailures {
		rec.blockedUntil = now.Add(hostAuthBlockDuration)
		return true
	}
	return false
}

func (l *authRateLimiter) reset(ip string) {
	if isSkippableRateLimitIP(ip) {
		return
	}
	l.mu.Lock()
	delete(l.records, ip)
	l.mu.Unlock()
}

var hostAuthLimiter = newAuthRateLimiter()

func extractConnRemoteIP(conn net.Conn) string {
	if conn == nil || conn.RemoteAddr() == nil {
		return ""
	}
	raw := conn.RemoteAddr().String()
	host, _, err := net.SplitHostPort(raw)
	if err != nil {
		return raw
	}
	return host
}

// AuthPolicy defines the host security gate policy.
type AuthPolicy interface {
	CandidateAuthSecrets() [][]byte
	GetTOTPSecret() string
	IsTOTPRequired() bool
	GetAllowedDeviceIDs() []string
	IsStrictAllowlist() bool
}

// StaticPolicy is a simple AuthPolicy implementation for tests and config.
type StaticPolicy struct {
	Secrets          [][]byte
	TOTPSecret       string
	RequireTOTP      bool
	AllowedDeviceIDs []string
	StrictAllowlist  bool
}

func (p StaticPolicy) CandidateAuthSecrets() [][]byte { return p.Secrets }
func (p StaticPolicy) GetTOTPSecret() string          { return p.TOTPSecret }
func (p StaticPolicy) IsTOTPRequired() bool           { return p.RequireTOTP }
func (p StaticPolicy) GetAllowedDeviceIDs() []string  { return p.AllowedDeviceIDs }
func (p StaticPolicy) IsStrictAllowlist() bool        { return p.StrictAllowlist }

// AuthenticateClient runs the PROTOCOL.md Section 3 challenge-response + TOTP + allowlist gate.
func AuthenticateClient(conn net.Conn, fc *protocol.FrameConn, policy AuthPolicy) (sessionID, deviceID string, err error) {
	sessionID, deviceID, _, err = AuthenticateClientWithMode(conn, fc, policy)
	return sessionID, deviceID, err
}

// AuthenticateClientWithMode runs the challenge-response + TOTP + allowlist gate and returns the client mode (e.g. "terminal").
func AuthenticateClientWithMode(conn net.Conn, fc *protocol.FrameConn, policy AuthPolicy) (sessionID, deviceID, mode string, err error) {
	remoteIP := extractConnRemoteIP(conn)
	if hostAuthLimiter.isBlocked(remoteIP, time.Now()) {
		_ = fc.WriteCTRL(protocol.AuthErrMsg{Type: "auth_err", Reason: "too many failed attempts, retry later"})
		return "", "", "", errors.New("auth: rate limited")
	}

	if conn != nil {
		_ = conn.SetDeadline(time.Now().Add(15 * time.Second))
		defer func() { _ = conn.SetDeadline(time.Time{}) }()
	}

	nonce, err := RandomHex(32)
	if err != nil {
		return "", "", "", err
	}
	totpReq := policy.IsTOTPRequired() && policy.GetTOTPSecret() != ""
	if err := fc.WriteCTRL(protocol.ChallengeMsg{
		Type:         "challenge",
		Nonce:        nonce,
		TOTPRequired: totpReq,
	}); err != nil {
		return "", "", "", err
	}

	var auth protocol.AuthMsg
	for {
		frame, err := fc.ReadFrame()
		if err != nil {
			return "", "", "", err
		}
		if frame.Channel != protocol.ChannelCTRL {
			_ = fc.WriteCTRL(protocol.AuthErrMsg{Type: "auth_err", Reason: "expected CTRL channel"})
			return "", "", "", errors.New("auth: expected CTRL channel")
		}
		var env protocol.CtrlEnvelope
		if err := json.Unmarshal(frame.Payload, &env); err == nil && env.Type == "hello" {
			continue
		}
		if err := json.Unmarshal(frame.Payload, &auth); err != nil || auth.Type != "auth" {
			hostAuthLimiter.recordFailure(remoteIP, time.Now())
			_ = fc.WriteCTRL(protocol.AuthErrMsg{Type: "auth_err", Reason: "invalid auth message"})
			return "", "", "", errors.New("auth: invalid auth message")
		}
		break
	}

	if !IsDeviceAllowed(auth.DeviceID, policy.GetAllowedDeviceIDs(), policy.IsStrictAllowlist()) {
		hostAuthLimiter.recordFailure(remoteIP, time.Now())
		_ = fc.WriteCTRL(protocol.AuthErrMsg{Type: "auth_err", Reason: "device_id not allowed"})
		return "", "", "", fmt.Errorf("auth: device_id %q not allowed", auth.DeviceID)
	}

	if !VerifyAuthHMAC(nonce, auth.HMAC, policy.CandidateAuthSecrets()...) {
		hostAuthLimiter.recordFailure(remoteIP, time.Now())
		_ = fc.WriteCTRL(protocol.AuthErrMsg{Type: "auth_err", Reason: "invalid credentials"})
		return "", "", "", errors.New("auth: invalid HMAC")
	}

	if totpReq {
		if !VerifyTOTP(policy.GetTOTPSecret(), auth.TOTP, time.Now(), 1) {
			hostAuthLimiter.recordFailure(remoteIP, time.Now())
			_ = fc.WriteCTRL(protocol.AuthErrMsg{Type: "auth_err", Reason: "invalid totp"})
			return "", "", "", errors.New("auth: invalid TOTP")
		}
	}

	hostAuthLimiter.reset(remoteIP)
	sessionID, err = RandomUUIDv4()
	if err != nil {
		return "", "", "", err
	}
	if err := fc.WriteCTRL(protocol.AuthOKMsg{
		Type:      "auth_ok",
		SessionID: sessionID,
	}); err != nil {
		return "", "", "", err
	}
	return sessionID, auth.DeviceID, auth.Mode, nil
}
