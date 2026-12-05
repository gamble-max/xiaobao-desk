//go:build windows

package netbind

import (
	"context"
	"errors"
	"math/bits"
	"net"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

const (
	gaaFlagIncludeGateways = 0x0080
	ifOperStatusUp         = 1
	ifTypeLoopback         = 24
	ifTypeTunnel           = 131
	ipUnicastIfOpt         = 31
	ipv6UnicastIfOpt       = 31
)

var (
	modIphlpapi          = syscall.NewLazyDLL("iphlpapi.dll")
	procGetAdaptersAddrs = modIphlpapi.NewProc("GetAdaptersAddresses")
	directDNSServers     = []string{"223.5.5.5:53", "119.29.29.29:53", "1.1.1.1:53"}
	_, cgnatV4Net, _     = net.ParseCIDR("100.64.0.0/10")
)

func isCGNATIP(ip net.IP) bool {
	if ip == nil {
		return false
	}
	if ip4 := ip.To4(); ip4 != nil {
		return cgnatV4Net.Contains(ip4)
	}
	return false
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

type unicastAddrInfo struct {
	ip       net.IP
	isRandom bool
}

func extractUnicastInfos(first *ipAdapterUnicastAddress) []unicastAddrInfo {
	var infos []unicastAddrInfo
	for cur := first; cur != nil; cur = cur.Next {
		sa := cur.Address.Sockaddr
		if sa == nil {
			continue
		}
		isRand := cur.SuffixOrigin == 5 // IpSuffixOriginRandom
		switch sa.Addr.Family {
		case syscall.AF_INET:
			in4 := (*syscall.RawSockaddrInet4)(unsafe.Pointer(sa))
			ip := make(net.IP, net.IPv4len)
			copy(ip, in4.Addr[:])
			infos = append(infos, unicastAddrInfo{ip: ip, isRandom: isRand})
		case syscall.AF_INET6:
			in6 := (*syscall.RawSockaddrInet6)(unsafe.Pointer(sa))
			ip := make(net.IP, net.IPv6len)
			copy(ip, in6.Addr[:])
			infos = append(infos, unicastAddrInfo{ip: ip, isRandom: isRand})
		}
	}
	return infos
}

func extractUnicastIPs(first *ipAdapterUnicastAddress) []net.IP {
	infos := extractUnicastInfos(first)
	ips := make([]net.IP, len(infos))
	for i, info := range infos {
		ips[i] = info.ip
	}
	return ips
}

// findActivePhysicalAdapter queries Windows GetAdaptersAddresses with GAA_FLAG_INCLUDE_GATEWAYS
// and returns (ifIndex4, ifIndex6, physIP4, physIP6) of the active physical adapter with a default gateway.
func findActivePhysicalAdapter() (uint32, uint32, net.IP, net.IP) {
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
			return 0, 0, nil, nil
		}

		var bestIf4, bestIf6 uint32
		var bestIP4, bestIP6 net.IP
		var bestScore int
		for cur := (*ipAdapterAddresses)(unsafe.Pointer(&buf[0])); cur != nil; cur = cur.Next {
			if cur.OperStatus != ifOperStatusUp {
				continue
			}
			if cur.IfType == ifTypeLoopback || cur.IfType == ifTypeTunnel {
				continue
			}
			if cur.FirstGatewayAddress == 0 {
				continue
			}
			friendly := utf16PtrToString(cur.FriendlyName)
			desc := utf16PtrToString(cur.Description)
			infos := extractUnicastInfos(cur.FirstUnicastAddress)
			ips := make([]net.IP, len(infos))
			for i, info := range infos {
				ips[i] = info.ip
			}
			if IsProxyTunInterface(friendly, ips) || IsProxyTunInterface(desc, nil) {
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
			// Score physical WAN adapters highest (Ethernet / Wi-Fi)
			score := 10
			if cur.IfType == 6 || cur.IfType == 71 { // Ethernet or Wi-Fi
				score += 20
			}
			if strings.Contains(lowerDesc, "virtual") {
				score -= 10
			}
			if score > bestScore {
				bestScore = score
				if cur.IfIndex != 0 {
					bestIf4 = cur.IfIndex
				}
				if cur.Ipv6IfIndex != 0 {
					bestIf6 = cur.Ipv6IfIndex
				}
				bestIP4 = nil
				bestIP6 = nil
				var fallbackRandomIP6 net.IP
				for _, info := range infos {
					ip := info.ip
					if ip4 := ip.To4(); ip4 != nil && !ip4.IsLoopback() && !ip4.IsLinkLocalUnicast() {
						if bestIP4 == nil {
							bestIP4 = ip4
						}
					} else if IsGlobalUnicastPhysicalIPv6(ip) {
						if !info.isRandom {
							if bestIP6 == nil {
								bestIP6 = ip
							}
						} else if fallbackRandomIP6 == nil {
							fallbackRandomIP6 = ip
						}
					}
				}
				if bestIP6 == nil {
					bestIP6 = fallbackRandomIP6
				}
			}
		}
		return bestIf4, bestIf6, bestIP4, bestIP6
	}
	return 0, 0, nil, nil
}

func makeBindControl(ifIndex4, ifIndex6 uint32) func(network, address string, c syscall.RawConn) error {
	return func(network, address string, c syscall.RawConn) error {
		var sockErr error
		err := c.Control(func(fd uintptr) {
			isV6 := false
			if host, _, err := net.SplitHostPort(address); err == nil {
				if ip := net.ParseIP(host); ip != nil && ip.To4() == nil {
					isV6 = true
				}
			}
			if network == "tcp6" || network == "udp6" {
				isV6 = true
			}
			if isV6 {
				if ifIndex6 != 0 {
					sockErr = syscall.SetsockoptInt(syscall.Handle(fd), syscall.IPPROTO_IPV6, ipv6UnicastIfOpt, int(ifIndex6))
				}
			} else {
				if ifIndex4 != 0 {
					val := bits.ReverseBytes32(ifIndex4)
					sockErr = syscall.SetsockoptInt(syscall.Handle(fd), syscall.IPPROTO_IP, ipUnicastIfOpt, int(val))
				}
			}
		})
		if err != nil {
			return err
		}
		return sockErr
	}
}

func resolveDirectDNS(ctx context.Context, host string, ifIndex4 uint32, physIP4 net.IP) []net.IP {
	for _, dnsAddr := range directDNSServers {
		dnsCtx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
		r := &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
				d := &net.Dialer{Timeout: 1200 * time.Millisecond}
				if physIP4 != nil {
					d.LocalAddr = &net.UDPAddr{IP: physIP4}
				}
				if ifIndex4 != 0 {
					d.Control = makeBindControl(ifIndex4, 0)
				}
				return d.DialContext(ctx, "udp4", dnsAddr)
			},
		}
		addrs, err := r.LookupIPAddr(dnsCtx, host)
		cancel()
		if err == nil && len(addrs) > 0 {
			ips := make([]net.IP, 0, len(addrs))
			for _, a := range addrs {
				if !IsFakeOrUnusableEndpointIP(a.IP) {
					ips = append(ips, a.IP)
				}
			}
			if len(ips) > 0 {
				return ips
			}
		}
	}
	return nil
}

