package pubshell

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"

	"github.com/xiaobaodesk/win-host/internal/netbind"
)

const (
	mqttMaxPacketBytes = 256 * 1024

	mqttTypeConnect    byte = 1
	mqttTypeConnack    byte = 2
	mqttTypePublish    byte = 3
	mqttTypeSubscribe  byte = 8
	mqttTypeSuback     byte = 9
	mqttTypePingreq    byte = 12
	mqttTypePingresp   byte = 13
	mqttTypeDisconnect byte = 14
)

type mqttConn struct {
	raw     net.Conn
	r       *bufio.Reader
	writeMu sync.Mutex
	subCh   chan uint16
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func encodeRemainingLength(length int) ([]byte, error) {
	if length < 0 || length > mqttMaxPacketBytes {
		return nil, fmt.Errorf("mqtt: invalid remaining length %d", length)
	}
	var out [4]byte
	i := 0
	for {
		encodedByte := byte(length % 128)
		length /= 128
		if length > 0 {
			encodedByte |= 0x80
		}
		out[i] = encodedByte
		i++
		if length == 0 {
			break
		}
		if i >= len(out) {
			return nil, errors.New("mqtt: remaining length overflow")
		}
	}
	res := make([]byte, i)
	copy(res, out[:i])
	return res, nil
}

func readRemainingLength(r *bufio.Reader) (int, error) {
	multiplier := 1
	value := 0
	for i := 0; i < 4; i++ {
		b, err := r.ReadByte()
		if err != nil {
			return 0, err
		}
		value += int(b&0x7F) * multiplier
		if value > mqttMaxPacketBytes {
			return 0, fmt.Errorf("mqtt: packet too large (%d)", value)
		}
		if (b & 0x80) == 0 {
			return value, nil
		}
		multiplier *= 128
	}
	return 0, errors.New("mqtt: malformed remaining length")
}

func encodeUTF8String(buf *bytes.Buffer, s string) error {
	if len(s) > 65535 {
		return errors.New("mqtt: string too long")
	}
	var lenBuf [2]byte
	binary.BigEndian.PutUint16(lenBuf[:], uint16(len(s)))
	buf.Write(lenBuf[:])
	buf.WriteString(s)
	return nil
}

func buildConnectPacket(clientID string, keepAliveSec uint16) ([]byte, error) {
	var body bytes.Buffer
	if err := encodeUTF8String(&body, "MQTT"); err != nil {
		return nil, err
	}
	body.WriteByte(0x04) // MQTT 3.1.1
	body.WriteByte(0x02) // Clean session
	var ka [2]byte
	binary.BigEndian.PutUint16(ka[:], keepAliveSec)
	body.Write(ka[:])
	if err := encodeUTF8String(&body, clientID); err != nil {
		return nil, err
	}
	return frameMQTTPacket(mqttTypeConnect<<4, body.Bytes())
}

func buildSubscribePacket(packetID uint16, topic string) ([]byte, error) {
	var body bytes.Buffer
	var pid [2]byte
	binary.BigEndian.PutUint16(pid[:], packetID)
	body.Write(pid[:])
	if err := encodeUTF8String(&body, topic); err != nil {
		return nil, err
	}
	body.WriteByte(0x00) // QoS 0
	return frameMQTTPacket((mqttTypeSubscribe<<4)|0x02, body.Bytes())
}

func buildPublishPacket(topic string, payload []byte) ([]byte, error) {
	var body bytes.Buffer
	if err := encodeUTF8String(&body, topic); err != nil {
		return nil, err
	}
	body.Write(payload)
	return frameMQTTPacket(mqttTypePublish<<4, body.Bytes())
}

func frameMQTTPacket(headerByte byte, body []byte) ([]byte, error) {
	rl, err := encodeRemainingLength(len(body))
	if err != nil {
		return nil, err
	}
	pkt := make([]byte, 0, 1+len(rl)+len(body))
	pkt = append(pkt, headerByte)
	pkt = append(pkt, rl...)
	pkt = append(pkt, body...)
	return pkt, nil
}

func readMQTTPacket(r *bufio.Reader) (header byte, body []byte, err error) {
	header, err = r.ReadByte()
	if err != nil {
		return 0, nil, err
	}
	rl, err := readRemainingLength(r)
	if err != nil {
		return 0, nil, err
	}
	if rl > 0 {
		body = make([]byte, rl)
		if _, err := io.ReadFull(r, body); err != nil {
			return 0, nil, err
		}
	}
	return header, body, nil
}

func parsePublishBody(header byte, body []byte) (topic string, payload []byte, err error) {
	if len(body) < 2 {
		return "", nil, errors.New("mqtt: short publish")
	}
	tLen := int(binary.BigEndian.Uint16(body[0:2]))
	idx := 2 + tLen
	if idx > len(body) {
		return "", nil, errors.New("mqtt: publish topic bounds")
	}
	topic = string(body[2:idx])
	qos := (header >> 1) & 0x03
	if qos > 0 {
		if idx+2 > len(body) {
			return "", nil, errors.New("mqtt: missing qos packet id")
		}
		idx += 2
	}
	return topic, body[idx:], nil
}

func dialMQTTTLS(ctx context.Context, addr, clientID string, keepAliveSec uint16) (*mqttConn, error) {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}
	raw, err := netbind.DialContext(ctx, "tcp", addr, 10*time.Second)
	if err != nil {
		return nil, err
	}
	tlsConn := tls.Client(raw, &tls.Config{
		ServerName: host,
		MinVersion: tls.VersionTLS12,
	})
	_ = tlsConn.SetDeadline(time.Now().Add(10 * time.Second))
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		_ = tlsConn.Close()
		return nil, err
	}
	mc, err := attachMQTTConn(tlsConn, clientID, keepAliveSec)
	if err != nil {
		_ = tlsConn.Close()
		return nil, err
	}
	_ = tlsConn.SetDeadline(time.Time{})
	return mc, nil
}

