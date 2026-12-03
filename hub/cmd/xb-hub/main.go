package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"sync"
	"syscall"
	"time"

	"xiaobaodesk/hub/internal/config"
	"xiaobaodesk/hub/internal/hub"
	"xiaobaodesk/hub/internal/netbind"
	"xiaobaodesk/hub/internal/tlsutil"
)

func main() {
	var (
		configPath       = flag.String("config", "hub-config.json", "Path to hub JSON configuration file")
		dataDir          = flag.String("data-dir", "", "Directory for cert/key/fingerprint files (defaults to config directory)")
		listenAddr       = flag.String("listen", "", "Override listen address (e.g. :21116)")
		certPath         = flag.String("cert", "", "Override TLS certificate PEM path")
		keyPath          = flag.String("key", "", "Override TLS private key PEM path")
		initConfig       = flag.Bool("init-config", false, "Initialize config and TLS cert/fingerprint, then exit")
		printFingerprint = flag.Bool("print-fingerprint", false, "Ensure TLS cert exists, write hub-fingerprint.txt, print SHA-256 fingerprint, and exit")
		logPath          = flag.String("log", "", "Optional path to append log output")
	)
	flag.Parse()

	var logOut io.Writer = os.Stdout
	if *logPath != "" {
		if err := os.MkdirAll(filepath.Dir(*logPath), 0o700); err == nil {
			if lf, err := os.OpenFile(*logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600); err == nil {
				defer lf.Close()
				logOut = lf
				log.SetOutput(lf)
			}
		}
	}

	dir := *dataDir
	if dir == "" {
		dir = filepath.Dir(*configPath)
	}

	cfg, created, err := config.LoadOrInit(*configPath, dir)
	if err != nil {
		log.Fatalf("config error: %v", err)
	}

	if *listenAddr != "" {
		cfg.ListenAddr = *listenAddr
	}
	if *certPath != "" {
		cfg.CertPath = *certPath
	}
	if *keyPath != "" {
		cfg.KeyPath = *keyPath
	}

	cert, fp, err := tlsutil.EnsureCert(cfg.CertPath, cfg.KeyPath, cfg.FingerprintPath)
	if err != nil {
		log.Fatalf("tls cert error: %v", err)
	}

	if *printFingerprint {
		fmt.Println(fp)
		return
	}

	if *initConfig {
		// Never print auth_secret to stdout.
		fmt.Printf("config=%s (created=%v)\ncert=%s\nfingerprint_file=%s\ncert_sha256=%s\n",
			*configPath, created, cfg.CertPath, cfg.FingerprintPath, fp)
		return
	}

	logger := log.New(logOut, "[xb-hub] ", log.LstdFlags)
	logger.Printf("starting xb-hub on %s (cert_sha256=%s)", cfg.ListenAddr, fp)

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	srv := hub.NewServer(cfg, tlsutil.ServerTLSConfig(cert), logger)

	host, portStr, splitErr := net.SplitHostPort(cfg.ListenAddr)
	port, _ := strconv.Atoi(portStr)
	if runtime.GOOS == "windows" && splitErr == nil && (host == "" || host == "::" || host == "0.0.0.0") && port > 0 {
		serveWindowsBypassTUN(ctx, srv, logger, port)
		return
	}

	tcpLn, err := net.Listen("tcp", cfg.ListenAddr)
	if err != nil {
		log.Fatalf("tcp listen %s: %v", cfg.ListenAddr, err)
	}
	udpPC, err := net.ListenPacket("udp", cfg.ListenAddr)
	if err != nil {
		_ = tcpLn.Close()
		log.Fatalf("udp listen %s: %v", cfg.ListenAddr, err)
	}

	var wg sync.WaitGroup
	wg.Add(2)

	go func() {
		defer wg.Done()
		if err := srv.ServeTCP(ctx, tcpLn); err != nil && !errors.Is(err, net.ErrClosed) {
			logger.Printf("tcp server error: %v", err)
		}
	}()

	go func() {
		defer wg.Done()
		if err := srv.ServeUDP(ctx, udpPC); err != nil && !errors.Is(err, net.ErrClosed) {
			logger.Printf("udp server error: %v", err)
		}
	}()

	<-ctx.Done()
	logger.Printf("shutting down...")
	_ = tcpLn.Close()
	_ = udpPC.Close()
	wg.Wait()
}

