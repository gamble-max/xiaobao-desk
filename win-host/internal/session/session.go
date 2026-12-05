package session

import (
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"sync"
	"time"

	"github.com/xiaobaodesk/win-host/internal/config"
	"github.com/xiaobaodesk/win-host/internal/displayguard"
	"github.com/xiaobaodesk/win-host/internal/filetransfer"
	"github.com/xiaobaodesk/win-host/internal/ipc"
	"github.com/xiaobaodesk/win-host/internal/protocol"
	"github.com/xiaobaodesk/win-host/internal/security"
	"github.com/xiaobaodesk/win-host/internal/term"
)

type cfgPolicy struct {
	cfg *config.Config
}

func (p cfgPolicy) CandidateAuthSecrets() [][]byte { return p.cfg.CandidateAuthSecrets() }
func (p cfgPolicy) GetTOTPSecret() string          { return p.cfg.TOTPSecret }
func (p cfgPolicy) IsTOTPRequired() bool           { return p.cfg.RequireTOTP }
func (p cfgPolicy) GetAllowedDeviceIDs() []string  { return p.cfg.AllowedDeviceIDs }
func (p cfgPolicy) IsStrictAllowlist() bool        { return p.cfg.StrictAllowlist }

// UDPSessionRegistrar registers and unregisters authenticated UDP input fast-path sessions.
type UDPSessionRegistrar interface {
	RegisterUDPSession(sid uint64, key []byte, onInput func([]byte))
	UnregisterUDPSession(sid uint64)
}

