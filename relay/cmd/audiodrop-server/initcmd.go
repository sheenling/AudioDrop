package main

import (
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
	"github.com/sheenling/AudioDrop/relay/internal/fsutil"
	"github.com/sheenling/AudioDrop/relay/internal/server"
	"github.com/sheenling/AudioDrop/relay/internal/token"
)

// defaultConfigDir is where server keys, certificate and server.json live on a
// Linux install.
const defaultConfigDir = "/etc/audiodrop"

// File permissions fixed by the relay plan (§5).
const (
	dirPerm        os.FileMode = 0o750
	caKeyPerm      os.FileMode = 0o600
	caCertPerm     os.FileMode = 0o644
	serverCertPerm os.FileMode = 0o644
	serverKeyPerm  os.FileMode = 0o640
	configFilePerm os.FileMode = 0o640
)

// layout resolves the configuration files inside --dir.
type layout struct {
	Dir        string
	CAKey      string
	CACert     string
	ServerKey  string
	ServerCert string
	TokenKey   string
	ServerJSON string
}

func newLayout(dir string) layout {
	return layout{
		Dir:        dir,
		CAKey:      filepath.Join(dir, "ca.key"),
		CACert:     filepath.Join(dir, "ca.pem"),
		ServerKey:  filepath.Join(dir, "server.key"),
		ServerCert: filepath.Join(dir, "server.pem"),
		TokenKey:   filepath.Join(dir, "token.key"),
		ServerJSON: filepath.Join(dir, "server.json"),
	}
}

// cleanHost trims spaces and IPv6 brackets from a --host value.
func cleanHost(h string) string {
	h = strings.TrimSpace(h)
	if strings.HasPrefix(h, "[") && strings.HasSuffix(h, "]") {
		h = strings.TrimSuffix(strings.TrimPrefix(h, "["), "]")
	}
	return h
}

