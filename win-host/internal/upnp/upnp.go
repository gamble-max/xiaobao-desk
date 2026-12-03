package upnp

import (
	"bytes"
	"context"
	"encoding/xml"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	ssdpAddr        = "239.255.255.250:1900"
	ssdpTimeout     = 2 * time.Second
	refreshInterval = 25 * time.Minute
	leaseDuration   = 3600
	mappingDesc     = "XiaobaoDesk P2P"
)

var serviceTypes = []string{
	"urn:schemas-upnp-org:service:WANIPConnection:1",
	"urn:schemas-upnp-org:service:WANPPPConnection:1",
}

var (
	epMu           sync.RWMutex
	mappedEndpoint string
)

// MappedEndpoint returns "<extIP>:<port>" when an external IPv4 has been obtained via UPnP IGD,
// or an empty string otherwise.
func MappedEndpoint() string {
	epMu.RLock()
	defer epMu.RUnlock()
	return mappedEndpoint
}

func setMappedEndpoint(ep string) {
	epMu.Lock()
	mappedEndpoint = ep
	epMu.Unlock()
}

// StartAutoMapper performs an initial UPnP IGD discovery + TCP/UDP port mapping on port,
// and refreshes the mapping every 25 minutes until ctx is canceled.
func StartAutoMapper(ctx context.Context, port int) {
	if port <= 0 {
		return
	}
	go func() {
		mapOnce(ctx, port)

		ticker := time.NewTicker(refreshInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				mapOnce(ctx, port)
			}
		}
	}()
}

func mapOnce(ctx context.Context, port int) {
	locURL, svcType, err := discoverIGD(ctx)
	if err != nil {
		log.Printf("[upnp] discovery skipped/failed: %v", err)
		return
	}

	ctrlURL, err := fetchControlURL(ctx, locURL, svcType)
	if err != nil {
		log.Printf("[upnp] fetch control URL failed (%s): %v", locURL, err)
		return
	}

	localIP, err := outboundIPForURL(ctrlURL)
	if err != nil {
		log.Printf("[upnp] determine local IP failed: %v", err)
		return
	}

	for _, proto := range []string{"TCP", "UDP"} {
		if err := addPortMapping(ctx, ctrlURL, svcType, proto, port, localIP); err != nil {
			log.Printf("[upnp] AddPortMapping(%s %d -> %s:%d) failed: %v", proto, port, localIP, port, err)
		} else {
			log.Printf("[upnp] mapped %s %d -> %s:%d (lease=%ds)", proto, port, localIP, port, leaseDuration)
		}
	}

	extIP, err := getExternalIPAddress(ctx, ctrlURL, svcType)
	if err != nil {
		log.Printf("[upnp] GetExternalIPAddress failed: %v", err)
		return
	}
	ip := net.ParseIP(strings.TrimSpace(extIP))
	if ip == nil || ip.To4() == nil || ip.IsUnspecified() {
		log.Printf("[upnp] ignoring non-IPv4 external address: %q", extIP)
		return
	}
	ep := net.JoinHostPort(ip.To4().String(), strconv.Itoa(port))
	setMappedEndpoint(ep)
	log.Printf("[upnp] external endpoint: %s", ep)
}

func discoverIGD(ctx context.Context) (string, string, error) {
	conn, err := net.ListenPacket("udp4", ":0")
	if err != nil {
		return "", "", err
	}
	defer conn.Close()

	dst, err := net.ResolveUDPAddr("udp4", ssdpAddr)
	if err != nil {
		return "", "", err
	}

	for _, st := range serviceTypes {
		req := fmt.Sprintf(
			"M-SEARCH * HTTP/1.1\r\nHOST: %s\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: %s\r\n\r\n",
			ssdpAddr, st,
		)
		_, _ = conn.WriteTo([]byte(req), dst)
	}

	deadline := time.Now().Add(ssdpTimeout)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	_ = conn.SetReadDeadline(deadline)

	buf := make([]byte, 4096)
	for {
		if ctx.Err() != nil {
			return "", "", ctx.Err()
		}
		n, _, err := conn.ReadFrom(buf)
		if err != nil {
			return "", "", err
		}
		loc, st := parseSSDPResponse(string(buf[:n]))
		if loc != "" {
			if st == "" {
				st = serviceTypes[0]
			}
			return loc, st, nil
		}
	}
}

func parseSSDPResponse(resp string) (location, st string) {
	lines := strings.Split(resp, "\r\n")
	for _, line := range lines {
		colon := strings.IndexByte(line, ':')
		if colon <= 0 {
			continue
		}
		k := strings.ToUpper(strings.TrimSpace(line[:colon]))
		v := strings.TrimSpace(line[colon+1:])
		switch k {
		case "LOCATION":
			location = v
		case "ST":
			st = v
		}
	}
	return location, st
}

type upnpRootDesc struct {
	Device upnpDevice `xml:"device"`
}

