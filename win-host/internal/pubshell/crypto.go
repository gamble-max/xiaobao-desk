package pubshell

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"strings"
)

const nonceSize = 12

// DeriveChannel deterministically derives the unguessable 128-bit MQTT topic ID
// and 256-bit AES-GCM key from the host certificate SHA-256 fingerprint and host password.
func DeriveChannel(hostCertSHA256, hostPassword string) (topicID string, encKey []byte) {
	normFP := strings.ToLower(strings.ReplaceAll(strings.TrimSpace(hostCertSHA256), ":", ""))
	topicSum := sha256.Sum256([]byte("xbdesk-pubshell-topic-v1:" + normFP + ":" + hostPassword))
	keySum := sha256.Sum256([]byte("xbdesk-pubshell-e2e-v1:" + normFP + ":" + hostPassword))
	outKey := make([]byte, 32)
	copy(outKey, keySum[:])
	return hex.EncodeToString(topicSum[:16]), outKey
}

// Topics returns the encrypted client-to-host and host-to-client MQTT topics.
func Topics(topicID string) (c2h, h2c string) {
	return "xbd1/" + topicID + "/c2h", "xbd1/" + topicID + "/h2c"
}

// SealJSON encrypts payload with AES-256-GCM using topic as AAD and prepends a 12-byte random nonce.
func SealJSON(encKey []byte, topic string, payload []byte) ([]byte, error) {
	if len(encKey) != 32 {
		return nil, errors.New("pubshell: invalid key length")
	}
	block, err := aes.NewCipher(encKey)
	if err != nil {
		return nil, err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, nonceSize)
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		return nil, err
	}
	out := make([]byte, nonceSize, nonceSize+len(payload)+aead.Overhead())
	copy(out, nonce)
	return aead.Seal(out, nonce, payload, []byte(topic)), nil
}

// OpenJSON decrypts raw (nonce || ciphertext+tag) with AES-256-GCM using topic as AAD.
func OpenJSON(encKey []byte, topic string, raw []byte) ([]byte, error) {
	if len(encKey) != 32 {
		return nil, errors.New("pubshell: invalid key length")
	}
	if len(raw) < nonceSize+16 {
		return nil, errors.New("pubshell: payload too short")
	}
	block, err := aes.NewCipher(encKey)
	if err != nil {
		return nil, err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	nonce := raw[:nonceSize]
	ct := raw[nonceSize:]
	return aead.Open(nil, nonce, ct, []byte(topic))
}
