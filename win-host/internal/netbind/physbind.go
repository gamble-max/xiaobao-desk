package netbind

import (
	"net"
	"strings"
)

var (
	_, fakeIPv4Net, _ = net.ParseCIDR("198.18.0.0/15")
	_, fakeIPv6Net, _ = net.ParseCIDR("fdfe:dcba::/32")
	_, linkLocalV4, _ = net.ParseCIDR("169.254.0.0/16")
	_, teredoV6Net, _ = net.ParseCIDR("2001:0000::/32")
)

var proxyTunKeywords = []string{
	"mihomo",
	"clash",
	"meta",
	"sing-box",
	"singbox",
	"wintun",
	"nekoray",
	"nekobox",
	"v2ray",
	"xray",
	"hiddify",
	"karing",
	"flclash",
	"utun",
	"outline",
	"warp",
}

// IsProxyTunInterface returns true if the interface name matches known proxy TUN
// adapters or holds synthetic fake-IP ranges (198.18.0.0/15 or fdfe:dcba::/32).
// It intentionally does not flag Radmin VPN (26.0.0.0/8), Tailscale (100.64.0.0/10), or ZeroTier.
func IsProxyTunInterface(name string, ips []net.IP) bool {
	lower := strings.ToLower(name)
	for _, kw := range proxyTunKeywords {
		if strings.Contains(lower, kw) {
			return true
		}
	}
	for _, ip := range ips {
		if ip == nil {
			continue
		}
		if ip4 := ip.To4(); ip4 != nil {
			if fakeIPv4Net.Contains(ip4) {
				return true
			}
		} else if fakeIPv6Net.Contains(ip) {
			return true
		}
	}
	return false
}

// IsFakeOrUnusableEndpointIP returns true for loopback, link-local,
// 169.254.0.0/16, 198.18.0.0/15, and fdfe:dcba::/32 addresses.
func IsFakeOrUnusableEndpointIP(ip net.IP) bool {
	if ip == nil || ip.IsUnspecified() || ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() {
		return true
	}
	if ip4 := ip.To4(); ip4 != nil {
		return linkLocalV4.Contains(ip4) || fakeIPv4Net.Contains(ip4)
	}
	if ip16 := ip.To16(); ip16 != nil && (ip16[0]&0xFE) == 0xFC {
		return true
	}
	return fakeIPv6Net.Contains(ip) || teredoV6Net.Contains(ip)
}

// PhysicalIPv6Binding describes a physical network adapter's public IPv6 address and interface index.
type PhysicalIPv6Binding struct {
	IP      net.IP
	IfIndex uint32
	Name    string
}

// IsGlobalUnicastPhysicalIPv6 reports whether ip is a global unicast 2000::/3 IPv6 address
// suitable for inbound P2P/hub listening (excluding link-local, ULA fc00::/7, Teredo, and fake-IPs).
func IsGlobalUnicastPhysicalIPv6(ip net.IP) bool {
	if ip == nil || ip.To4() != nil || IsFakeOrUnusableEndpointIP(ip) {
		return false
	}
	ip16 := ip.To16()
	if ip16 == nil {
		return false
	}
	return (ip16[0] & 0xE0) == 0x20
}

// isLocalOrVirtualLANIP returns true if ip is loopback or belongs to any
// non-TUN local interface subnet (including LAN, Radmin VPN, Tailscale, ZeroTier).
func isLocalOrVirtualLANIP(ip net.IP) bool {
	if ip == nil {
		return false
	}
	if ip.IsLoopback() {
		return true
	}
	ifaces, err := net.Interfaces()
	if err != nil {
		return false
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		ips := make([]net.IP, 0, len(addrs))
		nets := make([]*net.IPNet, 0, len(addrs))
		for _, a := range addrs {
			if ipNet, ok := a.(*net.IPNet); ok {
				ips = append(ips, ipNet.IP)
				nets = append(nets, ipNet)
			}
		}
		if IsProxyTunInterface(iface.Name, ips) {
			continue
		}
		for _, ipNet := range nets {
			if ipNet.Contains(ip) {
				return true
			}
		}
	}
	return false
}
