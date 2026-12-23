package certgen_test

import (
	"crypto/sha256"
	"crypto/x509"
	"encoding/hex"
	"net"
	"runtime"
	"testing"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
)

func TestGenerateCAAndServerCert(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	ca, err := certgen.GenerateCA(now)
	if err != nil {
		t.Fatalf("GenerateCA: %v", err)
	}
	if !ca.Cert.IsCA || ca.Cert.KeyUsage&x509.KeyUsageCertSign == 0 {
		t.Fatalf("CA constraints: IsCA=%v KeyUsage=%v", ca.Cert.IsCA, ca.Cert.KeyUsage)
	}
	if ca.Cert.PublicKeyAlgorithm != x509.ECDSA || ca.Key.Curve.Params().Name != "P-256" {
		t.Fatalf("CA key algorithm = %v curve = %v", ca.Cert.PublicKeyAlgorithm, ca.Key.Curve.Params().Name)
	}
	if got := ca.Cert.NotAfter.Sub(ca.Cert.NotBefore); got < 9*365*24*time.Hour || got > 11*365*24*time.Hour {
		t.Fatalf("CA validity = %v, want about 10 years", got)
	}
	// Self-signed: verifies as its own root with the CA key usage.
	roots := x509.NewCertPool()
	roots.AddCert(ca.Cert)
	if _, err := ca.Cert.Verify(x509.VerifyOptions{Roots: roots, CurrentTime: now, KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageAny}}); err != nil {
		t.Fatalf("CA self-verify: %v", err)
	}

	hosts := []string{"203.0.113.10", "relay.example.com", "127.0.0.1"}
	leaf, err := certgen.IssueServerCert(ca, hosts, now)
	if err != nil {
		t.Fatalf("IssueServerCert: %v", err)
	}
	if leaf.Cert.IsCA {
		t.Fatal("leaf must not be a CA")
	}
	if len(leaf.Cert.ExtKeyUsage) != 1 || leaf.Cert.ExtKeyUsage[0] != x509.ExtKeyUsageServerAuth {
		t.Fatalf("leaf ExtKeyUsage = %v", leaf.Cert.ExtKeyUsage)
	}
	validity := leaf.Cert.NotAfter.Sub(leaf.Cert.NotBefore)
	wantValidity := 398 * 24 * time.Hour
	if validity != wantValidity {
		t.Fatalf("leaf validity = %v, want %v", validity, wantValidity)
	}
	if leaf.Cert.KeyUsage&x509.KeyUsageDigitalSignature == 0 {
		t.Fatal("leaf KeyUsage missing DigitalSignature")
	}

	// SAN set: given hosts classified into IP vs DNS plus defaults.
	dnsSet := map[string]bool{}
	for _, d := range leaf.Cert.DNSNames {
		dnsSet[d] = true
	}
	ipSet := map[string]bool{}
	for _, ip := range leaf.Cert.IPAddresses {
		ipSet[ip.String()] = true
	}
	for _, want := range []string{"relay.example.com", "localhost"} {
		if !dnsSet[want] {
			t.Errorf("DNS SAN missing %q (have %v)", want, leaf.Cert.DNSNames)
		}
	}
	for _, want := range []string{"203.0.113.10", "127.0.0.1", "::1"} {
		if !ipSet[want] {
			t.Errorf("IP SAN missing %q (have %v)", want, leaf.Cert.IPAddresses)
		}
	}
	if len(dnsSet) != len(leaf.Cert.DNSNames) || len(ipSet) != len(leaf.Cert.IPAddresses) {
		t.Error("duplicate SAN entries")
	}
	if len(leaf.Cert.DNSNames) != 2 || len(leaf.Cert.IPAddresses) != 3 {
		t.Errorf("unexpected SAN counts: dns=%v ips=%v", leaf.Cert.DNSNames, leaf.Cert.IPAddresses)
	}

	// Chain verifies against the CA for every SAN and fails for others/wrong CA.
	pool := x509.NewCertPool()
	pool.AddCert(ca.Cert)
	for _, name := range []string{"203.0.113.10", "relay.example.com", "localhost", "127.0.0.1", "::1"} {
		if _, err := leaf.Cert.Verify(x509.VerifyOptions{Roots: pool, DNSName: name, CurrentTime: now, KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}); err != nil {
			t.Errorf("verify for %q: %v", name, err)
		}
	}
	for _, name := range []string{"198.51.100.1", "other.example.com"} {
		if _, err := leaf.Cert.Verify(x509.VerifyOptions{Roots: pool, DNSName: name, CurrentTime: now}); err == nil {
			t.Errorf("verify for %q unexpectedly succeeded", name)
		}
	}
	otherCA, err := certgen.GenerateCA(now)
	if err != nil {
		t.Fatal(err)
	}
	otherPool := x509.NewCertPool()
	otherPool.AddCert(otherCA.Cert)
	if _, err := leaf.Cert.Verify(x509.VerifyOptions{Roots: otherPool, DNSName: "relay.example.com", CurrentTime: now}); err == nil {
		t.Error("leaf verified against the wrong CA")
	}
	// Expired check.
	if _, err := leaf.Cert.Verify(x509.VerifyOptions{Roots: pool, DNSName: "relay.example.com", CurrentTime: now.Add(wantValidity + time.Hour)}); err == nil {
		t.Error("expired leaf verified")
	}
}

