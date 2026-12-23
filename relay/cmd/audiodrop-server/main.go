// Command audiodrop-server is the AudioDrop Relay server binary.
//
// Subcommands:
//
//	init --dir DIR --host HOST [--host ...] [--port 443]
//	reissue-cert --dir DIR --host HOST [--host ...]
//	rotate-token-key --dir DIR
//	serve --config /etc/audiodrop/server.json
//	invite --dir DIR --room R --id ID [--pub] [--sub] [--days 180] [--host H] [--port P]
//	version
package main

import (
	"fmt"
	"io"
	"log/slog"
	"os"

	"github.com/sheenling/AudioDrop/relay/internal/version"
)

func usage(w io.Writer) {
	fmt.Fprintf(w, `audiodrop-server %s - AudioDrop Relay server

Usage:
  audiodrop-server init --dir DIR --host HOST [--host ...] [--port 443]
  audiodrop-server reissue-cert --dir DIR --host HOST [--host ...]
  audiodrop-server rotate-token-key --dir DIR
  audiodrop-server serve --config FILE
  audiodrop-server invite --dir DIR --room ROOM --id ID [--pub] [--sub] [--days 180] [--host HOST] [--port PORT]
  audiodrop-server version
`, version.Version)
}

func main() {
	os.Exit(run(os.Args[1:], os.Stdout, os.Stderr))
}

func run(args []string, stdout, stderr io.Writer) int {
	if len(args) == 0 {
		usage(stderr)
		return 2
	}
	switch args[0] {
	case "init":
		return runInit(args[1:], stdout, stderr)
	case "reissue-cert":
		return runReissueCert(args[1:], stdout, stderr)
	case "rotate-token-key":
		return runRotateTokenKey(args[1:], stdout, stderr)
	case "serve":
		return runServe(args[1:], stdout, stderr)
	case "invite":
		return runInvite(args[1:], stdout, stderr)
	case "version":
		if len(args) > 1 {
			fmt.Fprintln(stderr, "version takes no arguments")
			return 2
		}
		fmt.Fprintln(stdout, version.Version)
		return 0
	case "help", "-h", "--help":
		usage(stdout)
		return 0
	default:
		fmt.Fprintf(stderr, "unknown subcommand %q\n\n", args[0])
		usage(stderr)
		return 2
	}
}

// stringList is a repeatable string flag.
type stringList []string

func (s *stringList) String() string { return fmt.Sprintf("%v", []string(*s)) }

func (s *stringList) Set(v string) error {
	*s = append(*s, v)
	return nil
}

func newLogger(stderr io.Writer) *slog.Logger {
	return slog.New(slog.NewTextHandler(stderr, &slog.HandlerOptions{Level: slog.LevelInfo}))
}
