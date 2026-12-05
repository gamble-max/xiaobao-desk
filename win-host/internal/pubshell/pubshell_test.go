package pubshell

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"net"
	"testing"
)

func TestDeriveChannelDeterministicAndBounded(t *testing.T) {
	tid1, k1 := DeriveChannel("AA:BB:CC:DD:EE:FF", "secret-pass")
	tid2, k2 := DeriveChannel("aabbccddeeff ", "secret-pass")
	if tid1 != tid2 {
		t.Fatalf("normalized fingerprint should yield identical topicID: %s vs %s", tid1, tid2)
	}
	if len(tid1) != 32 {
		t.Fatalf("expected 32 hex chars for topicID, got %d", len(tid1))
	}
	if len(k1) != 32 || !bytes.Equal(k1, k2) {
		t.Fatalf("expected identical 32-byte encryption keys")
	}

	tidDiff, _ := DeriveChannel("AA:BB:CC:DD:EE:FF", "other-pass")
	if tidDiff == tid1 {
		t.Fatalf("different passwords must derive different topic IDs")
	}
}

func TestSealAndOpenJSONRoundtripAndAAD(t *testing.T) {
	tid, key := DeriveChannel("1234567890abcdef", "my-password")
	c2h, h2c := Topics(tid)
	msg := []byte(`{"op":"open","sid":"abc","cols":120,"rows":36}`)

	sealed, err := SealJSON(key, c2h, msg)
	if err != nil {
		t.Fatalf("SealJSON failed: %v", err)
	}
	opened, err := OpenJSON(key, c2h, sealed)
	if err != nil {
		t.Fatalf("OpenJSON failed: %v", err)
	}
	if !bytes.Equal(opened, msg) {
		t.Fatalf("roundtrip mismatch: got %q, want %q", opened, msg)
	}

	// Cross-topic reflection must fail due to AAD binding
	if _, err := OpenJSON(key, h2c, sealed); err == nil {
		t.Fatalf("expected AAD mismatch error when decrypting under wrong topic")
	}

	// Tampered ciphertext must fail
	tampered := append([]byte(nil), sealed...)
	tampered[len(tampered)-1] ^= 0xFF
	if _, err := OpenJSON(key, c2h, tampered); err == nil {
		t.Fatalf("expected error on tampered ciphertext")
	}
}

func TestMQTTRemainingLengthAndPipeRoundtrip(t *testing.T) {
	cases := []int{0, 1, 127, 128, 16383, 16384, 65536}
	for _, n := range cases {
		enc, err := encodeRemainingLength(n)
		if err != nil {
			t.Fatalf("encodeRemainingLength(%d): %v", n, err)
		}
		dec, err := readRemainingLength(bufio.NewReader(bytes.NewReader(enc)))
		if err != nil {
			t.Fatalf("readRemainingLength(%d): %v", n, err)
		}
		if dec != n {
			t.Fatalf("varint mismatch for %d: got %d", n, dec)
		}
	}

	clientSide, serverSide := net.Pipe()
	defer clientSide.Close()
	defer serverSide.Close()

	srvErr := make(chan error, 1)
	received := make(chan []byte, 1)
	go func() {
		r := bufio.NewReader(serverSide)
		// 1. Expect CONNECT
		h, body, err := readMQTTPacket(r)
		if err != nil {
			srvErr <- err
			return
		}
		if (h>>4) != mqttTypeConnect || !bytes.Contains(body, []byte("xbd-test")) {
			srvErr <- err
			return
		}
		// Reply CONNACK
		_, _ = serverSide.Write([]byte{mqttTypeConnack << 4, 0x02, 0x00, 0x00})

		// 2. Expect SUBSCRIBE
		h, body, err = readMQTTPacket(r)
		if err != nil || (h>>4) != mqttTypeSubscribe {
			srvErr <- err
			return
		}
		pid := binary.BigEndian.Uint16(body[0:2])
		suback := []byte{mqttTypeSuback << 4, 0x03, byte(pid >> 8), byte(pid), 0x00}
		_, _ = serverSide.Write(suback)

		// 3. Echo PUBLISH back to client
		h, body, err = readMQTTPacket(r)
		if err != nil || (h>>4) != mqttTypePublish {
			srvErr <- err
			return
		}
		topic, pl, err := parsePublishBody(h, body)
		if err != nil {
			srvErr <- err
			return
		}
		echoPkt, _ := buildPublishPacket(topic, pl)
		_, _ = serverSide.Write(echoPkt)
		srvErr <- nil
	}()

	mc, err := attachMQTTConn(clientSide, "xbd-test", 45)
	if err != nil {
		t.Fatalf("attachMQTTConn failed: %v", err)
	}
	doneRead := make(chan struct{})
	go func() {
		defer close(doneRead)
		_ = mc.ReadLoop(func(_ string, payload []byte) {
			received <- append([]byte(nil), payload...)
		})
	}()

	if err := mc.Subscribe("xbd1/test/h2c"); err != nil {
		t.Fatalf("Subscribe failed: %v", err)
	}
	if err := mc.Publish("xbd1/test/h2c", []byte("hello-mqtt")); err != nil {
		t.Fatalf("Publish failed: %v", err)
	}
	got := <-received
	if string(got) != "hello-mqtt" {
		t.Fatalf("publish roundtrip mismatch: %q", string(got))
	}
	_ = mc.Close()
	<-doneRead
	if err := <-srvErr; err != nil {
		t.Fatalf("server loop error: %v", err)
	}
}