func TestPEMRoundTripAndLoadCA(t *testing.T) {
	now := time.Now()
	ca, err := certgen.GenerateCA(now)
	if err != nil {
		t.Fatal(err)
	}
	loaded, err := certgen.LoadCA(ca.CertPEM, ca.KeyPEM)
	if err != nil {
		t.Fatalf("LoadCA: %v", err)
	}
	if certgen.FingerprintHex(loaded.Cert) != certgen.FingerprintHex(ca.Cert) {
		t.Fatal("loaded CA fingerprint differs")
	}
	if _, err := certgen.LoadCA(ca.CertPEM, []byte("garbage")); err == nil {
		t.Fatal("LoadCA with garbage key must fail")
	}
	if _, err := certgen.ParseCertPEM([]byte("garbage")); err == nil {
		t.Fatal("ParseCertPEM garbage must fail")
	}
}

func TestReissueKeepsCAAndChangesOnlyLeaf(t *testing.T) {
	t0 := time.Unix(1_800_000_000, 0)
	ca, err := certgen.GenerateCA(t0)
	if err != nil {
		t.Fatal(err)
	}
	leaf1, err := certgen.IssueServerCert(ca, []string{"203.0.113.10"}, t0)
	if err != nil {
		t.Fatal(err)
	}
	// Re-load the CA from PEM like `reissue-cert` does and issue at a later time
	// with a new public IP.
	loaded, err := certgen.LoadCA(ca.CertPEM, ca.KeyPEM)
	if err != nil {
		t.Fatal(err)
	}
	t1 := t0.Add(30 * 24 * time.Hour)
	leaf2, err := certgen.IssueServerCert(loaded, []string{"198.51.100.20", "relay.example.com"}, t1)
	if err != nil {
		t.Fatal(err)
	}
	if certgen.FingerprintHex(loaded.Cert) != certgen.FingerprintHex(ca.Cert) {
		t.Fatal("CA changed across reload")
	}
	if leaf1.Cert.SerialNumber.Cmp(leaf2.Cert.SerialNumber) == 0 {
		t.Fatal("reissue reused the leaf serial number")
	}
	if certgen.FingerprintHex(leaf1.Cert) == certgen.FingerprintHex(leaf2.Cert) {
		t.Fatal("reissue produced an identical leaf")
	}
	pool := x509.NewCertPool()
	pool.AddCert(ca.Cert)
	// The old leaf is untouched and still valid for the old IP...
	if _, err := leaf1.Cert.Verify(x509.VerifyOptions{Roots: pool, DNSName: "203.0.113.10", CurrentTime: t1}); err != nil {
		t.Fatalf("old leaf should still verify for old IP: %v", err)
	}
	// ...the new leaf verifies for the new IP/DNS under the same CA.
	for _, name := range []string{"198.51.100.20", "relay.example.com"} {
		if _, err := leaf2.Cert.Verify(x509.VerifyOptions{Roots: pool, DNSName: name, CurrentTime: t1}); err != nil {
			t.Fatalf("new leaf for %q: %v", name, err)
		}
	}
	if _, err := leaf2.Cert.Verify(x509.VerifyOptions{Roots: pool, DNSName: "203.0.113.10", CurrentTime: t1}); err == nil {
		t.Fatal("new leaf should no longer cover the old IP")
	}
}

func TestNormalizeHosts(t *testing.T) {
	dns, ips, err := certgen.NormalizeHosts([]string{"Relay.Example.COM.", "203.0.113.7", "[2001:db8::1]", "localhost", "203.0.113.7"})
	if err != nil {
		t.Fatalf("NormalizeHosts: %v", err)
	}
	wantDNS := []string{"relay.example.com", "localhost"} // localhost deduped
	if len(dns) != len(wantDNS) {
		t.Fatalf("dns = %v, want %v", dns, wantDNS)
	}
	for i := range wantDNS {
		if dns[i] != wantDNS[i] {
			t.Fatalf("dns = %v, want %v", dns, wantDNS)
		}
	}
	wantIPs := []string{"203.0.113.7", "2001:db8::1", "127.0.0.1", "::1"}
	if len(ips) != len(wantIPs) {
		t.Fatalf("ips = %v, want %v", ips, wantIPs)
	}
	for i := range wantIPs {
		if ips[i].String() != wantIPs[i] {
			t.Fatalf("ips = %v, want %v", ips, wantIPs)
		}
	}
	for _, bad := range [][]string{{}, {""}, {"bad host"}, {"-bad.example.com"}, {"exa_mple.com"}} {
		if _, _, err := certgen.NormalizeHosts(bad); err == nil {
			t.Errorf("NormalizeHosts(%q) unexpectedly succeeded", bad)
		}
	}
	if net.ParseIP(ips[0].String()) == nil {
		t.Fatal("expected IP")
	}
}

func TestFingerprintHelpers(t *testing.T) {
	ca, err := certgen.GenerateCA(time.Now())
	if err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256(ca.Cert.Raw)
	if got := certgen.Fingerprint(ca.Cert); got != sum {
		t.Fatal("Fingerprint != SHA-256(Raw)")
	}
	hexSum := hex.EncodeToString(sum[:])
	if got := certgen.FingerprintHex(ca.Cert); got != hexSum {
		t.Fatalf("FingerprintHex = %q", got)
	}
	if got := certgen.FingerprintShort(ca.Cert); got != hexSum[:16] {
		t.Fatalf("FingerprintShort = %q, want %q", got, hexSum[:16])
	}
	colon := certgen.FingerprintColon(ca.Cert)
	if len(colon) != 32*3-1 || colon[2] != ':' {
		t.Fatalf("FingerprintColon = %q", colon)
	}
	if runtime.GOOS != "windows" {
		t.Log("colon fingerprint:", colon)
	}
}
