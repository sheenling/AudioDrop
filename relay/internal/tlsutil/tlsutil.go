// Package tlsutil builds the TLS configurations shared by the relay server
// and the Go client: TLS 1.2 minimum, AEAD-only TLS 1.2 cipher suites, TLS 1.3
// defaults, no ALPN and no client certificates.
package tlsutil

import (
	"crypto/tls"
	"crypto/x509"
	"fmt"
)

// AEADOnlyCipherSuites lists the TLS 1.2 cipher suites allowed for ARP/1.
// TLS 1.3 suites are not configurable in Go and are all AEAD.
func AEADOnlyCipherSuites() []uint16 {
	return []uint16{
		tls.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
		tls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
		tls.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256,
		tls.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
		tls.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
		tls.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256,
	}
}

// ServerConfig returns the TLS server configuration for the relay listener.
func ServerConfig(cert tls.Certificate) *tls.Config {
	return &tls.Config{
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS12,
		CipherSuites: AEADOnlyCipherSuites(),
		// No NextProtos: ARP/1 does not use or require ALPN.
		// No ClientAuth: clients authenticate with relay tokens at the
		// application layer.
	}
}

// ClientConfig returns a TLS client configuration that trusts only ca and
// verifies the connected host (DNS name or IP address) against the server
// certificate SANs.
func ClientConfig(ca *x509.Certificate, serverName string) (*tls.Config, error) {
	if ca == nil {
		return nil, fmt.Errorf("tlsutil: CA certificate is required")
	}
	if serverName == "" {
		return nil, fmt.Errorf("tlsutil: server name is required")
	}
	pool := x509.NewCertPool()
	pool.AddCert(ca)
	return &tls.Config{
		RootCAs:      pool,
		ServerName:   serverName,
		MinVersion:   tls.VersionTLS12,
		CipherSuites: AEADOnlyCipherSuites(),
	}, nil
}
