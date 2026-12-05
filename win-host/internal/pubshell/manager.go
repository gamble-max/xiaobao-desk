//go:build windows

package pubshell

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"log"
	"math"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"github.com/xiaobaodesk/win-host/internal/config"
	"github.com/xiaobaodesk/win-host/internal/term"
)

var DefaultBrokers = []string{
	"broker.emqx.io:8883",
	"broker.hivemq.com:8883",
}

type wireEnvelope struct {
	Op   string `json:"op"`
	SID  string `json:"sid,omitempty"`
	Cols uint16 `json:"cols,omitempty"`
	Rows uint16 `json:"rows,omitempty"`
	Data string `json:"d,omitempty"`
	Host string `json:"host,omitempty"`
	Msg  string `json:"msg,omitempty"`
	TS   int64  `json:"ts,omitempty"`
	T    int64  `json:"t,omitempty"`
	Seq  int64  `json:"seq,omitempty"`
}

type Manager struct {
	cfg            *config.Config
	hostCertSHA256 string
	brokers        []string
	topicID        string
	encKey         []byte
	c2hTopic       string
	h2cTopic       string
	hostname       string

	mu            sync.Mutex
	activeSID     string
	activePTY     *term.ConPTY
	activePubFn   func(env wireEnvelope)
	lastClientSeq int64
	lastActivity  time.Time
	outSeq        atomic.Int64
	stdoutCh      chan []byte
	stdoutStop    chan struct{}
}

func NewManager(cfg *config.Config, hostCertSHA256 string) *Manager {
	if cfg == nil {
		return nil
	}
	hn, _ := os.Hostname()
	if hn == "" {
		hn = "Windows PC"
	}
	brokers := make([]string, len(DefaultBrokers))
	copy(brokers, DefaultBrokers)
	return &Manager{
		cfg:            cfg,
		hostCertSHA256: hostCertSHA256,
		brokers:        brokers,
		hostname:       hn,
	}
}

func (m *Manager) Run(ctx context.Context) {
	if m == nil || m.cfg == nil {
		return
	}
	if !m.cfg.EnableTerminal || m.cfg.HostPassword == "" {
		log.Printf("[pubshell] disabled (enable_terminal=%v)", m.cfg.EnableTerminal)
		return
	}
	m.topicID, m.encKey = DeriveChannel(m.hostCertSHA256, m.cfg.HostPassword)
	m.c2hTopic, m.h2cTopic = Topics(m.topicID)

	prefix := m.topicID
	if len(prefix) > 8 {
		prefix = prefix[:8]
	}
	log.Printf("[pubshell] standby enabled (topic_prefix=%s..., brokers=%v)", prefix, m.brokers)

	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		m.idleWatchdog(ctx)
	}()

	for _, broker := range m.brokers {
		b := broker
		wg.Add(1)
		go func() {
			defer wg.Done()
			m.runBrokerWorker(ctx, b)
		}()
	}

	<-ctx.Done()
	m.closeActiveSession("")
	wg.Wait()
}

func (m *Manager) idleWatchdog(ctx context.Context) {
	ticker := time.NewTicker(60 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			m.mu.Lock()
			expired := m.activePTY != nil && time.Since(m.lastActivity) > 15*time.Minute
			sid := m.activeSID
			m.mu.Unlock()
			if expired {
				log.Printf("[pubshell] closing idle shell session sid=%s", sid)
				m.closeActiveSession("idle timeout")
			}
		}
	}
}

func (m *Manager) runBrokerWorker(ctx context.Context, broker string) {
	backoff := 3 * time.Second
	for {
		if ctx.Err() != nil {
			return
		}
		start := time.Now()
		err := m.serveBrokerOnce(ctx, broker)
		if ctx.Err() != nil {
			return
		}
		if time.Since(start) > 30*time.Second {
			backoff = 3 * time.Second
		}
		if err != nil {
			log.Printf("[pubshell] broker=%s disconnected: %v (retry in %v)", broker, err, backoff)
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(backoff):
		}
		backoff *= 2
		if backoff > 30*time.Second {
			backoff = 30 * time.Second
		}
	}
}

func (m *Manager) serveBrokerOnce(ctx context.Context, broker string) error {
	dialCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
	mc, err := dialMQTTTLS(dialCtx, broker, "xbd-h-"+randomHex(6), 45)
	cancel()
	if err != nil {
		return err
	}
	defer mc.Close()

	pubFn := func(env wireEnvelope) {
		if env.Seq == 0 {
			env.Seq = m.outSeq.Add(1)
		}
		plain, jerr := json.Marshal(env)
		if jerr != nil {
			return
		}
		sealed, serr := SealJSON(m.encKey, m.h2cTopic, plain)
		if serr != nil {
			return
		}
		_ = mc.Publish(m.h2cTopic, sealed)
	}

	readErrCh := make(chan error, 1)
	go func() {
		readErrCh <- mc.ReadLoop(func(topic string, payload []byte) {
			if topic == m.c2hTopic {
				m.handleEncryptedCommand(payload, pubFn)
			}
		})
	}()

	if err := mc.Subscribe(m.c2hTopic); err != nil {
		return err
	}
	log.Printf("[pubshell] connected broker=%s", broker)

	pingTicker := time.NewTicker(35 * time.Second)
	defer pingTicker.Stop()

	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case err := <-readErrCh:
			return err
		case <-pingTicker.C:
			if err := mc.Ping(); err != nil {
				return err
			}
		}
	}
}

