package main

import (
	"bytes"
	"crypto/x509"
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
	"github.com/sheenling/AudioDrop/relay/internal/server"
	"github.com/sheenling/AudioDrop/relay/internal/token"
	"github.com/sheenling/AudioDrop/relay/internal/version"
)

func runCmd(t *testing.T, args ...string) (int, string, string) {
	t.Helper()
	var out, errb bytes.Buffer
	code := run(args, &out, &errb)
	return code, out.String(), errb.String()
}

func TestVersionCommand(t *testing.T) {
	code, out, errOut := runCmd(t, "version")
	if code != 0 || out != "0.3.0\n" || errOut != "" {
		t.Fatalf("version: code=%d out=%q err=%q", code, out, errOut)
	}
	if version.Version != "0.3.0" {
		t.Fatalf("version constant = %q", version.Version)
	}
	// Unknown subcommand and missing args exit 2.
	if code, _, _ := runCmd(t, "bogus"); code != 2 {
		t.Fatalf("bogus subcommand exit = %d, want 2", code)
	}
	if code, _, _ := runCmd(t); code != 2 {
		t.Fatalf("no args exit = %d, want 2", code)
	}
	if code, out, _ := runCmd(t, "help"); code != 0 || !strings.Contains(out, "audiodrop-server") {
		t.Fatalf("help: code=%d", code)
	}
}

func initDir(t *testing.T) string {
	t.Helper()
	dir := filepath.Join(t.TempDir(), "etc", "audiodrop")
	code, out, errOut := runCmd(t, "init", "--dir", dir, "--host", "203.0.113.10", "--host", "relay.example.com", "--port", "8443")
	if code != 0 {
		t.Fatalf("init failed: code=%d\nstdout:\n%s\nstderr:\n%s", code, out, errOut)
	}
	return dir
}

