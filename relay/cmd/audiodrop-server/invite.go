package main

import (
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
	"github.com/sheenling/AudioDrop/relay/internal/server"
	"github.com/sheenling/AudioDrop/relay/internal/token"
)

func runInvite(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("invite", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dir := fs.String("dir", defaultConfigDir, "configuration directory")
	room := fs.String("room", "", "room name")
	id := fs.String("id", "", "client identity inside the room")
	pub := fs.Bool("pub", false, "grant the publish role")
	sub := fs.Bool("sub", false, "grant the subscribe role")
	days := fs.Int("days", 180, "token validity in days")
	hostFlag := fs.String("host", "", "server host to embed (default: public_host from server.json)")
	portFlag := fs.Int("port", 0, "server port to embed (default: public_port from server.json)")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if fs.NArg() > 0 {
		fmt.Fprintln(stderr, "invite: unexpected positional arguments")
		return 2
	}
	if strings.TrimSpace(*room) == "" || strings.TrimSpace(*id) == "" {
		fmt.Fprintln(stderr, "invite: --room and --id are required")
		return 2
	}
	if !*pub && !*sub {
		fmt.Fprintln(stderr, "invite: at least one of --pub or --sub is required")
		return 2
	}
	if *days < 1 || *days > 3650 {
		fmt.Fprintf(stderr, "invite: --days must be between 1 and 3650 (got %d)\n", *days)
		return 2
	}

	l := newLayout(*dir)
	cfg, err := server.LoadConfig(l.ServerJSON)
	if err != nil {
		fmt.Fprintf(stderr, "invite: %v\n", err)
		return 1
	}
	caPEM, err := os.ReadFile(l.CACert)
	if err != nil {
		fmt.Fprintf(stderr, "invite: %v\n", err)
		return 1
	}
	ca, err := certgen.ParseCertPEM(caPEM)
	if err != nil {
		fmt.Fprintf(stderr, "invite: parse %s: %v\n", l.CACert, err)
		return 1
	}
	key, err := token.LoadKeyFile(l.TokenKey)
	if err != nil {
		fmt.Fprintf(stderr, "invite: %v\n", err)
		return 1
	}

	host := strings.TrimSpace(*hostFlag)
	if host == "" {
		host = cfg.PublicHost
	}
	host = cleanHost(host)
	if host == "" {
		fmt.Fprintln(stderr, "invite: no host: pass --host or set public_host in server.json")
		return 1
	}
	port := *portFlag
	if port == 0 {
		port = cfg.PublicPort
	}
	if port < 1 || port > 65535 {
		fmt.Fprintf(stderr, "invite: invalid port %d (pass --port or set public_port in server.json)\n", port)
		return 1
	}

	now := time.Now()
	claims := token.Claims{
		Room: *room,
		ID:   *id,
		Pub:  *pub,
		Sub:  *sub,
		Iat:  now.Unix(),
		Exp:  now.Add(time.Duration(*days) * 24 * time.Hour).Unix(),
	}
	tok, err := token.Issue(key, claims)
	if err != nil {
		fmt.Fprintf(stderr, "invite: %v\n", err)
		return 1
	}
	code, err := token.EncodeInvite(host, port, ca.Raw, tok)
	if err != nil {
		fmt.Fprintf(stderr, "invite: %v\n", err)
		return 1
	}

	grants := make([]string, 0, 2)
	if *pub {
		grants = append(grants, "pub")
	}
	if *sub {
		grants = append(grants, "sub")
	}
	fmt.Fprintf(stdout, "Room:        %s\n", *room)
	fmt.Fprintf(stdout, "Identity:    %s\n", *id)
	fmt.Fprintf(stdout, "Grants:      %s\n", strings.Join(grants, ","))
	fmt.Fprintf(stdout, "Expires:     %s (%d days)\n", time.Unix(claims.Exp, 0).UTC().Format(time.RFC3339), *days)
	fmt.Fprintf(stdout, "Server:      %s\n", net.JoinHostPort(host, strconv.Itoa(port)))
	fmt.Fprintf(stdout, "CA SHA-256:  %s\n", certgen.FingerprintColon(ca))
	fmt.Fprintf(stdout, "CA short:    %s\n", certgen.FingerprintShort(ca))
	fmt.Fprintln(stdout, "Invite code (paste into AudioDrop):")
	fmt.Fprintln(stdout, code)
	return 0
}
