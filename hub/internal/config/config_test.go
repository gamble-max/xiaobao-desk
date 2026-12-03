package config

import (
	"os"
	"path/filepath"
	"testing"
)

func TestLoadOrInitWithUTF8BOM(t *testing.T) {
	dir := t.TempDir()
	cfgPath := filepath.Join(dir, "hub.json")
	rawJSON := `{"listen_addr":":21116","auth_secret":"hub-secret-123"}`
	bomData := append([]byte{0xEF, 0xBB, 0xBF}, []byte(rawJSON)...)
	if err := os.WriteFile(cfgPath, bomData, 0600); err != nil {
		t.Fatalf("WriteFile: %v", err)
	}
	cfg, created, err := LoadOrInit(cfgPath, dir)
	if err != nil {
		t.Fatalf("LoadOrInit failed on UTF-8 BOM config: %v", err)
	}
	if created {
		t.Fatalf("expected existing config to be loaded, not newly created")
	}
	if cfg.AuthSecret != "hub-secret-123" || cfg.ListenAddr != ":21116" {
		t.Fatalf("unexpected parsed config: %+v", cfg)
	}
}
