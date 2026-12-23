package certgen

import (
	"fmt"
	"net"
	"strings"
)

// Hosts that are always added to the server certificate SANs so a local agent
// can reach the server without knowing the public address.
var defaultSANs = []string{"127.0.0.1", "::1", "localhost"}

// NormalizeHosts splits --host values into DNS names and IP addresses and
// appends the default loopback SANs (127.0.0.1, ::1, localhost), removing
// duplicates. IPv6 addresses may be passed with or without brackets.
func NormalizeHosts(hosts []string) (dnsNames []string, ips []net.IP, err error) {
	if len(hosts) == 0 {
		return nil, nil, fmt.Errorf("certgen: at least one host is required")
	}
	seenDNS := map[string]bool{}
	seenIP := map[string]bool{}
	add := func(h string) error {
		if ip := net.ParseIP(h); ip != nil {
			key := ip.String()
			if !seenIP[key] {
				seenIP[key] = true
				ips = append(ips, ip)
			}
			return nil
		}
		name := strings.ToLower(strings.TrimSuffix(h, "."))
		if err := validateDNSName(name); err != nil {
			return fmt.Errorf("certgen: invalid host %q: %w", h, err)
		}
		if !seenDNS[name] {
			seenDNS[name] = true
			dnsNames = append(dnsNames, name)
		}
		return nil
	}
	for _, raw := range hosts {
		h := strings.TrimSpace(raw)
		if strings.HasPrefix(h, "[") && strings.HasSuffix(h, "]") {
			h = strings.TrimSuffix(strings.TrimPrefix(h, "["), "]")
		}
		if h == "" {
			return nil, nil, fmt.Errorf("certgen: empty host value")
		}
		if err := add(h); err != nil {
			return nil, nil, err
		}
	}
	for _, h := range defaultSANs {
		if err := add(h); err != nil {
			return nil, nil, err
		}
	}
	return dnsNames, ips, nil
}

func validateDNSName(name string) error {
	if name == "" || len(name) > 253 {
		return fmt.Errorf("bad length")
	}
	for _, label := range strings.Split(name, ".") {
		if len(label) == 0 || len(label) > 63 {
			return fmt.Errorf("bad label length")
		}
		if label[0] == '-' || label[len(label)-1] == '-' {
			return fmt.Errorf("label starts or ends with '-'")
		}
		for i := 0; i < len(label); i++ {
			c := label[i]
			if (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' {
				continue
			}
			return fmt.Errorf("invalid character %q", c)
		}
	}
	return nil
}