func resolveTargetAddress(ctx context.Context, address string, ifIndex4 uint32, physIP4 net.IP) (string, net.IP, error) {
	host, port, err := net.SplitHostPort(address)
	if err != nil {
		return address, nil, err
	}
	if ip := net.ParseIP(host); ip != nil {
		return address, ip, nil
	}
	// Domain name: resolve via direct DNS bound to physical NIC first to bypass proxy fake-IP DNS.
	if ips := resolveDirectDNS(ctx, host, ifIndex4, physIP4); len(ips) > 0 {
		return net.JoinHostPort(ips[0].String(), port), ips[0], nil
	}
	// Fallback to system resolver with bounded timeout; if it returns fake-IP (198.18.0.0/15), ignore fake-IP.
	sysCtx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	sysIPs, err := net.DefaultResolver.LookupIPAddr(sysCtx, host)
	cancel()
	if err == nil && len(sysIPs) > 0 {
		for _, a := range sysIPs {
			if !fakeIPv4Net.Contains(a.IP.To4()) && !fakeIPv6Net.Contains(a.IP) {
				return net.JoinHostPort(a.IP.String(), port), a.IP, nil
			}
		}
	}
	return address, nil, nil
}

func physicalLocalAddr(network string, targetIP net.IP, physIP4, physIP6 net.IP) net.Addr {
	isUDP := strings.HasPrefix(network, "udp")
	isV6 := strings.HasSuffix(network, "6") || (targetIP != nil && targetIP.To4() == nil)
	if isV6 {
		if physIP6 == nil {
			return nil
		}
		if isUDP {
			return &net.UDPAddr{IP: physIP6}
		}
		return &net.TCPAddr{IP: physIP6}
	}
	if physIP4 == nil {
		return nil
	}
	if isUDP {
		return &net.UDPAddr{IP: physIP4}
	}
	return &net.TCPAddr{IP: physIP4}
}

