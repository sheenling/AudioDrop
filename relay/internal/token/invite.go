package token

import (
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
)

const (
	// InvitePrefix is the versioned prefix of every invite code.
	InvitePrefix = "AD1."
	// InviteVersion is the only supported invite payload version.
	InviteVersion = 1
)

// Invite is the JSON payload carried inside "AD1.<b64url(JSON)>".
//
// CA is the standard base64 (with padding) DER encoding of the server's CA
// certificate. Token is a relay token from this package.
type Invite struct {
	Version int    `json:"v"`
	Host    string `json:"host"`
	Port    int    `json:"port"`
	CA      string `json:"ca"`
	Token   string `json:"token"`
}

// EncodeInvite builds an invite code from its parts. caDER must be the DER
// encoding of the CA certificate (cert.Raw).
func EncodeInvite(host string, port int, caDER []byte, tok string) (string, error) {
	host = strings.TrimSpace(host)
	if host == "" {
		return "", errors.New("invite: host is required")
	}
	if port < 1 || port > 65535 {
		return "", fmt.Errorf("invite: invalid port %d", port)
	}
	if len(caDER) == 0 {
		return "", errors.New("invite: CA certificate is required")
	}
	if _, err := x509.ParseCertificate(caDER); err != nil {
		return "", fmt.Errorf("invite: invalid CA certificate: %w", err)
	}
	if _, err := PeekClaims(tok); err != nil {
		return "", fmt.Errorf("invite: invalid token: %w", err)
	}
	inv := Invite{
		Version: InviteVersion,
		Host:    host,
		Port:    port,
		CA:      base64.StdEncoding.EncodeToString(caDER),
		Token:   tok,
	}
	raw, err := json.Marshal(inv)
	if err != nil {
		return "", err
	}
	return InvitePrefix + base64.RawURLEncoding.EncodeToString(raw), nil
}

// ParseInvite decodes an invite code (surrounding whitespace is ignored) and
// returns the parsed invite plus the decoded CA certificate.
func ParseInvite(code string) (*Invite, *x509.Certificate, error) {
	code = strings.TrimSpace(code)
	if !strings.HasPrefix(code, InvitePrefix) {
		return nil, nil, errors.New("invite: missing AD1. prefix")
	}
	raw, err := base64.RawURLEncoding.DecodeString(code[len(InvitePrefix):])
	if err != nil {
		return nil, nil, fmt.Errorf("invite: bad base64url: %w", err)
	}
	var inv Invite
	if err := json.Unmarshal(raw, &inv); err != nil {
		return nil, nil, fmt.Errorf("invite: bad JSON: %w", err)
	}
	if inv.Version != InviteVersion {
		return nil, nil, fmt.Errorf("invite: unsupported version %d", inv.Version)
	}
	if strings.TrimSpace(inv.Host) == "" {
		return nil, nil, errors.New("invite: missing host")
	}
	if inv.Port < 1 || inv.Port > 65535 {
		return nil, nil, fmt.Errorf("invite: invalid port %d", inv.Port)
	}
	caDER, err := base64.StdEncoding.DecodeString(inv.CA)
	if err != nil {
		return nil, nil, fmt.Errorf("invite: bad CA base64: %w", err)
	}
	caCert, err := x509.ParseCertificate(caDER)
	if err != nil {
		return nil, nil, fmt.Errorf("invite: bad CA certificate: %w", err)
	}
	if _, err := PeekClaims(inv.Token); err != nil {
		return nil, nil, fmt.Errorf("invite: bad token: %w", err)
	}
	return &inv, caCert, nil
}
