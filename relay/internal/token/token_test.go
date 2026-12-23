package token_test

import (
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
	"github.com/sheenling/AudioDrop/relay/internal/token"
)

func testKey(t *testing.T) []byte {
	t.Helper()
	key := make([]byte, token.KeySize)
	for i := range key {
		key[i] = byte(i + 1)
	}
	return key
}

func TestIssueParseRoundTrip(t *testing.T) {
	key := testKey(t)
	now := time.Unix(1_800_000_000, 0)
	claims := token.Claims{
		Room: "home",
		ID:   "phone-1",
		Pub:  true,
		Sub:  true,
		Iat:  now.Unix(),
		Exp:  now.Add(180 * 24 * time.Hour).Unix(),
	}
	tok, err := token.Issue(key, claims)
	if err != nil {
		t.Fatalf("Issue: %v", err)
	}
	parts := strings.Split(tok, ".")
	if len(parts) != 3 || parts[0] != "ad1" {
		t.Fatalf("unexpected token shape: %q", tok)
	}
	// No padding in base64url parts.
	if strings.ContainsAny(parts[1]+parts[2], "=+/") {
		t.Fatalf("token parts are not raw base64url: %q", tok)
	}
	got, err := token.Parse(key, tok, now)
	if err != nil {
		t.Fatalf("Parse: %v", err)
	}
	if got != claims {
		t.Fatalf("claims mismatch: got %+v want %+v", got, claims)
	}
	// Surrounding whitespace from copy/paste is tolerated.
	if _, err := token.Parse(key, "  "+tok+"\n", now); err != nil {
		t.Fatalf("Parse with whitespace: %v", err)
	}
	// PeekClaims decodes payload without verifying.
	peeked, err := token.PeekClaims(tok)
	if err != nil || peeked != claims {
		t.Fatalf("PeekClaims: %+v, %v", peeked, err)
	}
}

func TestParseTampered(t *testing.T) {
	key := testKey(t)
	now := time.Unix(1_800_000_000, 0)
	claims := token.Claims{Room: "home", ID: "a", Sub: true, Iat: now.Unix(), Exp: now.Add(time.Hour).Unix()}
	tok, err := token.Issue(key, claims)
	if err != nil {
		t.Fatal(err)
	}
	parts := strings.Split(tok, ".")

	// Swap the payload for another valid JSON payload with the old signature.
	other := claims
	other.Pub = true
	otherPayload, _ := json.Marshal(other)
	forged := parts[0] + "." + base64.RawURLEncoding.EncodeToString(otherPayload) + "." + parts[2]
	if _, err := token.Parse(key, forged, now); !errors.Is(err, token.ErrBadSignature) {
		t.Fatalf("forged payload: got %v, want ErrBadSignature", err)
	}

	// Flip the first signature character. (The last base64url character of a
	// 32-byte signature only holds 4 significant bits; changing it between
	// characters that share the high 4 bits may decode to the same bytes.)
	sig := []byte(parts[2])
	old := sig[0]
	if sig[0] == 'A' {
		sig[0] = 'B'
	} else {
		sig[0] = 'A'
	}
	flipped := parts[0] + "." + parts[1] + "." + string(sig)
	if sig[0] == old {
		t.Fatal("test bug: signature not changed")
	}
	if _, err := token.Parse(key, flipped, now); !errors.Is(err, token.ErrBadSignature) {
		t.Fatalf("flipped sig: got %v, want ErrBadSignature", err)
	}

	// Wrong key.
	otherKey := testKey(t)
	otherKey[0] ^= 0xFF
	if _, err := token.Parse(otherKey, tok, now); !errors.Is(err, token.ErrBadSignature) {
		t.Fatalf("wrong key: got %v, want ErrBadSignature", err)
	}

	// Malformed variants.
	for _, bad := range []string{"", "ad1", "ad1.", "ad2." + parts[1] + "." + parts[2], "ad1.!!!.!!!", parts[0] + "." + parts[1]} {
		if _, err := token.Parse(key, bad, now); !errors.Is(err, token.ErrMalformed) {
			t.Fatalf("malformed %q: got %v, want ErrMalformed", bad, err)
		}
	}
}

