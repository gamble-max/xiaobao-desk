//go:build !windows

package netbind

import (
	"context"
	"net"
	"strconv"
	"time"
)

// DialContext dials using the standard net.Dialer on non-Windows platforms.
func DialContext(ctx context.Context, network, address string, timeout time.Duration) (net.Conn, error) {
	d := &net.Dialer{Timeout: timeout}
	return d.DialContext(ctx, network, address)
}

// FindPhysicalIPs returns zero values on non-Windows platforms.
func FindPhysicalIPs() (uint32, uint32, net.IP, net.IP) {
	return 0, 0, nil, nil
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

// ListenReuseTCP opens a TCP listener on address.
func ListenReuseTCP(ctx context.Context, network, address string) (net.Listener, error) {
	var lc net.ListenConfig
	return lc.Listen(ctx, network, address)
}

// ReserveEphemeralTCPPort reserves an ephemeral TCP port on ip.
func ReserveEphemeralTCPPort(ip net.IP) (int, error) {
	ln, err := net.Listen("tcp", net.JoinHostPort(ip.String(), "0"))
	if err != nil {
		return 0, err
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	return port, nil
}

// DialSimultaneousTCP dials remoteAddr from localAddr using standard net.Dialer on non-Windows platforms.
func DialSimultaneousTCP(ctx context.Context, localAddr *net.TCPAddr, remoteAddr string, timeout time.Duration) (net.Conn, error) {
	d := &net.Dialer{Timeout: timeout, LocalAddr: localAddr}
	return d.DialContext(ctx, "tcp", remoteAddr)
}

// DialUDP dials a UDP socket using the standard net.Dialer on non-Windows platforms.
func DialUDP(ctx context.Context, address string, timeout time.Duration) (*net.UDPConn, error) {
	d := &net.Dialer{Timeout: timeout}
	conn, err := d.DialContext(ctx, "udp", address)
	if err != nil {
		return nil, err
	}
	uc, ok := conn.(*net.UDPConn)
	if !ok {
		_ = conn.Close()
		return nil, net.InvalidAddrError("expected UDPConn")
	}
	return uc, nil
}
