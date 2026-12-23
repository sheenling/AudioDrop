// Package token implements AudioDrop Relay capability tokens ("ad1." ...)
// and invite codes ("AD1." ...).
//
// Token wire format:
//
//	ad1.<b64url(payload_json)>.<b64url(HMAC-SHA256(token_key, "ad1."+payload_b64))>
//
// b64url is base64.RawURLEncoding (no padding). payload_json has the keys
// room, id, pub, sub, iat, exp (iat/exp are Unix seconds).
package token

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
)

const (
	// TokenPrefix is the versioned prefix of every relay token.
	TokenPrefix = "ad1."
	// KeySize is the required token HMAC key length in bytes.
	KeySize = 32
)

// Errors returned by Parse.
var (
	ErrMalformed     = errors.New("token: malformed")
	ErrBadSignature  = errors.New("token: bad signature")
	ErrExpired       = errors.New("token: expired")
	ErrInvalidClaims = errors.New("token: invalid claims")
	ErrNoGrants      = errors.New("token: no pub or sub grant")
)

// Claims is the payload of a relay token.
type Claims struct {
	Room string `json:"room"`
	ID   string `json:"id"`
	Pub  bool   `json:"pub"`
	Sub  bool   `json:"sub"`
	Iat  int64  `json:"iat"`
	Exp  int64  `json:"exp"`
}

// Valid reports whether the claims are structurally usable: non-empty room and
// identity, at least one grant and exp after iat.
func (c Claims) Valid() error {
	if c.Room == "" || c.ID == "" {
		return fmt.Errorf("%w: room and id are required", ErrInvalidClaims)
	}
	if !c.Pub && !c.Sub {
		return ErrNoGrants
	}
	if c.Exp <= 0 || c.Iat < 0 || c.Exp <= c.Iat {
		return fmt.Errorf("%w: invalid iat/exp", ErrInvalidClaims)
	}
	return nil
}

// Issue signs claims with key and returns the token string.
func Issue(key []byte, c Claims) (string, error) {
	if len(key) != KeySize {
		return "", fmt.Errorf("token: key must be %d bytes", KeySize)
	}
	if err := c.Valid(); err != nil {
		return "", err
	}
	payload, err := json.Marshal(c)
	if err != nil {
		return "", err
	}
	payloadB64 := base64.RawURLEncoding.EncodeToString(payload)
	signingInput := TokenPrefix + payloadB64
	mac := hmac.New(sha256.New, key)
	_, _ = mac.Write([]byte(signingInput))
	sig := mac.Sum(nil)
	return signingInput + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

// Parse verifies a token against key at time now and returns its claims.
// It checks syntax, the HMAC (constant time), claim validity and expiry
// (now.Unix() < exp).
func Parse(key []byte, token string, now time.Time) (Claims, error) {
	if len(key) != KeySize {
		return Claims{}, fmt.Errorf("token: key must be %d bytes", KeySize)
	}
	token = strings.TrimSpace(token)
	parts := strings.Split(token, ".")
	if len(parts) != 3 || parts[0] != "ad1" || parts[1] == "" || parts[2] == "" {
		return Claims{}, ErrMalformed
	}
	sig, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return Claims{}, ErrMalformed
	}
	signingInput := parts[0] + "." + parts[1]
	mac := hmac.New(sha256.New, key)
	_, _ = mac.Write([]byte(signingInput))
	expected := mac.Sum(nil)
	if len(sig) != len(expected) || !hmac.Equal(sig, expected) {
		return Claims{}, ErrBadSignature
	}
	c, err := decodePayload(parts[1])
	if err != nil {
		return Claims{}, err
	}
	if err := c.Valid(); err != nil {
		return Claims{}, err
	}
	if now.Unix() >= c.Exp {
		return Claims{}, ErrExpired
	}
	return c, nil
}

// PeekClaims decodes the payload of a token WITHOUT verifying its signature
// or expiry. It is meant for clients that need the identity/room from an
// invite before connecting; the server always verifies the token.
func PeekClaims(token string) (Claims, error) {
	token = strings.TrimSpace(token)
	parts := strings.Split(token, ".")
	if len(parts) != 3 || parts[0] != "ad1" || parts[1] == "" || parts[2] == "" {
		return Claims{}, ErrMalformed
	}
	return decodePayload(parts[1])
}

func decodePayload(payloadB64 string) (Claims, error) {
	raw, err := base64.RawURLEncoding.DecodeString(payloadB64)
	if err != nil {
		return Claims{}, ErrMalformed
	}
	var c Claims
	if err := json.Unmarshal(raw, &c); err != nil {
		return Claims{}, ErrMalformed
	}
	return c, nil
}

// GenerateKey returns KeySize random bytes from the system CSPRNG.
func GenerateKey() ([]byte, error) {
	key := make([]byte, KeySize)
	if _, err := rand.Read(key); err != nil {
		return nil, err
	}
	return key, nil
}