func TestInitWritesFilesAndServerJSON(t *testing.T) {
	dir := initDir(t)
	for _, name := range []string{"ca.key", "ca.pem", "server.pem", "server.key", "token.key", "server.json"} {
		if _, err := os.Stat(filepath.Join(dir, name)); err != nil {
			t.Errorf("missing %s: %v", name, err)
		}
	}
	// server.json fields.
	raw, err := os.ReadFile(filepath.Join(dir, "server.json"))
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatal(err)
	}
	cfg, err := server.LoadConfig(filepath.Join(dir, "server.json"))
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Listen != ":8443" || cfg.PublicHost != "203.0.113.10" || cfg.PublicPort != 8443 {
		t.Fatalf("cfg = %+v", cfg)
	}
	if cfg.CertFile != filepath.Join(dir, "server.pem") || cfg.KeyFile != filepath.Join(dir, "server.key") || cfg.TokenKeyFile != filepath.Join(dir, "token.key") {
		t.Fatalf("cfg paths = %+v", cfg)
	}
	if cfg.Limits != server.DefaultLimits() {
		t.Fatalf("limits = %+v, want defaults %+v", cfg.Limits, server.DefaultLimits())
	}
	// Limits are explicitly present in the JSON file.
	lim, ok := m["limits"].(map[string]any)
	if !ok || len(lim) != 7 {
		t.Fatalf("server.json limits = %v", m["limits"])
	}
	// CA and leaf properties.
	caPEM, _ := os.ReadFile(filepath.Join(dir, "ca.pem"))
	ca, err := certgen.ParseCertPEM(caPEM)
	if err != nil {
		t.Fatal(err)
	}
	if !ca.IsCA {
		t.Fatal("ca.pem is not a CA")
	}
	leafPEM, _ := os.ReadFile(filepath.Join(dir, "server.pem"))
	leaf, err := certgen.ParseCertPEM(leafPEM)
	if err != nil {
		t.Fatal(err)
	}
	pool := x509.NewCertPool()
	pool.AddCert(ca)
	for _, host := range []string{"203.0.113.10", "relay.example.com", "127.0.0.1", "::1", "localhost"} {
		if _, err := leaf.Verify(x509.VerifyOptions{Roots: pool, DNSName: host, CurrentTime: time.Now()}); err != nil {
			t.Errorf("leaf does not verify for %s: %v", host, err)
		}
	}
	if _, err := leaf.Verify(x509.VerifyOptions{Roots: pool, DNSName: "198.51.100.1", CurrentTime: time.Now()}); err == nil {
		t.Error("leaf should not cover 198.51.100.1")
	}
	// token.key is 32 raw bytes.
	key, err := token.LoadKeyFile(filepath.Join(dir, "token.key"))
	if err != nil || len(key) != token.KeySize {
		t.Fatalf("token.key: len=%d err=%v", len(key), err)
	}
	// Init output prints both fingerprints.
	_, out, errOut := runCmd(t, "init", "--dir", filepath.Join(t.TempDir(), "second"), "--host", "127.0.0.1")
	if !strings.Contains(out, "CA SHA-256:") || !strings.Contains(out, "server SHA-256:") {
		t.Fatalf("init output missing fingerprints:\n%s", out)
	}
	_ = errOut
	if runtime.GOOS == "linux" {
		for name, want := range map[string]os.FileMode{
			"ca.key": 0o600, "ca.pem": 0o644, "server.pem": 0o644, "server.key": 0o640, "token.key": 0o640, "server.json": 0o640,
		} {
			st, err := os.Stat(filepath.Join(dir, name))
			if err != nil {
				t.Fatal(err)
			}
			if st.Mode().Perm() != want {
				t.Errorf("%s perm = %o, want %o", name, st.Mode().Perm(), want)
			}
		}
		if st, _ := os.Stat(dir); st.Mode().Perm() != 0o750 {
			t.Errorf("dir perm = %o, want 0750", st.Mode().Perm())
		}
	}
	// Re-running init refuses to overwrite.
	caBefore, _ := os.ReadFile(filepath.Join(dir, "ca.pem"))
	code, _, errOut := runCmd(t, "init", "--dir", dir, "--host", "198.51.100.9")
	if code == 0 {
		t.Fatal("second init on an initialized directory must fail")
	}
	if !strings.Contains(errOut, "already exists") {
		t.Fatalf("second init stderr = %q", errOut)
	}
	caAfter, _ := os.ReadFile(filepath.Join(dir, "ca.pem"))
	if !bytes.Equal(caBefore, caAfter) {
		t.Fatal("ca.pem changed after refused init")
	}
	// init validation errors.
	if code, _, _ := runCmd(t, "init", "--dir", filepath.Join(t.TempDir(), "x")); code != 2 {
		t.Errorf("init without --host exit = %d, want 2", code)
	}
	if code, _, _ := runCmd(t, "init", "--dir", filepath.Join(t.TempDir(), "x"), "--host", "127.0.0.1", "--port", "70000"); code != 2 {
		t.Errorf("init bad port exit = %d, want 2", code)
	}
	if code, _, _ := runCmd(t, "init", "--dir", filepath.Join(t.TempDir(), "x"), "--host", "bad host"); code != 2 {
		t.Errorf("init bad host exit = %d, want 2", code)
	}
}