func runInit(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("init", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dir := fs.String("dir", defaultConfigDir, "configuration directory")
	port := fs.Int("port", 443, "public TCP port advertised in server.json and invites")
	var hosts stringList
	fs.Var(&hosts, "host", "public IP or DNS name for the server certificate SAN (repeatable)")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if fs.NArg() > 0 {
		fmt.Fprintln(stderr, "init: unexpected positional arguments")
		return 2
	}
	if len(hosts) == 0 {
		fmt.Fprintln(stderr, "init: at least one --host is required (public IP and/or DNS name)")
		return 2
	}
	if *port < 1 || *port > 65535 {
		fmt.Fprintf(stderr, "init: invalid --port %d\n", *port)
		return 2
	}
	if _, _, err := certgen.NormalizeHosts(hosts); err != nil {
		fmt.Fprintf(stderr, "init: %v\n", err)
		return 2
	}
	if strings.TrimSpace(*dir) == "" {
		fmt.Fprintln(stderr, "init: --dir must not be empty")
		return 2
	}

	l := newLayout(*dir)
	for _, p := range []string{l.CAKey, l.CACert, l.ServerKey, l.ServerCert, l.TokenKey, l.ServerJSON} {
		if _, err := os.Stat(p); err == nil {
			fmt.Fprintf(stderr, "init: %s already exists; refusing to overwrite an initialized directory\n", p)
			return 1
		} else if !errors.Is(err, os.ErrNotExist) {
			fmt.Fprintf(stderr, "init: %v\n", err)
			return 1
		}
	}

	now := time.Now()
	ca, err := certgen.GenerateCA(now)
	if err != nil {
		fmt.Fprintf(stderr, "init: %v\n", err)
		return 1
	}
	leaf, err := certgen.IssueServerCert(ca, hosts, now)
	if err != nil {
		fmt.Fprintf(stderr, "init: %v\n", err)
		return 1
	}
	key, err := token.GenerateKey()
	if err != nil {
		fmt.Fprintf(stderr, "init: %v\n", err)
		return 1
	}
	cfg := &server.Config{
		Listen:       fmt.Sprintf(":%d", *port),
		PublicHost:   cleanHost(hosts[0]),
		PublicPort:   *port,
		CertFile:     l.ServerCert,
		KeyFile:      l.ServerKey,
		TokenKeyFile: l.TokenKey,
		Limits:       server.DefaultLimits(),
	}
	cfgJSON, err := cfg.MarshalJSONIndent()
	if err != nil {
		fmt.Fprintf(stderr, "init: %v\n", err)
		return 1
	}

	if err := fsutil.EnsureDir(l.Dir, dirPerm, fsutil.OwnerService); err != nil {
		fmt.Fprintf(stderr, "init: create %s: %v\n", l.Dir, err)
		return 1
	}

	type fileSpec struct {
		name  string
		path  string
		data  []byte
		perm  os.FileMode
		owner string
	}
	specs := []fileSpec{
		{"ca.key", l.CAKey, ca.KeyPEM, caKeyPerm, fsutil.OwnerRoot},
		{"ca.pem", l.CACert, ca.CertPEM, caCertPerm, fsutil.OwnerRoot},
		{"server.key", l.ServerKey, leaf.KeyPEM, serverKeyPerm, fsutil.OwnerService},
		{"server.pem", l.ServerCert, leaf.CertPEM, serverCertPerm, fsutil.OwnerService},
		{"token.key", l.TokenKey, key, token.KeyFilePerm, fsutil.OwnerService},
		{"server.json", l.ServerJSON, cfgJSON, configFilePerm, fsutil.OwnerService},
	}
	var written []string
	for _, sp := range specs {
		if err := fsutil.WriteFileAtomic(sp.path, sp.data, sp.perm, sp.owner); err != nil {
			fmt.Fprintf(stderr, "init: write %s: %v\n", sp.path, err)
			for _, p := range written {
				_ = os.Remove(p)
			}
			return 1
		}
		written = append(written, sp.path)
	}

	fmt.Fprintf(stdout, "Initialized AudioDrop Relay configuration in %s\n", l.Dir)
	fmt.Fprintf(stdout, "  listen:        %s\n", cfg.Listen)
	fmt.Fprintf(stdout, "  public host:   %s\n", cfg.PublicHost)
	fmt.Fprintf(stdout, "  public port:   %d\n", cfg.PublicPort)
	fmt.Fprintf(stdout, "  files:         ca.key ca.pem server.key server.pem token.key server.json\n")
	fmt.Fprintf(stdout, "  CA SHA-256:         %s\n", certgen.FingerprintColon(ca.Cert))
	fmt.Fprintf(stdout, "  CA SHA-256 (short): %s\n", certgen.FingerprintShort(ca.Cert))
	fmt.Fprintf(stdout, "  server SHA-256:     %s\n", certgen.FingerprintColon(leaf.Cert))
	fmt.Fprintln(stdout, "Keep ca.key private (root only). Invite codes embed ca.pem and a signed token.")
	fmt.Fprintln(stdout, "Next: open the TCP port in your firewall, restart audiodrop-server, then run:")
	fmt.Fprintf(stdout, "  audiodrop-server invite --dir %s --room home --id device1 --pub --sub\n", l.Dir)
	if !fsutil.ServiceGroupAvailable() {
		fmt.Fprintln(stderr, "warning: group \"audiodrop\" does not exist; files were not chowned to root:audiodrop.")
		fmt.Fprintln(stderr, "         create the group (install.sh does this) and run: chown root:audiodrop server.pem server.key token.key server.json")
	}
	return 0
}

func runReissueCert(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("reissue-cert", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dir := fs.String("dir", defaultConfigDir, "configuration directory")
	var hosts stringList
	fs.Var(&hosts, "host", "public IP or DNS name for the new server certificate SAN (repeatable)")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if fs.NArg() > 0 {
		fmt.Fprintln(stderr, "reissue-cert: unexpected positional arguments")
		return 2
	}
	if len(hosts) == 0 {
		fmt.Fprintln(stderr, "reissue-cert: at least one --host is required")
		return 2
	}
	if _, _, err := certgen.NormalizeHosts(hosts); err != nil {
		fmt.Fprintf(stderr, "reissue-cert: %v\n", err)
		return 2
	}

	l := newLayout(*dir)
	caCertPEM, err := os.ReadFile(l.CACert)
	if err != nil {
		fmt.Fprintf(stderr, "reissue-cert: %v\n", err)
		return 1
	}
	caKeyPEM, err := os.ReadFile(l.CAKey)
	if err != nil {
		fmt.Fprintf(stderr, "reissue-cert: %v\n", err)
		return 1
	}
	ca, err := certgen.LoadCA(caCertPEM, caKeyPEM)
	if err != nil {
		fmt.Fprintf(stderr, "reissue-cert: %v\n", err)
		return 1
	}
	leaf, err := certgen.IssueServerCert(ca, hosts, time.Now())
	if err != nil {
		fmt.Fprintf(stderr, "reissue-cert: %v\n", err)
		return 1
	}
	// Read the current key first so a failure writing the certificate can put the old key back
	// (key and certificate are two files; a half-applied pair would fail at the next start).
	oldKeyPEM, oldKeyErr := os.ReadFile(l.ServerKey)
	if err := fsutil.WriteFileAtomic(l.ServerKey, leaf.KeyPEM, serverKeyPerm, fsutil.OwnerService); err != nil {
		fmt.Fprintf(stderr, "reissue-cert: write %s: %v\n", l.ServerKey, err)
		return 1
	}
	if err := fsutil.WriteFileAtomic(l.ServerCert, leaf.CertPEM, serverCertPerm, fsutil.OwnerService); err != nil {
		fmt.Fprintf(stderr, "reissue-cert: write %s: %v\n", l.ServerCert, err)
		if oldKeyErr == nil {
			if rerr := fsutil.WriteFileAtomic(l.ServerKey, oldKeyPEM, serverKeyPerm, fsutil.OwnerService); rerr != nil {
				fmt.Fprintf(stderr, "reissue-cert: could not restore the previous server.key: %v\n", rerr)
			} else {
				fmt.Fprintln(stderr, "reissue-cert: restored the previous server.key")
			}
		}
		return 1
	}
	fmt.Fprintln(stdout, "Reissued server certificate.")
	fmt.Fprintf(stdout, "  CA SHA-256 (unchanged): %s\n", certgen.FingerprintColon(ca.Cert))
	fmt.Fprintf(stdout, "  CA SHA-256 (short):     %s\n", certgen.FingerprintShort(ca.Cert))
	fmt.Fprintf(stdout, "  new server SHA-256:     %s\n", certgen.FingerprintColon(leaf.Cert))
	fmt.Fprintln(stdout, "Existing clients that trust this CA keep working; restart audiodrop-server to apply:")
	fmt.Fprintln(stdout, "  systemctl restart audiodrop-server")
	return 0
}

func runRotateTokenKey(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("rotate-token-key", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dir := fs.String("dir", defaultConfigDir, "configuration directory")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if fs.NArg() > 0 {
		fmt.Fprintln(stderr, "rotate-token-key: unexpected positional arguments")
		return 2
	}
	l := newLayout(*dir)
	if st, err := os.Stat(l.Dir); err != nil || !st.IsDir() {
		fmt.Fprintf(stderr, "rotate-token-key: %s is not a directory (run init first)\n", l.Dir)
		return 1
	}
	key, err := token.GenerateKey()
	if err != nil {
		fmt.Fprintf(stderr, "rotate-token-key: %v\n", err)
		return 1
	}
	if err := token.SaveKeyFile(l.TokenKey, key); err != nil {
		fmt.Fprintf(stderr, "rotate-token-key: write %s: %v\n", l.TokenKey, err)
		return 1
	}
	fmt.Fprintln(stdout, "Rotated token.key (32 random bytes, mode 0640).")
	fmt.Fprintln(stdout, "All previously issued invite codes become invalid once the server restarts.")
	fmt.Fprintln(stdout, "Restart audiodrop-server to apply, then issue new invites:")
	fmt.Fprintln(stdout, "  systemctl restart audiodrop-server")
	fmt.Fprintf(stdout, "  audiodrop-server invite --dir %s --room <room> --id <id> --pub --sub\n", l.Dir)
	return 0
}