// HandleConnection authenticates a remote client (direct P2P or hub relay)
// and serves CTRL, INPUT, TERM (ConPTY), FILE, and media IPC bridging.
func HandleConnection(conn net.Conn, fc *protocol.FrameConn, cfg *config.Config, sup *ipc.Supervisor, udpReg UDPSessionRegistrar, source string) {
	defer fc.Close()

	sessionID, deviceID, mode, err := security.AuthenticateClientWithMode(conn, fc, cfgPolicy{cfg: cfg})
	if err != nil {
		log.Printf("[session] auth failed (%s): %v", source, err)
		return
	}
	terminalOnly := (mode == "terminal")
	if mode != "" {
		log.Printf("[session] authenticated (%s, mode=%s) device=%s session=%s", source, mode, deviceID, sessionID)
	} else {
		log.Printf("[session] authenticated (%s) device=%s session=%s", source, deviceID, sessionID)
	}

	if udpReg != nil && !terminalOnly {
		var sidBuf [8]byte
		key := make([]byte, 32)
		if _, err := rand.Read(sidBuf[:]); err == nil {
			if _, err := rand.Read(key); err == nil {
				sid := binary.BigEndian.Uint64(sidBuf[:])
				udpReg.RegisterUDPSession(sid, key, func(pkt []byte) {
					if sup != nil {
						_ = sup.SendToMedia(protocol.ChannelINPUT, pkt)
					}
				})
				defer udpReg.UnregisterUDPSession(sid)
				udpPort := 21118
				if lp, ok := udpReg.(interface{ ListenPort() int }); ok && lp.ListenPort() > 0 {
					udpPort = lp.ListenPort()
				}
				_ = fc.WriteCTRL(map[string]any{
					"type": "udp_ready",
					"port": udpPort,
					"sid":  fmt.Sprintf("%016x", sid),
					"key":  hex.EncodeToString(key),
				})
			}
		}
	}

	var lease uint64
	sessionAutoLock := cfg.AutoLockOnDisconnect
	if sup != nil {
		if !terminalOnly {
			lease = sup.AcquireSession()
			sup.SetClientSink(fc)
			_ = sup.SendCTRL(map[string]any{"type": "view_only", "enable": false})
			_ = sup.SendCTRL(map[string]any{"type": "preserve_cursor", "enable": false})
			_ = sup.SendCTRL(map[string]any{"type": "idr"})
		}
		defer func() {
			if lease == 0 || !sup.ReleaseSession(lease) {
				return
			}
			_ = sup.SendCTRL(map[string]any{"type": "view_only", "enable": false})
			_ = sup.SendCTRL(map[string]any{"type": "preserve_cursor", "enable": false})
			_ = sup.SendCTRL(map[string]any{"type": "client_cursor", "enable": false})
			_ = sup.SendCTRL(map[string]any{"type": "stream_enable", "enable": true})
			_ = sup.SendCTRL(map[string]any{"type": "mute_host", "enable": false})
			if sessionAutoLock {
				_ = sup.SendCTRL(map[string]any{"type": "desktop_action", "cmd": "lock"})
			}
			go func() {
				time.Sleep(400 * time.Millisecond)
				if sup.ActiveSessionCount() == 0 {
					_ = sup.SendCTRL(map[string]any{"type": "display_config", "action": "restore"})
					displayguard.EnsureNoVirtualDisplayAttached()
				}
			}()
		}()
	} else if !terminalOnly {
		defer func() {
			go func() {
				time.Sleep(400 * time.Millisecond)
				displayguard.EnsureNoVirtualDisplayAttached()
			}()
		}()
	}

	ft := filetransfer.NewHandler(cfg.FileRootDir)
	defer ft.Close()

	var termMu sync.Mutex
	var pty *term.ConPTY
	defer func() {
		termMu.Lock()
		if pty != nil {
			_ = pty.Close()
			pty = nil
		}
		termMu.Unlock()
	}()

	for {
		if conn != nil {
			_ = conn.SetReadDeadline(time.Now().Add(30 * time.Second))
		}
		frame, err := fc.ReadFrame()
		if err != nil {
			log.Printf("[session] closed (%s, session=%s): %v", source, sessionID, err)
			return
		}

		switch frame.Channel {
		case protocol.ChannelCTRL:
			var env protocol.CtrlEnvelope
			if err := json.Unmarshal(frame.Payload, &env); err != nil {
				continue
			}
			switch env.Type {
			case "ping":
				var pingMsg protocol.PingPongMsg
				_ = json.Unmarshal(frame.Payload, &pingMsg)
				if err := fc.WriteCTRL(protocol.PingPongMsg{Type: "pong", Ts: pingMsg.Ts}); err != nil {
					log.Printf("[session] pong write failed (%s, session=%s): %v", source, sessionID, err)
				}
			case "auto_lock":
				var al struct {
					Enable bool `json:"enable"`
				}
				if json.Unmarshal(frame.Payload, &al) == nil {
					sessionAutoLock = al.Enable
				}
			case "stream_enable":
				if sup != nil {
					var se struct {
						Enable bool `json:"enable"`
					}
					if json.Unmarshal(frame.Payload, &se) == nil && !se.Enable {
						_ = sup.SendToMedia(protocol.ChannelCTRL, frame.Payload)
						if lease != 0 {
							sup.ReleaseSession(lease)
							lease = 0
						}
					} else {
						lease = sup.EnsureClientSink(fc, lease)
						_ = sup.SendToMedia(protocol.ChannelCTRL, frame.Payload)
					}
				}
			case "set_encoder", "set_superscreen", "mute_host", "view_only", "preserve_cursor", "client_cursor", "desktop_action", "display_config", "host_action", "unlock_host", "clipboard", "privacy_screen", "request_keyframe", "idr":
				if sup != nil {
					if env.Type == "set_encoder" || env.Type == "request_keyframe" || env.Type == "idr" {
						lease = sup.EnsureClientSink(fc, lease)
					}
					_ = sup.SendToMedia(protocol.ChannelCTRL, frame.Payload)
				}
			}

		case protocol.ChannelINPUT:
			if sup != nil {
				_ = sup.SendToMedia(protocol.ChannelINPUT, frame.Payload)
			}

		case protocol.ChannelTERM:
			if len(frame.Payload) < 1 {
				continue
			}
			subcmd := frame.Payload[0]
			body := frame.Payload[1:]
			if !cfg.EnableTerminal {
				if subcmd == protocol.TermOpen || subcmd == protocol.TermStdin {
					_ = fc.WriteSubcmdBytes(protocol.ChannelTERM, protocol.TermStdout, []byte("\r\n[Terminal disabled by host configuration]\r\n"))
				}
				continue
			}
			switch subcmd {
			case protocol.TermOpen:
				var sz protocol.TermSizeMsg
				_ = json.Unmarshal(body, &sz)
				termMu.Lock()
				if pty != nil {
					_ = pty.Close()
					pty = nil
				}
				newPTY, err := term.StartPowerShell(sz.Cols, sz.Rows, fc)
				if err != nil {
					log.Printf("[term] ConPTY start failed (%s): %v", sessionID, err)
					_ = fc.WriteSubcmdBytes(protocol.ChannelTERM, protocol.TermStdout, []byte("\r\n[ConPTY error: "+err.Error()+"]\r\n"))
				} else {
					pty = newPTY
					log.Printf("[term] ConPTY started (%dx%d, session=%s)", sz.Cols, sz.Rows, sessionID)
				}
				termMu.Unlock()

			case protocol.TermStdin:
				termMu.Lock()
				cur := pty
				if cur == nil {
					newPTY, err := term.StartPowerShell(120, 36, fc)
					if err != nil {
						log.Printf("[term] ConPTY auto-start on stdin failed (%s): %v", sessionID, err)
					} else {
						pty = newPTY
						cur = newPTY
						log.Printf("[term] ConPTY auto-started on stdin (120x36, session=%s)", sessionID)
					}
				}
				termMu.Unlock()
				if cur != nil {
					if err := cur.WriteStdin(body); err != nil {
						log.Printf("[term] WriteStdin failed (%s): %v", sessionID, err)
					}
				}

			case protocol.TermResize:
				var sz protocol.TermSizeMsg
				if json.Unmarshal(body, &sz) == nil {
					termMu.Lock()
					cur := pty
					termMu.Unlock()
					if cur != nil {
						_ = cur.Resize(sz.Cols, sz.Rows)
					}
				}

			case protocol.TermClose:
				termMu.Lock()
				if pty != nil {
					_ = pty.Close()
					pty = nil
				}
				termMu.Unlock()
			}

		case protocol.ChannelFILE:
			ft.HandleFrame(fc, frame.Payload)
		}
	}
}