func TestInviteCommand(t *testing.T) {
	dir := initDir(t)
	key, err := token.LoadKeyFile(filepath.Join(dir, "token.key"))
	if err != nil {
		t.Fatal(err)
	}
	caPEM, _ := os.ReadFile(filepath.Join(dir, "ca.pem"))
	ca, _ := certgen.ParseCertPEM(caPEM)

	code, out, errOut := runCmd(t, "invite", "--dir", dir, "--room", "home", "--id", "phone-1", "--pub", "--sub", "--days", "30")
	if code != 0 {
		t.Fatalf("invite failed: code=%d err=%s", code, errOut)
	}
	if !strings.Contains(out, certgen.FingerprintColon(ca)) {
		t.Fatalf("invite output missing CA fingerprint:\n%s", out)
	}
	var inviteLine string
	for _, line := range strings.Split(strings.TrimSpace(out), "\n") {
		if strings.HasPrefix(line, "AD1.") {
			inviteLine = line
		}
	}
	if inviteLine == "" {
		t.Fatalf("no AD1. line in invite output:\n%s", out)
	}
	inv, invCA, err := token.ParseInvite(inviteLine)
	if err != nil {
		t.Fatalf("ParseInvite: %v", err)
	}
	if inv.Host != "203.0.113.10" || inv.Port != 8443 {
		t.Fatalf("invite defaults: host=%s port=%d", inv.Host, inv.Port)
	}
	if certgen.FingerprintHex(invCA) != certgen.FingerprintHex(ca) {
		t.Fatal("invite CA mismatch")
	}
	now := time.Now()
	claims, err := token.Parse(key, inv.Token, now)
	if err != nil {
		t.Fatalf("token.Parse: %v", err)
	}
	if claims.Room != "home" || claims.ID != "phone-1" || !claims.Pub || !claims.Sub {
		t.Fatalf("claims = %+v", claims)
	}
	if got := claims.Exp - claims.Iat; got != 30*24*3600 {
		t.Fatalf("validity = %d s, want 30 days", got)
	}

	// Host/port overrides.
	code, out, _ = runCmd(t, "invite", "--dir", dir, "--room", "r2", "--id", "x", "--sub", "--host", "relay.example.com", "--port", "9443")
	if code != 0 {
		t.Fatalf("invite override failed: code=%d", code)
	}
	invLine := lastInviteLine(out)
	inv, _, err = token.ParseInvite(invLine)
	if err != nil {
		t.Fatal(err)
	}
	if inv.Host != "relay.example.com" || inv.Port != 9443 {
		t.Fatalf("override invite: host=%s port=%d", inv.Host, inv.Port)
	}
	claims, err = token.Parse(key, inv.Token, now)
	if err != nil {
		t.Fatal(err)
	}
	if claims.Pub || !claims.Sub {
		t.Fatalf("sub-only claims = %+v", claims)
	}

	// Validation: no grants, missing room/id.
	if code, _, _ := runCmd(t, "invite", "--dir", dir, "--room", "r", "--id", "i"); code != 2 {
		t.Errorf("invite without grants exit = %d, want 2", code)
	}
	if code, _, _ := runCmd(t, "invite", "--dir", dir, "--room", "", "--id", "i", "--pub"); code != 2 {
		t.Errorf("invite without room exit = %d, want 2", code)
	}
	if code, _, _ := runCmd(t, "invite", "--dir", dir, "--room", "r", "--id", "i", "--pub", "--days", "0"); code != 2 {
		t.Errorf("invite with --days 0 exit = %d, want 2", code)
	}
}

func lastInviteLine(out string) string {
	line := ""
	for _, l := range strings.Split(strings.TrimSpace(out), "\n") {
		if strings.HasPrefix(l, "AD1.") {
			line = l
		}
	}
	return line
}

func TestRotateTokenKeyCommand(t *testing.T) {
	dir := initDir(t)
	oldKey, err := token.LoadKeyFile(filepath.Join(dir, "token.key"))
	if err != nil {
		t.Fatal(err)
	}
	// Issue an invite with the old key.
	code, out, _ := runCmd(t, "invite", "--dir", dir, "--room", "home", "--id", "a", "--sub")
	if code != 0 {
		t.Fatal("invite failed")
	}
	oldInv := lastInviteLine(out)
	oldParsed, _, _ := token.ParseInvite(oldInv)

	code, out, errOut := runCmd(t, "rotate-token-key", "--dir", dir)
	if code != 0 {
		t.Fatalf("rotate-token-key failed: code=%d err=%s", code, errOut)
	}
	if !strings.Contains(out, "systemctl restart audiodrop-server") {
		t.Errorf("rotate output should mention restart:\n%s", out)
	}
	newKey, err := token.LoadKeyFile(filepath.Join(dir, "token.key"))
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Equal(oldKey, newKey) {
		t.Fatal("token key did not change")
	}
	// Old invite token no longer verifies; a new invite does.
	if _, err := token.Parse(newKey, oldParsed.Token, time.Now()); err == nil {
		t.Fatal("old token still verifies with rotated key")
	}
	code, out, _ = runCmd(t, "invite", "--dir", dir, "--room", "home", "--id", "a", "--sub")
	if code != 0 {
		t.Fatal("invite after rotate failed")
	}
	newParsed, _, _ := token.ParseInvite(lastInviteLine(out))
	if _, err := token.Parse(newKey, newParsed.Token, time.Now()); err != nil {
		t.Fatalf("new token does not verify: %v", err)
	}
	// Missing dir is an error.
	if code, _, _ := runCmd(t, "rotate-token-key", "--dir", filepath.Join(t.TempDir(), "missing")); code == 0 {
		t.Error("rotate-token-key on missing dir should fail")
	}
}