func TestParseExpired(t *testing.T) {
	key := testKey(t)
	iat := time.Unix(1_800_000_000, 0)
	exp := iat.Add(time.Hour)
	tok, err := token.Issue(key, token.Claims{Room: "r", ID: "i", Pub: true, Iat: iat.Unix(), Exp: exp.Unix()})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := token.Parse(key, tok, exp.Add(-time.Nanosecond)); err != nil {
		t.Fatalf("one ns before exp should be valid: %v", err)
	}
	if _, err := token.Parse(key, tok, exp); !errors.Is(err, token.ErrExpired) {
		t.Fatalf("at exp: got %v, want ErrExpired (now < exp is required)", err)
	}
	if _, err := token.Parse(key, tok, exp.Add(time.Second)); !errors.Is(err, token.ErrExpired) {
		t.Fatalf("after exp: got %v, want ErrExpired", err)
	}
}

func TestIssueValidation(t *testing.T) {
	key := testKey(t)
	now := time.Now()
	base := token.Claims{Room: "r", ID: "i", Sub: true, Iat: now.Unix(), Exp: now.Add(time.Hour).Unix()}

	if _, err := token.Issue(key[:16], base); err == nil {
		t.Fatal("short key must be rejected")
	}
	noRoom := base
	noRoom.Room = ""
	if _, err := token.Issue(key, noRoom); !errors.Is(err, token.ErrInvalidClaims) {
		t.Fatalf("empty room: %v", err)
	}
	noID := base
	noID.ID = ""
	if _, err := token.Issue(key, noID); !errors.Is(err, token.ErrInvalidClaims) {
		t.Fatalf("empty id: %v", err)
	}
	noGrants := base
	noGrants.Sub = false
	if _, err := token.Issue(key, noGrants); !errors.Is(err, token.ErrNoGrants) {
		t.Fatalf("no grants: %v", err)
	}
	badExp := base
	badExp.Exp = badExp.Iat
	if _, err := token.Issue(key, badExp); !errors.Is(err, token.ErrInvalidClaims) {
		t.Fatalf("exp<=iat: %v", err)
	}
}

func TestKeyFileSaveLoad(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "token.key")
	key, err := token.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	if len(key) != token.KeySize {
		t.Fatalf("generated key length %d", len(key))
	}
	if err := token.SaveKeyFile(path, key); err != nil {
		t.Fatalf("SaveKeyFile: %v", err)
	}
	loaded, err := token.LoadKeyFile(path)
	if err != nil {
		t.Fatalf("LoadKeyFile: %v", err)
	}
	if string(loaded) != string(key) {
		t.Fatal("loaded key differs")
	}
	if runtime.GOOS == "linux" {
		st, err := os.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		if perm := st.Mode().Perm(); perm != 0o640 {
			t.Fatalf("token.key perm = %o, want 0640", perm)
		}
	}
	// Wrong sizes are rejected (no whitespace trimming: keys are raw bytes).
	for _, data := range [][]byte{[]byte("short"), append(append([]byte{}, key...), '\n')} {
		bad := filepath.Join(dir, "bad.key")
		if err := os.WriteFile(bad, data, 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := token.LoadKeyFile(bad); err == nil {
			t.Fatalf("key file with %d bytes should be rejected", len(data))
		}
	}
	if err := token.SaveKeyFile(filepath.Join(dir, "x.key"), key[:10]); err == nil {
		t.Fatal("SaveKeyFile with short key must fail")
	}
}