// DialContext dials network/address, binding outbound sockets to the active physical NIC
// when the destination is external (bypassing proxy TUN adapters) and falling back to
// standard net.Dialer on failure or for local/virtual-LAN targets.
func DialContext(ctx context.Context, network, address string, timeout time.Duration) (net.Conn, error) {
	if timeout <= 0 {
		timeout = 10 * time.Second
	}
	ifIndex4, ifIndex6, physIP4, physIP6 := findActivePhysicalAdapter()
	dnsCtx, dnsCancel := context.WithTimeout(ctx, 3*time.Second)
	targetAddr, targetIP, _ := resolveTargetAddress(dnsCtx, address, ifIndex4, physIP4)
	dnsCancel()

	if targetIP != nil && isLocalOrVirtualLANIP(targetIP) {
		d := &net.Dialer{Timeout: timeout}
		return d.DialContext(ctx, network, targetAddr)
	}

	if physIP4 != nil || physIP6 != nil || ifIndex4 != 0 || ifIndex6 != 0 {
		boundTimeout := timeout / 2
		if boundTimeout < 4*time.Second {
			boundTimeout = 4 * time.Second
		}
		boundCtx, boundCancel := context.WithTimeout(ctx, boundTimeout)
		d := &net.Dialer{
			Timeout:   boundTimeout,
			LocalAddr: physicalLocalAddr(network, targetIP, physIP4, physIP6),
			Control:   makeBindControl(ifIndex4, ifIndex6),
		}
		conn, err := d.DialContext(boundCtx, network, targetAddr)
		boundCancel()
		if err == nil {
			return conn, nil
		}
	}

	// Fallback to standard net.Dialer with fresh timeout
	fbCtx, fbCancel := context.WithTimeout(ctx, timeout)
	defer fbCancel()
	d := &net.Dialer{Timeout: timeout}
	conn, err := d.DialContext(fbCtx, network, targetAddr)
	if err == nil {
		return conn, nil
	}
	if targetAddr != address {
		if conn2, err2 := d.DialContext(fbCtx, network, address); err2 == nil {
			return conn2, nil
		}
	}
	return nil, err
}

// FindPhysicalIPs returns (ifIndex4, ifIndex6, physIP4, physIP6) of the active physical WAN adapter.
func FindPhysicalIPs() (uint32, uint32, net.IP, net.IP) {
	return findActivePhysicalAdapter()
}

