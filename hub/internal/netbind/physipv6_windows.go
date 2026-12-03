//go:build windows

package netbind

import (
	"context"
	"errors"
	"net"
	"strconv"
	"strings"
	"syscall"
	"unsafe"
)

const (
	gaaFlagIncludeGateways = 0x0080
	ifOperStatusUp         = 1
	ifTypeLoopback         = 24
	ifTypeTunnel           = 131
	ipv6UnicastIfOpt       = 31
)

var (
	modIphlpapi          = syscall.NewLazyDLL("iphlpapi.dll")
	procGetAdaptersAddrs = modIphlpapi.NewProc("GetAdaptersAddresses")
	_, fakeIPv6Net, _    = net.ParseCIDR("fdfe:dcba::/32")
	_, teredoV6Net, _    = net.ParseCIDR("2001:0000::/32")
)

var proxyTunKeywords = []string{
	"mihomo", "clash", "meta", "sing-box", "singbox", "wintun",
	"nekoray", "nekobox", "v2ray", "xray", "hiddify", "karing",
	"flclash", "utun", "outline", "warp",
}

// PhysicalIPv6Binding describes a physical WAN adapter's public IPv6 address and interface index.
type PhysicalIPv6Binding struct {
	IP      net.IP
	IfIndex uint32
	Name    string
}

type socketAddress struct {
	Sockaddr       *syscall.RawSockaddrAny
	SockaddrLength int32
}

type ipAdapterUnicastAddress struct {
	Length             uint32
	Flags              uint32
	Next               *ipAdapterUnicastAddress
	Address            socketAddress
	PrefixOrigin       int32
	SuffixOrigin       int32
	DadState           int32
	ValidLifetime      uint32
	PreferredLifetime  uint32
	LeaseLifetime      uint32
	OnLinkPrefixLength uint8
}

type ipAdapterAddresses struct {
	Length                 uint32
	IfIndex                uint32
	Next                   *ipAdapterAddresses
	AdapterName            *byte
	FirstUnicastAddress    *ipAdapterUnicastAddress
	FirstAnycastAddress    uintptr
	FirstMulticastAddress  uintptr
	FirstDnsServerAddress  uintptr
	DnsSuffix              *uint16
	Description            *uint16
	FriendlyName           *uint16
	PhysicalAddress        [8]byte
	PhysicalAddressLength  uint32
	Flags                  uint32
	Mtu                    uint32
	IfType                 uint32
	OperStatus             uint32
	Ipv6IfIndex            uint32
	ZoneIndices            [16]uint32
	FirstPrefix            uintptr
	TransmitLinkSpeed      uint64
	ReceiveLinkSpeed       uint64
	FirstWinsServerAddress uintptr
	FirstGatewayAddress    uintptr
}

func utf16PtrToString(p *uint16) string {
	if p == nil {
		return ""
	}
	var n int
	for ptr := p; *ptr != 0; ptr = (*uint16)(unsafe.Add(unsafe.Pointer(ptr), 2)) {
		n++
		if n > 1024 {
			break
		}
	}
	if n == 0 {
		return ""
	}
	return syscall.UTF16ToString(unsafe.Slice(p, n))
}

func extractUnicastIPv6s(first *ipAdapterUnicastAddress) []net.IP {
	var ips []net.IP
	for cur := first; cur != nil; cur = cur.Next {
		sa := cur.Address.Sockaddr
		if sa == nil || sa.Addr.Family != syscall.AF_INET6 {
			continue
		}
		in6 := (*syscall.RawSockaddrInet6)(unsafe.Pointer(sa))
		ip := make(net.IP, net.IPv6len)
		copy(ip, in6.Addr[:])
		ips = append(ips, ip)
	}
	return ips
}

func isProxyTunText(s string) bool {
	lower := strings.ToLower(s)
	for _, kw := range proxyTunKeywords {
		if strings.Contains(lower, kw) {
			return true
		}
	}
	return false
}

func isGlobalUnicastPhysicalIPv6(ip net.IP) bool {
	if ip == nil || ip.To4() != nil || ip.IsUnspecified() || ip.IsLoopback() ||
		ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() {
		return false
	}
	if fakeIPv6Net.Contains(ip) || teredoV6Net.Contains(ip) {
		return false
	}
	ip16 := ip.To16()
	return ip16 != nil && (ip16[0]&0xE0) == 0x20
}

