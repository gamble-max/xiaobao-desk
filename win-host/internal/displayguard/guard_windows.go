//go:build windows

package displayguard

// EnsureNoVirtualDisplayAttached is a no-op; XiaobaoDesk never mutates Windows display topology.
func EnsureNoVirtualDisplayAttached() {}