// ListPhysicalPublicIPv6Bindings enumerates active physical WAN adapters' global unicast IPv6
// addresses along with each adapter's Windows IPv6 interface index (skipping TUN/VM adapters).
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
			if cur.OperStatus != ifOperStatusUp {
				continue
			}
			if cur.IfType == ifTypeLoopback || cur.IfType == ifTypeTunnel {
				continue
			}
			if cur.FirstGatewayAddress == 0 || cur.Ipv6IfIndex == 0 {
				continue
			}
			friendly := utf16PtrToString(cur.FriendlyName)
			desc := utf16PtrToString(cur.Description)
			ips := extractUnicastIPs(cur.FirstUnicastAddress)
			if IsProxyTunInterface(friendly, ips) || IsProxyTunInterface(desc, nil) {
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
			for _, ip := range ips {
				if !IsGlobalUnicastPhysicalIPv6(ip) {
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

// ListenPhysicalIPv6TCP opens a TCPv6 listener on [ip]:port with IPV6_UNICAST_IF pinned to ifIndex
// so inbound SYN-ACK and stream traffic bypasses Wintun IPv6 default routes.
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

// ListenReuseTCP opens a TCP listener with SO_REUSEADDR enabled on address.
func ListenReuseTCP(ctx context.Context, network, address string) (net.Listener, error) {
	lc := net.ListenConfig{
		Control: func(network, address string, c syscall.RawConn) error {
			var sockErr error
			if err := c.Control(func(fd uintptr) {
				sockErr = syscall.SetsockoptInt(syscall.Handle(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
			}); err != nil {
				return err
			}
			return sockErr
		},
	}
	return lc.Listen(ctx, network, address)
}

// ReserveEphemeralTCPPort reserves an ephemeral TCP port on ip with SO_REUSEADDR enabled
// and immediately closes the reservation socket so simultaneous-open dialers can bind it.
func ReserveEphemeralTCPPort(ip net.IP) (int, error) {
	if ip == nil {
		return 0, errors.New("nil ip")
	}
	network := "tcp4"
	if ip.To4() == nil {
		network = "tcp6"
	}
	lc := net.ListenConfig{
		Control: func(network, address string, c syscall.RawConn) error {
			var sockErr error
			if err := c.Control(func(fd uintptr) {
				sockErr = syscall.SetsockoptInt(syscall.Handle(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
			}); err != nil {
				return err
			}
			return sockErr
		},
	}
	ln, err := lc.Listen(context.Background(), network, net.JoinHostPort(ip.String(), "0"))
	if err != nil {
		return 0, err
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	return port, nil
}

// DialSimultaneousTCP dials remoteAddr from localAddr with SO_REUSEADDR and physical NIC binding
// so bidirectional simultaneous TCP open can traverse stateful firewalls.
func DialSimultaneousTCP(ctx context.Context, localAddr *net.TCPAddr, remoteAddr string, timeout time.Duration) (net.Conn, error) {
	if timeout <= 0 {
		timeout = 500 * time.Millisecond
	}
	var dstIP net.IP
	if host, _, err := net.SplitHostPort(remoteAddr); err == nil {
		dstIP = net.ParseIP(host)
	}
	skipUnicastIf := (localAddr == nil || localAddr.Port == 0) && dstIP != nil &&
		(dstIP.IsPrivate() || dstIP.IsLinkLocalUnicast() || isCGNATIP(dstIP) || isLocalOrVirtualLANIP(dstIP))

	var ifIndex4, ifIndex6 uint32
	if !skipUnicastIf {
		ifIndex4, ifIndex6, _, _ = findActivePhysicalAdapter()
	}
	dialCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	d := &net.Dialer{
		Timeout:   timeout,
		LocalAddr: localAddr,
		Control: func(network, address string, c syscall.RawConn) error {
			var sockErr error
			if err := c.Control(func(fd uintptr) {
				if err := syscall.SetsockoptInt(syscall.Handle(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1); err != nil {
					sockErr = err
					return
				}
				isV6 := network == "tcp6" || (localAddr != nil && localAddr.IP != nil && localAddr.IP.To4() == nil)
				if isV6 {
					if ifIndex6 != 0 {
						sockErr = syscall.SetsockoptInt(syscall.Handle(fd), syscall.IPPROTO_IPV6, ipv6UnicastIfOpt, int(ifIndex6))
					}
				} else if ifIndex4 != 0 {
					val := bits.ReverseBytes32(ifIndex4)
					sockErr = syscall.SetsockoptInt(syscall.Handle(fd), syscall.IPPROTO_IP, ipUnicastIfOpt, int(val))
				}
			}); err != nil {
				return err
			}
			return sockErr
		},
	}
	network := "tcp4"
	if localAddr != nil && localAddr.IP != nil && localAddr.IP.To4() == nil {
		network = "tcp6"
	}
	return d.DialContext(dialCtx, network, remoteAddr)
}

// DialUDP dials a UDP socket to address, binding to the active physical NIC for external
// targets and falling back to standard net.Dialer on failure or local/virtual-LAN targets.
func DialUDP(ctx context.Context, address string, timeout time.Duration) (*net.UDPConn, error) {
	conn, err := DialContext(ctx, "udp", address, timeout)
	if err != nil {
		return nil, err
	}
	uc, ok := conn.(*net.UDPConn)
	if !ok {
		_ = conn.Close()
		return nil, errors.New("netbind: expected *net.UDPConn")
	}
	return uc, nil
}