type upnpDevice struct {
	ServiceList []upnpService `xml:"serviceList>service"`
	DeviceList  []upnpDevice  `xml:"deviceList>device"`
}

type upnpService struct {
	ServiceType string `xml:"serviceType"`
	ControlURL  string `xml:"controlURL"`
}

func (d *upnpDevice) findControlURL(preferredType string) (string, string) {
	for _, s := range d.ServiceList {
		if s.ServiceType == preferredType && s.ControlURL != "" {
			return s.ControlURL, s.ServiceType
		}
	}
	for _, s := range d.ServiceList {
		for _, allowed := range serviceTypes {
			if s.ServiceType == allowed && s.ControlURL != "" {
				return s.ControlURL, s.ServiceType
			}
		}
	}
	for i := range d.DeviceList {
		if u, st := d.DeviceList[i].findControlURL(preferredType); u != "" {
			return u, st
		}
	}
	return "", ""
}

func fetchControlURL(ctx context.Context, locationURL, preferredType string) (string, error) {
	base, err := url.Parse(locationURL)
	if err != nil {
		return "", err
	}
	reqCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()

	req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, base.String(), nil)
	if err != nil {
		return "", err
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()

	body, err := io.ReadAll(io.LimitReader(resp.Body, 512*1024))
	if err != nil {
		return "", err
	}

	var desc upnpRootDesc
	if err := xml.Unmarshal(body, &desc); err != nil {
		return "", err
	}

	ctrlPath, _ := desc.Device.findControlURL(preferredType)
	if ctrlPath == "" {
		return "", fmt.Errorf("no WANIPConnection/WANPPPConnection service in device description")
	}
	ref, err := url.Parse(ctrlPath)
	if err != nil {
		return "", err
	}
	return base.ResolveReference(ref).String(), nil
}

func outboundIPForURL(rawURL string) (string, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return "", err
	}
	host := u.Hostname()
	port := u.Port()
	if port == "" {
		port = "80"
	}
	conn, err := net.DialTimeout("udp4", net.JoinHostPort(host, port), 2*time.Second)
	if err != nil {
		return "", err
	}
	defer conn.Close()
	ua, ok := conn.LocalAddr().(*net.UDPAddr)
	if !ok || ua.IP.To4() == nil {
		return "", fmt.Errorf("unexpected local addr %v", conn.LocalAddr())
	}
	return ua.IP.To4().String(), nil
}

func soapPost(ctx context.Context, controlURL, serviceType, action, bodyXML string) ([]byte, error) {
	envelope := fmt.Sprintf(
		`<?xml version="1.0" encoding="utf-8"?>`+
			`<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">`+
			`<s:Body>%s</s:Body>`+
			`</s:Envelope>`,
		bodyXML,
	)

	reqCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()

	req, err := http.NewRequestWithContext(reqCtx, http.MethodPost, controlURL, bytes.NewBufferString(envelope))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", `text/xml; charset="utf-8"`)
	req.Header.Set("SOAPAction", fmt.Sprintf(`"%s#%s"`, serviceType, action))

	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	respBody, err := io.ReadAll(io.LimitReader(resp.Body, 128*1024))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return respBody, fmt.Errorf("SOAP %s HTTP %d", action, resp.StatusCode)
	}
	return respBody, nil
}

func addPortMapping(ctx context.Context, controlURL, serviceType, proto string, port int, localIP string) error {
	body := fmt.Sprintf(
		`<u:AddPortMapping xmlns:u="%s">`+
			`<NewRemoteHost></NewRemoteHost>`+
			`<NewExternalPort>%d</NewExternalPort>`+
			`<NewProtocol>%s</NewProtocol>`+
			`<NewInternalPort>%d</NewInternalPort>`+
			`<NewInternalClient>%s</NewInternalClient>`+
			`<NewEnabled>1</NewEnabled>`+
			`<NewPortMappingDescription>%s</NewPortMappingDescription>`+
			`<NewLeaseDuration>%d</NewLeaseDuration>`+
			`</u:AddPortMapping>`,
		serviceType, port, proto, port, localIP, mappingDesc, leaseDuration,
	)
	_, err := soapPost(ctx, controlURL, serviceType, "AddPortMapping", body)
	return err
}

func getExternalIPAddress(ctx context.Context, controlURL, serviceType string) (string, error) {
	body := fmt.Sprintf(`<u:GetExternalIPAddress xmlns:u="%s"></u:GetExternalIPAddress>`, serviceType)
	respBody, err := soapPost(ctx, controlURL, serviceType, "GetExternalIPAddress", body)
	if err != nil {
		return "", err
	}
	var parsed struct {
		Body struct {
			Resp struct {
				ExternalIP string `xml:"NewExternalIPAddress"`
			} `xml:"GetExternalIPAddressResponse"`
		} `xml:"Body"`
	}
	if err := xml.Unmarshal(respBody, &parsed); err != nil {
		return "", err
	}
	return parsed.Body.Resp.ExternalIP, nil
}