func (m *Manager) handleEncryptedCommand(raw []byte, pubFn func(wireEnvelope)) {
	plain, err := OpenJSON(m.encKey, m.c2hTopic, raw)
	if err != nil {
		return
	}
	var env wireEnvelope
	if err := json.Unmarshal(plain, &env); err != nil {
		return
	}

	switch env.Op {
	case "ping":
		pubFn(wireEnvelope{
			Op:  "pong",
			SID: env.SID,
			T:   env.T,
		})

	case "open":
		if env.SID == "" || math.Abs(float64(time.Now().Unix()-env.TS)) > 300 {
			pubFn(wireEnvelope{
				Op:  "err",
				SID: env.SID,
				Msg: "invalid or expired open timestamp",
			})
			return
		}
		m.openSession(env, pubFn)

	case "in":
		m.mu.Lock()
		match := env.SID != "" && env.SID == m.activeSID && env.Seq > m.lastClientSeq && m.activePTY != nil
		if match {
			m.lastClientSeq = env.Seq
			m.lastActivity = time.Now()
		}
		pty := m.activePTY
		m.mu.Unlock()
		if !match || env.Data == "" {
			return
		}
		rawIn, derr := base64.StdEncoding.DecodeString(env.Data)
		if derr == nil && len(rawIn) > 0 {
			_ = pty.WriteStdin(rawIn)
		}

	case "resize":
		m.mu.Lock()
		match := env.SID != "" && env.SID == m.activeSID && env.Seq > m.lastClientSeq && m.activePTY != nil
		if match {
			m.lastClientSeq = env.Seq
			m.lastActivity = time.Now()
		}
		pty := m.activePTY
		m.mu.Unlock()
		if match {
			_ = pty.Resize(env.Cols, env.Rows)
		}

	case "close":
		m.mu.Lock()
		match := env.SID != "" && env.SID == m.activeSID
		m.mu.Unlock()
		if match {
			m.closeActiveSession("")
		}
	}
}

func (m *Manager) openSession(env wireEnvelope, pubFn func(wireEnvelope)) {
	m.closeActiveSession("")

	cols, rows := env.Cols, env.Rows
	if cols == 0 {
		cols = 120
	}
	if rows == 0 {
		rows = 36
	}

	stdoutCh := make(chan []byte, 128)
	stdoutStop := make(chan struct{})
	sid := env.SID

	pty, err := term.StartPowerShellCallback(
		cols,
		rows,
		func(chunk []byte) {
			if len(chunk) == 0 {
				return
			}
			select {
			case stdoutCh <- chunk:
			case <-stdoutStop:
			}
		},
		func() {
			m.mu.Lock()
			isCurrent := m.activeSID == sid
			if isCurrent {
				m.activePTY = nil
				if m.stdoutStop != nil {
					close(m.stdoutStop)
					m.stdoutStop = nil
				}
				m.activeSID = ""
			}
			m.mu.Unlock()
			if isCurrent {
				pubFn(wireEnvelope{
					Op:  "closed",
					SID: sid,
					Msg: "shell exited",
				})
			}
		},
	)
	if err != nil {
		close(stdoutStop)
		pubFn(wireEnvelope{
			Op:  "err",
			SID: sid,
			Msg: err.Error(),
		})
		return
	}

	m.mu.Lock()
	m.activeSID = sid
	m.activePTY = pty
	m.activePubFn = pubFn
	m.lastClientSeq = env.Seq
	m.lastActivity = time.Now()
	m.stdoutCh = stdoutCh
	m.stdoutStop = stdoutStop
	m.mu.Unlock()

	go m.coalesceStdoutLoop(sid, stdoutCh, stdoutStop, pubFn)

	pubFn(wireEnvelope{
		Op:   "opened",
		SID:  sid,
		Host: m.hostname,
		Cols: cols,
		Rows: rows,
	})
	log.Printf("[pubshell] opened ConPTY session sid=%s (%dx%d)", sid, cols, rows)
}

func (m *Manager) coalesceStdoutLoop(sid string, ch <-chan []byte, stop <-chan struct{}, pubFn func(wireEnvelope)) {
	const maxChunkBytes = 3072
	var buf []byte
	timer := time.NewTimer(time.Hour)
	if !timer.Stop() {
		select {
		case <-timer.C:
		default:
		}
	}
	timerActive := false

	flush := func() {
		if len(buf) == 0 {
			return
		}
		for len(buf) > 0 {
			n := len(buf)
			if n > maxChunkBytes {
				n = maxChunkBytes
			}
			pubFn(wireEnvelope{
				Op:   "out",
				SID:  sid,
				Data: base64.StdEncoding.EncodeToString(buf[:n]),
			})
			buf = buf[n:]
		}
		buf = buf[:0]
	}

	for {
		select {
		case <-stop:
			timer.Stop()
			// Drain any remaining buffered chunks synchronously before exiting
			for {
				select {
				case chunk := <-ch:
					buf = append(buf, chunk...)
				default:
					flush()
					return
				}
			}
		case chunk := <-ch:
			buf = append(buf, chunk...)
			if len(buf) >= maxChunkBytes {
				flush()
				if timerActive {
					timer.Stop()
					timerActive = false
				}
			} else if !timerActive {
				timer.Reset(16 * time.Millisecond)
				timerActive = true
			}
		case <-timer.C:
			timerActive = false
			flush()
		}
	}
}

func (m *Manager) closeActiveSession(reason string) {
	m.mu.Lock()
	pty := m.activePTY
	sid := m.activeSID
	pubFn := m.activePubFn
	stopCh := m.stdoutStop
	m.activePTY = nil
	m.activeSID = ""
	m.activePubFn = nil
	m.stdoutStop = nil
	m.stdoutCh = nil
	m.mu.Unlock()

	if stopCh != nil {
		close(stopCh)
	}
	if pty != nil {
		_ = pty.Close()
	}
	if reason != "" && sid != "" && pubFn != nil {
		pubFn(wireEnvelope{
			Op:  "closed",
			SID: sid,
			Msg: reason,
		})
	}
}
