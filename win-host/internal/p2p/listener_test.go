package p2p

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"math/big"
	"net"
	"testing"
	"time"
)

func buildXBU1Packet(t *testing.T, sid, seq uint64, key, plaintext []byte) []byte {
	t.Helper()
	block, err := aes.NewCipher(key)
	if err != nil {
		t.Fatalf("aes.NewCipher: %v", err)
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		t.Fatalf("cipher.NewGCM: %v", err)
	}
	hdr := make([]byte, 20)
	copy(hdr[0:4], "XBU1")
	binary.BigEndian.PutUint64(hdr[4:12], sid)
	binary.BigEndian.PutUint64(hdr[12:20], seq)

	var nonce [12]byte
	copy(nonce[4:], hdr[12:20])
	ct := gcm.Seal(nil, nonce[:], plaintext, hdr)
	return append(hdr, ct...)
}

func TestUDPInputFastPathDecryptAndAntiReplay(t *testing.T) {
	ln := NewListener("127.0.0.1:0", nil, nil)
	udpConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP: %v", err)
	}
	defer udpConn.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go ln.serveUDP(ctx, udpConn)

	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		t.Fatalf("rand.Read: %v", err)
	}
	const sid uint64 = 0x0123456789abcdef
	gotCh := make(chan []byte, 4)
	ln.RegisterUDPSession(sid, key, func(pkt []byte) {
		gotCh <- append([]byte(nil), pkt...)
	})

	cli, err := net.DialUDP("udp4", nil, udpConn.LocalAddr().(*net.UDPAddr))
	if err != nil {
		t.Fatalf("DialUDP: %v", err)
	}
	defer cli.Close()

	// seq=1 should be accepted.
	want1 := []byte("mouse_move_1")
	if _, err := cli.Write(buildXBU1Packet(t, sid, 1, key, want1)); err != nil {
		t.Fatalf("write seq=1: %v", err)
	}
	select {
	case got := <-gotCh:
		if !bytes.Equal(got, want1) {
			t.Fatalf("got %q, want %q", got, want1)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for seq=1")
	}

	// Replayed seq=1 must be rejected, followed by seq=2 which must be accepted.
	if _, err := cli.Write(buildXBU1Packet(t, sid, 1, key, []byte("replay"))); err != nil {
		t.Fatalf("write replay seq=1: %v", err)
	}
	want2 := []byte("mouse_move_2")
	if _, err := cli.Write(buildXBU1Packet(t, sid, 2, key, want2)); err != nil {
		t.Fatalf("write seq=2: %v", err)
	}
	select {
	case got := <-gotCh:
		if !bytes.Equal(got, want2) {
			t.Fatalf("got %q, want %q (replay should have been dropped)", got, want2)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for seq=2")
	}

	// Unregister must drop subsequent packets.
	ln.UnregisterUDPSession(sid)
	if _, err := cli.Write(buildXBU1Packet(t, sid, 3, key, []byte("after_unreg"))); err != nil {
		t.Fatalf("write seq=3: %v", err)
	}
	select {
	case got := <-gotCh:
		t.Fatalf("unexpected packet after unregister: %q", got)
	case <-time.After(150 * time.Millisecond):
	}
}

func TestUDPInputProbeAck(t *testing.T) {
	ln := NewListener("127.0.0.1:0", nil, nil)
	udpConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP: %v", err)
	}
	defer udpConn.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go ln.serveUDP(ctx, udpConn)

	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		t.Fatalf("rand.Read: %v", err)
	}
	const sid uint64 = 0xfedcba9876543210
	gotCh := make(chan []byte, 4)
	ln.RegisterUDPSession(sid, key, func(pkt []byte) {
		gotCh <- append([]byte(nil), pkt...)
	})

	cli, err := net.DialUDP("udp4", nil, udpConn.LocalAddr().(*net.UDPAddr))
	if err != nil {
		t.Fatalf("DialUDP: %v", err)
	}
	defer cli.Close()

	if _, err := cli.Write(buildXBU1Packet(t, sid, 1, key, []byte(`{"type":"udp_probe"}`))); err != nil {
		t.Fatalf("write probe: %v", err)
	}
	_ = cli.SetReadDeadline(time.Now().Add(2 * time.Second))
	ackBuf := make([]byte, 64)
	n, err := cli.Read(ackBuf)
	if err != nil {
		t.Fatalf("read probe ack: %v", err)
	}
	if n != 20 || string(ackBuf[:4]) != "XBUA" {
		t.Fatalf("unexpected probe ack: len=%d magic=%q", n, string(ackBuf[:4]))
	}
	if gotSid := binary.BigEndian.Uint64(ackBuf[4:12]); gotSid != sid {
		t.Fatalf("ack sid=%016x want %016x", gotSid, sid)
	}
	if gotSeq := binary.BigEndian.Uint64(ackBuf[12:20]); gotSeq != 1 {
		t.Fatalf("ack seq=%d want 1", gotSeq)
	}
	select {
	case got := <-gotCh:
		t.Fatalf("probe packet should not be delivered to onInput, got %q", got)
	case <-time.After(100 * time.Millisecond):
	}
}

func makeTestTLSConfig(t *testing.T) *tls.Config {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("GenerateKey: %v", err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		t.Fatalf("CreateCertificate: %v", err)
	}
	return &tls.Config{
		Certificates: []tls.Certificate{{
			Certificate: [][]byte{der},
			PrivateKey:  priv,
		}},
	}
}

func TestListenerSetOnReady(t *testing.T) {
	tlsCfg := makeTestTLSConfig(t)

	// Case 1: bind succeeds -> onReady fires
	ln := NewListener("127.0.0.1:0", tlsCfg, nil)
	readyCh := make(chan struct{}, 1)
	ln.SetOnReady(func() {
		readyCh <- struct{}{}
	})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	errCh := make(chan error, 1)
	go func() {
		errCh <- ln.Serve(ctx)
	}()

	select {
	case <-readyCh:
	case err := <-errCh:
		t.Fatalf("Serve exited before onReady: %v", err)
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for onReady")
	}
	cancel()
	select {
	case err := <-errCh:
		if err != nil {
			t.Fatalf("Serve returned unexpected error on cancel: %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for Serve to stop")
	}

	// Case 2: bind fails on occupied port -> onReady must NOT fire
	occ, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("net.Listen: %v", err)
	}
	defer occ.Close()

	lnFail := NewListener(occ.Addr().String(), tlsCfg, nil)
	failReady := false
	lnFail.SetOnReady(func() {
		failReady = true
	})
	if err := lnFail.Serve(context.Background()); err == nil {
		t.Fatal("expected Serve to fail on occupied port")
	}
	if failReady {
		t.Fatal("onReady must not fire when bind fails")
	}
}