func TestInviteRoundTrip(t *testing.T) {
	ca, err := certgen.GenerateCA(time.Now())
	if err != nil {
		t.Fatal(err)
	}
	key := testKey(t)
	now := time.Now()
	tok, err := token.Issue(key, token.Claims{Room: "home", ID: "pc", Pub: true, Sub: true, Iat: now.Unix(), Exp: now.Add(time.Hour).Unix()})
	if err != nil {
		t.Fatal(err)
	}
	code, err := token.EncodeInvite("203.0.113.10", 443, ca.Cert.Raw, tok)
	if err != nil {
		t.Fatalf("EncodeInvite: %v", err)
	}
	if !strings.HasPrefix(code, "AD1.") {
		t.Fatalf("invite prefix: %q", code[:10])
	}
	if strings.ContainsAny(code[len("AD1."):], "=+/") {
		t.Fatal("invite body must be raw base64url")
	}
	// Inspect the JSON payload: exact key set, CA is standard base64 with padding.
	raw, err := base64.RawURLEncoding.DecodeString(strings.TrimPrefix(code, "AD1."))
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatal(err)
	}
	if len(m) != 5 {
		t.Fatalf("invite JSON keys = %v, want exactly v,host,port,ca,token", m)
	}
	for _, k := range []string{"v", "host", "port", "ca", "token"} {
		if _, ok := m[k]; !ok {
			t.Fatalf("invite JSON missing key %q", k)
		}
	}
	caB64, _ := m["ca"].(string)
	if !strings.Contains(caB64, "=") && len(caB64)%4 != 0 {
		t.Fatalf("CA field is not padded standard base64")
	}
	caDER, err := base64.StdEncoding.DecodeString(caB64)
	if err != nil {
		t.Fatalf("CA field is not standard base64: %v", err)
	}
	if string(caDER) != string(ca.Cert.Raw) {
		t.Fatal("CA DER mismatch")
	}

	inv, caCert, err := token.ParseInvite(" \n" + code + "\r\n")
	if err != nil {
		t.Fatalf("ParseInvite: %v", err)
	}
	if inv.Version != 1 || inv.Host != "203.0.113.10" || inv.Port != 443 || inv.Token != tok {
		t.Fatalf("parsed invite mismatch: %+v", inv)
	}
	if caCert == nil || string(caCert.Raw) != string(ca.Cert.Raw) {
		t.Fatal("parsed CA mismatch")
	}
	if _, err := x509.ParseCertificate(caCert.Raw); err != nil {
		t.Fatal(err)
	}
}

func TestParseInviteErrors(t *testing.T) {
	ca, err := certgen.GenerateCA(time.Now())
	if err != nil {
		t.Fatal(err)
	}
	key := testKey(t)
	now := time.Now()
	tok, _ := token.Issue(key, token.Claims{Room: "r", ID: "i", Sub: true, Iat: now.Unix(), Exp: now.Add(time.Hour).Unix()})
	good, err := token.EncodeInvite("relay.example.com", 8443, ca.Cert.Raw, tok)
	if err != nil {
		t.Fatal(err)
	}

	enc := func(s string) string { return "AD1." + base64.RawURLEncoding.EncodeToString([]byte(s)) }
	cases := map[string]string{
		"empty":       "",
		"bad prefix":  "AD2." + strings.TrimPrefix(good, "AD1."),
		"bad b64":     "AD1.@@@@",
		"bad json":    enc("{not json"),
		"bad version": enc(`{"v":2,"host":"h","port":443,"ca":"` + base64.StdEncoding.EncodeToString(ca.Cert.Raw) + `","token":"` + tok + `"}`),
		"no host":     enc(`{"v":1,"host":"","port":443,"ca":"` + base64.StdEncoding.EncodeToString(ca.Cert.Raw) + `","token":"` + tok + `"}`),
		"bad port":    enc(`{"v":1,"host":"h","port":70000,"ca":"` + base64.StdEncoding.EncodeToString(ca.Cert.Raw) + `","token":"` + tok + `"}`),
		"bad ca":      enc(`{"v":1,"host":"h","port":443,"ca":"AAAA","token":"` + tok + `"}`),
		"bad token":   enc(`{"v":1,"host":"h","port":443,"ca":"` + base64.StdEncoding.EncodeToString(ca.Cert.Raw) + `","token":"nope"}`),
	}
	for name, code := range cases {
		if _, _, err := token.ParseInvite(code); err == nil {
			t.Errorf("%s: ParseInvite unexpectedly succeeded", name)
		}
	}

	if _, err := token.EncodeInvite("", 443, ca.Cert.Raw, tok); err == nil {
		t.Error("EncodeInvite with empty host must fail")
	}
	if _, err := token.EncodeInvite("h", 0, ca.Cert.Raw, tok); err == nil {
		t.Error("EncodeInvite with port 0 must fail")
	}
	if _, err := token.EncodeInvite("h", 443, []byte("not a cert"), tok); err == nil {
		t.Error("EncodeInvite with bad CA must fail")
	}
	if _, err := token.EncodeInvite("h", 443, ca.Cert.Raw, "bogus"); err == nil {
		t.Error("EncodeInvite with bad token must fail")
	}
}
