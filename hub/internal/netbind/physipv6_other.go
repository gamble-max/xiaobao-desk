//go:build !windows

package netbind

import (
	"context"
	"net"
	"strconv"
)

// PhysicalIPv6Binding describes a physical WAN adapter's public IPv6 address and interface index.
type PhysicalIPv6Binding struct {
	IP      net.IP
	IfIndex uint32
	Name    string
}

// ListPhysicalPublicIPv6Bindings returns nil on non-Windows platforms.
func ListPhysicalPublicIPv6Bindings() []PhysicalIPv6Binding {
	return nil
}

// ListenPhysicalIPv6TCP opens a standard TCPv6 listener on non-Windows platforms.
func ListenPhysicalIPv6TCP(ctx context.Context, ip net.IP, port int, _ uint32) (net.Listener, error) {
	var lc net.ListenConfig
	return lc.Listen(ctx, "tcp6", net.JoinHostPort(ip.String(), strconv.Itoa(port)))
}

// ListenPhysicalIPv6UDP opens a standard UDPv6 socket on non-Windows platforms.
func ListenPhysicalIPv6UDP(ctx context.Context, ip net.IP, port int, _ uint32) (*net.UDPConn, error) {
	var lc net.ListenConfig
	pc, err := lc.ListenPacket(ctx, "udp6", net.JoinHostPort(ip.String(), strconv.Itoa(port)))
	if err != nil {
		return nil, err
	}
	uc, ok := pc.(*net.UDPConn)
	if !ok {
		_ = pc.Close()
		return nil, net.InvalidAddrError("expected UDPConn")
	}
	return uc, nil
}