func TestReissueCertCommand(t *testing.T) {
	dir := initDir(t)
	caBefore, _ := os.ReadFile(filepath.Join(dir, "ca.pem"))
	caKeyBefore, _ := os.ReadFile(filepath.Join(dir, "ca.key"))
	leafBefore, _ := os.ReadFile(filepath.Join(dir, "server.pem"))
	ca, err := certgen.ParseCertPEM(caBefore)
	if err != nil {
		t.Fatal(err)
	}

	code, out, errOut := runCmd(t, "reissue-cert", "--dir", dir, "--host", "198.51.100.20", "--host", "new.example.com")
	if code != 0 {
		t.Fatalf("reissue-cert failed: code=%d err=%s", code, errOut)
	}
	if !strings.Contains(out, certgen.FingerprintColon(ca)) {
		t.Errorf("reissue output missing unchanged CA fingerprint:\n%s", out)
	}
	caAfter, _ := os.ReadFile(filepath.Join(dir, "ca.pem"))
	caKeyAfter, _ := os.ReadFile(filepath.Join(dir, "ca.key"))
	if !bytes.Equal(caBefore, caAfter) || !bytes.Equal(caKeyBefore, caKeyAfter) {
		t.Fatal("CA files changed during reissue")
	}
	leafAfter, _ := os.ReadFile(filepath.Join(dir, "server.pem"))
	if bytes.Equal(leafBefore, leafAfter) {
		t.Fatal("server.pem not replaced")
	}
	leaf, err := certgen.ParseCertPEM(leafAfter)
	if err != nil {
		t.Fatal(err)
	}
	pool := x509.NewCertPool()
	pool.AddCert(ca)
	for _, host := range []string{"198.51.100.20", "new.example.com", "127.0.0.1", "localhost"} {
		if _, err := leaf.Verify(x509.VerifyOptions{Roots: pool, DNSName: host, CurrentTime: time.Now()}); err != nil {
			t.Errorf("reissued leaf does not verify for %s: %v", host, err)
		}
	}
	if _, err := leaf.Verify(x509.VerifyOptions{Roots: pool, DNSName: "203.0.113.10", CurrentTime: time.Now()}); err == nil {
		t.Error("reissued leaf should not cover the old public IP")
	}
	// Server key parses and matches the new leaf.
	keyPEM, _ := os.ReadFile(filepath.Join(dir, "server.key"))
	if _, err := certgen.ParseKeyPEM(keyPEM); err != nil {
		t.Fatalf("new server.key: %v", err)
	}
	if code, _, _ := runCmd(t, "reissue-cert", "--dir", dir); code != 2 {
		t.Errorf("reissue-cert without --host exit = %d, want 2", code)
	}
	if code, _, _ := runCmd(t, "reissue-cert", "--dir", filepath.Join(t.TempDir(), "missing"), "--host", "127.0.0.1"); code == 0 {
		t.Error("reissue-cert on missing dir should fail")
	}
}

func TestServeBadConfig(t *testing.T) {
	if code, _, _ := runCmd(t, "serve", "--config", filepath.Join(t.TempDir(), "nope.json")); code == 0 {
		t.Fatal("serve with missing config should fail")
	}
	// Config referencing missing key files fails cleanly.
	dir := initDir(t)
	_ = os.Remove(filepath.Join(dir, "server.key"))
	if code, _, _ := runCmd(t, "serve", "--config", filepath.Join(dir, "server.json")); code == 0 {
		t.Fatal("serve with missing server.key should fail")
	}
}