func attachMQTTConn(conn net.Conn, clientID string, keepAliveSec uint16) (*mqttConn, error) {
	pkt, err := buildConnectPacket(clientID, keepAliveSec)
	if err != nil {
		return nil, err
	}
	if _, err := conn.Write(pkt); err != nil {
		return nil, err
	}
	r := bufio.NewReaderSize(conn, 32*1024)
	h, body, err := readMQTTPacket(r)
	if err != nil {
		return nil, err
	}
	if (h >> 4) != mqttTypeConnack {
		return nil, fmt.Errorf("mqtt: expected CONNACK, got type %d", h>>4)
	}
	if len(body) < 2 || body[1] != 0x00 {
		rc := byte(0xFF)
		if len(body) >= 2 {
			rc = body[1]
		}
		return nil, fmt.Errorf("mqtt: CONNACK rejected code=%d", rc)
	}
	return &mqttConn{
		raw:   conn,
		r:     r,
		subCh: make(chan uint16, 4),
	}, nil
}

func (c *mqttConn) writePacket(pkt []byte) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	_ = c.raw.SetWriteDeadline(time.Now().Add(10 * time.Second))
	_, err := c.raw.Write(pkt)
	_ = c.raw.SetWriteDeadline(time.Time{})
	return err
}

func (c *mqttConn) Subscribe(topic string) error {
	pkt, err := buildSubscribePacket(1, topic)
	if err != nil {
		return err
	}
	if err := c.writePacket(pkt); err != nil {
		return err
	}
	select {
	case <-c.subCh:
		return nil
	case <-time.After(8 * time.Second):
		return errors.New("mqtt: suback timeout")
	}
}

func (c *mqttConn) Publish(topic string, payload []byte) error {
	pkt, err := buildPublishPacket(topic, payload)
	if err != nil {
		return err
	}
	return c.writePacket(pkt)
}

func (c *mqttConn) Ping() error {
	return c.writePacket([]byte{mqttTypePingreq << 4, 0x00})
}

func (c *mqttConn) Close() error {
	c.writeMu.Lock()
	_ = c.raw.SetWriteDeadline(time.Now().Add(500 * time.Millisecond))
	_, _ = c.raw.Write([]byte{mqttTypeDisconnect << 4, 0x00})
	c.writeMu.Unlock()
	return c.raw.Close()
}

func (c *mqttConn) ReadLoop(onPublish func(topic string, payload []byte)) error {
	for {
		_ = c.raw.SetReadDeadline(time.Now().Add(95 * time.Second))
		h, body, err := readMQTTPacket(c.r)
		if err != nil {
			return err
		}
		switch h >> 4 {
		case mqttTypePublish:
			topic, payload, perr := parsePublishBody(h, body)
			if perr == nil && onPublish != nil {
				onPublish(topic, payload)
			}
		case mqttTypeSuback:
			if len(body) >= 2 {
				pid := binary.BigEndian.Uint16(body[0:2])
				select {
				case c.subCh <- pid:
				default:
				}
			}
		case mqttTypePingresp:
			// alive
		}
	}
}
