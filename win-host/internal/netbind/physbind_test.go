package netbind

import (
	"context"
	"net"
	"runtime"
	"testing"
	"time"
)

func TestIsProxyTunInterface(t *testing.T) {
	tunNames := []string{
		"Mihomo", "Clash", "clash-meta", "Meta", "sing-box", "singbox-tun",
		"Wintun Userspace Tunnel", "nekoray-tun", "nekobox", "v2rayN",
		"xray-tun", "Hiddify", "Karing", "FlClash", "utun3", "Outline", "CloudflareWARP",
	}
	for _, name := range tunNames {
		if !IsProxyTunInterface(name, nil) {
			t.Errorf("expected %q to be detected as proxy TUN interface", name)
		}
	}

	if !IsProxyTunInterface("Ethernet 2", []net.IP{net.ParseIP("198.18.0.1")}) {
		t.Errorf("expected 198.18.0.1 to be detected as proxy TUN interface")
	}
	if !IsProxyTunInterface("Ethernet 3", []net.IP{net.ParseIP("198.19.255.254")}) {
		t.Errorf("expected 198.19.255.254 to be detected as proxy TUN interface")
	}
	if !IsProxyTunInterface("Ethernet 4", []net.IP{net.ParseIP("fdfe:dcba::1")}) {
		t.Errorf("expected fdfe:dcba::1 to be detected as proxy TUN interface")
	}

	allowed := []struct {
		name string
		ips  []net.IP
	}{
		{"Radmin VPN", []net.IP{net.ParseIP("26.12.34.56")}},
		{"Tailscale", []net.IP{net.ParseIP("100.64.0.12")}},
		{"ZeroTier One [abcdef]", []net.IP{net.ParseIP("10.147.20.5")}},
		{"Ethernet", []net.IP{net.ParseIP("192.168.1.100")}},
		{"WLAN", []net.IP{net.ParseIP("240e:390:1234::1")}},
	}
	for _, tc := range allowed {
		if IsProxyTunInterface(tc.name, tc.ips) {
			t.Errorf("did NOT expect %q (%v) to be flagged as proxy TUN", tc.name, tc.ips)
		}
	}
}

func TestIsFakeOrUnusableEndpointIP(t *testing.T) {
	unusable := []string{
		"127.0.0.1",
		"::1",
		"169.254.10.20",
		"fe80::1",
		"198.18.0.1",
		"198.19.1.2",
		"fdfe:dcba::1",
		"fde8:3f67:804a:f600::1",
		"fd00::1",
		"fc00::1",
		"2001:0:2851:782c:1803:1a34:a86a:4aa2",
		"0.0.0.0",
		"::",
	}
	for _, s := range unusable {
		ip := net.ParseIP(s)
		if !IsFakeOrUnusableEndpointIP(ip) {
			t.Errorf("expected %s to be marked fake/unusable", s)
		}
	}

	usable := []string{
		"192.168.1.50",
		"26.10.20.30",
		"100.64.1.2",
		"8.8.8.8",
		"240e:390:1234::5",
	}
	for _, s := range usable {
		ip := net.ParseIP(s)
		if IsFakeOrUnusableEndpointIP(ip) {
			t.Errorf("expected %s to be usable endpoint IP", s)
		}
	}
}

func TestDialContextAndUDPLoopback(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("tcp listen: %v", err)
	}
	defer ln.Close()

	go func() {
		c, err := ln.Accept()
		if err == nil {
			_ = c.Close()
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	conn, err := DialContext(ctx, "tcp", ln.Addr().String(), 2*time.Second)
	if err != nil {
		t.Fatalf("DialContext loopback failed: %v", err)
	}
	_ = conn.Close()

	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("udp listen: %v", err)
	}
	defer pc.Close()

	uc, err := DialUDP(ctx, pc.LocalAddr().String(), 2*time.Second)
	if err != nil {
		t.Fatalf("DialUDP loopback failed: %v", err)
	}
	_ = uc.Close()

	if runtime.GOOS == "windows" {
		// Smoke test GetAdaptersAddresses struct parsing does not panic.
		if4, if6, ip4, ip6 := findActivePhysicalAdapter()
		t.Logf("findActivePhysicalAdapter: ifIndex4=%d ifIndex6=%d ip4=%v ip6=%v", if4, if6, ip4, ip6)
	}
}

func TestIsGlobalUnicastPhysicalIPv6AndBindings(t *testing.T) {
	valid := []string{"2408:8422:c134:b5f0::1", "240e:390:1234::5", "2001:da8:100::2"}
	for _, s := range valid {
		if !IsGlobalUnicastPhysicalIPv6(net.ParseIP(s)) {
			t.Errorf("expected %s to be accepted as global unicast physical IPv6", s)
		}
	}
	invalid := []string{"192.168.1.1", "fe80::1", "fd00::1", "fc00::1", "::1", "::", "fdfe:dcba::1", "2001:0:2851::1"}
	for _, s := range invalid {
		if IsGlobalUnicastPhysicalIPv6(net.ParseIP(s)) {
			t.Errorf("expected %s to be rejected as global unicast physical IPv6", s)
		}
	}

	bindings := ListPhysicalPublicIPv6Bindings()
	for _, b := range bindings {
		if !IsGlobalUnicastPhysicalIPv6(b.IP) || b.IfIndex == 0 {
			t.Errorf("unexpected binding entry: %+v", b)
		}
	}
}