type hubBoundV6 struct {
	tcpLn   net.Listener
	udpConn *net.UDPConn
	ifIndex uint32
}

func serveWindowsBypassTUN(ctx context.Context, srv *hub.Server, logger *log.Logger, port int) {
	addr4 := fmt.Sprintf("0.0.0.0:%d", port)
	tcpLn4, err := net.Listen("tcp4", addr4)
	if err != nil {
		log.Fatalf("tcp4 listen %s: %v", addr4, err)
	}
	udpPC4, err := net.ListenPacket("udp4", addr4)
	if err != nil {
		_ = tcpLn4.Close()
		log.Fatalf("udp4 listen %s: %v", addr4, err)
	}

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		if err := srv.ServeTCP(ctx, tcpLn4); err != nil && !errors.Is(err, net.ErrClosed) {
			logger.Printf("tcp4 server error: %v", err)
		}
	}()
	go func() {
		defer wg.Done()
		if err := srv.ServeUDP(ctx, udpPC4); err != nil && !errors.Is(err, net.ErrClosed) {
			logger.Printf("udp4 server error: %v", err)
		}
	}()

	addrLo6 := fmt.Sprintf("[::1]:%d", port)
	var tcpLnLo6 net.Listener
	var udpPCLo6 net.PacketConn
	if l6, err := net.Listen("tcp6", addrLo6); err == nil {
		tcpLnLo6 = l6
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := srv.ServeTCP(ctx, l6); err != nil && !errors.Is(err, net.ErrClosed) {
				logger.Printf("tcp6 loopback error: %v", err)
			}
		}()
	}
	if u6, err := net.ListenPacket("udp6", addrLo6); err == nil {
		udpPCLo6 = u6
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := srv.ServeUDP(ctx, u6); err != nil && !errors.Is(err, net.ErrClosed) {
				logger.Printf("udp6 loopback error: %v", err)
			}
		}()
	}

	activeV6 := make(map[string]*hubBoundV6)
	closeV6 := func(e *hubBoundV6) {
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
				closeV6(cur)
				delete(activeV6, key)
			}
		}
		for key, b := range desired {
			if _, exists := activeV6[key]; exists {
				continue
			}
			ln, err := netbind.ListenPhysicalIPv6TCP(ctx, b.IP, port, b.IfIndex)
			if err != nil {
				logger.Printf("physical IPv6 TCP bind [%s]:%d (if=%d %s) failed: %v", key, port, b.IfIndex, b.Name, err)
				continue
			}
			entry := &hubBoundV6{tcpLn: ln, ifIndex: b.IfIndex}
			if uc, uerr := netbind.ListenPhysicalIPv6UDP(ctx, b.IP, port, b.IfIndex); uerr == nil {
				entry.udpConn = uc
				wg.Add(1)
				go func(c *net.UDPConn, k string) {
					defer wg.Done()
					if err := srv.ServeUDP(ctx, c); err != nil && !errors.Is(err, net.ErrClosed) {
						logger.Printf("physical IPv6 udp [%s] error: %v", k, err)
					}
				}(uc, key)
			}
			activeV6[key] = entry
			wg.Add(1)
			go func(l net.Listener, k string) {
				defer wg.Done()
				if err := srv.ServeTCP(ctx, l); err != nil && !errors.Is(err, net.ErrClosed) {
					logger.Printf("physical IPv6 tcp [%s] error: %v", k, err)
				}
			}(ln, key)
			logger.Printf("physical IPv6 bypass-TUN listener active on [%s]:%d (if=%d %s)", key, port, b.IfIndex, b.Name)
		}
	}

	syncV6()
	ticker := time.NewTicker(15 * time.Second)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			logger.Printf("shutting down...")
			_ = tcpLn4.Close()
			_ = udpPC4.Close()
			if tcpLnLo6 != nil {
				_ = tcpLnLo6.Close()
			}
			if udpPCLo6 != nil {
				_ = udpPCLo6.Close()
			}
			for k, e := range activeV6 {
				closeV6(e)
				delete(activeV6, k)
			}
			wg.Wait()
			return
		case <-ticker.C:
			syncV6()
		}
	}
}