// ListPhysicalPublicIPv6Bindings enumerates active physical WAN adapters' public IPv6
// addresses along with each adapter's Windows IPv6 interface index (excluding TUN/VM adapters).
func ListPhysicalPublicIPv6Bindings() []PhysicalIPv6Binding {
	size := uint32(16 * 1024)
	for attempt := 0; attempt < 3; attempt++ {
		buf := make([]byte, size)
		r1, _, _ := procGetAdaptersAddrs.Call(
			uintptr(syscall.AF_UNSPEC),
			uintptr(gaaFlagIncludeGateways),
			0,
			uintptr(unsafe.Pointer(&buf[0])),
			uintptr(unsafe.Pointer(&size)),
		)
		if r1 == uintptr(syscall.ERROR_BUFFER_OVERFLOW) {
			continue
		}
		if r1 != 0 {
			return nil
		}

		var out []PhysicalIPv6Binding
		seen := make(map[string]struct{})
		for cur := (*ipAdapterAddresses)(unsafe.Pointer(&buf[0])); cur != nil; cur = cur.Next {
			if cur.OperStatus != ifOperStatusUp || cur.IfType == ifTypeLoopback || cur.IfType == ifTypeTunnel {
				continue
			}
			if cur.FirstGatewayAddress == 0 || cur.Ipv6IfIndex == 0 {
				continue
			}
			friendly := utf16PtrToString(cur.FriendlyName)
			desc := utf16PtrToString(cur.Description)
			if isProxyTunText(friendly) || isProxyTunText(desc) {
				continue
			}
			lowerDesc := strings.ToLower(friendly + " " + desc)
			if strings.Contains(lowerDesc, "radmin") || strings.Contains(lowerDesc, "hyper-v") ||
				strings.Contains(lowerDesc, "vethernet") || strings.Contains(lowerDesc, "vmware") ||
				strings.Contains(lowerDesc, "virtualbox") || strings.Contains(lowerDesc, "tailscale") ||
				strings.Contains(lowerDesc, "zerotier") || strings.Contains(lowerDesc, "hamachi") ||
				strings.Contains(lowerDesc, "teredo") || strings.Contains(lowerDesc, "wi-fi direct") {
				continue
			}
			for _, ip := range extractUnicastIPv6s(cur.FirstUnicastAddress) {
				if !isGlobalUnicastPhysicalIPv6(ip) {
					continue
				}
				key := ip.String()
				if _, dup := seen[key]; dup {
					continue
				}
				seen[key] = struct{}{}
				out = append(out, PhysicalIPv6Binding{
					IP:      ip,
					IfIndex: cur.Ipv6IfIndex,
					Name:    friendly,
				})
			}
		}
		return out
	}
	return nil
}

func makeIPv6ListenControl(ifIndex uint32) func(network, address string, c syscall.RawConn) error {
	return func(network, address string, c syscall.RawConn) error {
		var sockErr error
		if err := c.Control(func(fd uintptr) {
			_ = syscall.SetsockoptInt(syscall.Handle(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
			if ifIndex != 0 {
				sockErr = syscall.SetsockoptInt(syscall.Handle(fd), syscall.IPPROTO_IPV6, ipv6UnicastIfOpt, int(ifIndex))
			}
		}); err != nil {
			return err
		}
		return sockErr
	}
}

// ListenPhysicalIPv6TCP opens a TCPv6 listener on [ip]:port with IPV6_UNICAST_IF pinned to ifIndex.
func ListenPhysicalIPv6TCP(ctx context.Context, ip net.IP, port int, ifIndex uint32) (net.Listener, error) {
	lc := net.ListenConfig{
		Control: makeIPv6ListenControl(ifIndex),
	}
	return lc.Listen(ctx, "tcp6", net.JoinHostPort(ip.String(), strconv.Itoa(port)))
}

// ListenPhysicalIPv6UDP opens a UDPv6 socket on [ip]:port with IPV6_UNICAST_IF pinned to ifIndex.
func ListenPhysicalIPv6UDP(ctx context.Context, ip net.IP, port int, ifIndex uint32) (*net.UDPConn, error) {
	lc := net.ListenConfig{
		Control: makeIPv6ListenControl(ifIndex),
	}
	pc, err := lc.ListenPacket(ctx, "udp6", net.JoinHostPort(ip.String(), strconv.Itoa(port)))
	if err != nil {
		return nil, err
	}
	uc, ok := pc.(*net.UDPConn)
	if !ok {
		_ = pc.Close()
		return nil, errors.New("netbind: expected *net.UDPConn")
	}
	return uc, nil
}
