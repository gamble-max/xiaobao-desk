//go:build !windows

package pubshell

import (
	"context"

	"github.com/xiaobaodesk/win-host/internal/config"
)

type Manager struct{}

func NewManager(_ *config.Config, _ string) *Manager { return nil }

func (m *Manager) Run(_ context.Context) {}
