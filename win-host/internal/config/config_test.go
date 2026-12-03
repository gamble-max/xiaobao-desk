package config

import (
	"os"
	"path/filepath"
	"testing"
)

func TestLoadWithUTF8BOM(t *testing.T) {
	dir := t.TempDir()
	cfgPath := filepath.Join(dir, "host.json")
	rawJSON := `{"host_id":"test-host","listen_addr":"[::]:21118","host_password":"test-password-123"}`
	bomData := append([]byte{0xEF, 0xBB, 0xBF}, []byte(rawJSON)...)
	if err := os.WriteFile(cfgPath, bomData, 0600); err != nil {
		t.Fatalf("WriteFile: %v", err)
	}
	cfg, err := Load(cfgPath)
	if err != nil {
		t.Fatalf("Load failed on UTF-8 BOM config: %v", err)
	}
	if cfg.HostID != "test-host" || cfg.HostPassword != "test-password-123" {
		t.Fatalf("unexpected parsed config: %+v", cfg)
	}
}
