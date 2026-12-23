// Command audiodrop-agent is the optional AudioDrop Relay server-side audio
// agent: it joins a room as a normal participant, publishes configured audio
// sources (tone / wav48 / exec) and can record subscribed streams to Ogg Opus
// files.
//
// Encoding uses libopus through cgo; the binary must be built on Linux with
// libopus development headers (see relay/README.md). On other platforms this
// command compiles with a stub encoder that reports an error when publishing
// is configured.
package main

import (
	"context"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/signal"
	"syscall"

	"github.com/sheenling/AudioDrop/relay/internal/agent"
	"github.com/sheenling/AudioDrop/relay/internal/opus"
	"github.com/sheenling/AudioDrop/relay/internal/version"
)

const defaultConfigPath = "/etc/audiodrop/agent.json"

// exitPermanent is returned when the server rejects the agent permanently. The systemd unit
// sets RestartPreventExitStatus=78 so systemd does not restart it.
const exitPermanent = 78

func main() {
	os.Exit(run(os.Args[1:], os.Stdout, os.Stderr))
}

func run(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("audiodrop-agent", flag.ContinueOnError)
	fs.SetOutput(stderr)
	configPath := fs.String("config", defaultConfigPath, "path to agent.json")
	showVersion := fs.Bool("version", false, "print version and exit")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if fs.NArg() > 0 {
		fmt.Fprintln(stderr, "audiodrop-agent: unexpected positional arguments")
		return 2
	}
	if *showVersion {
		fmt.Fprintln(stdout, version.Version)
		return 0
	}

	log := slog.New(slog.NewTextHandler(stderr, &slog.HandlerOptions{Level: slog.LevelInfo}))
	cfg, err := agent.LoadConfig(*configPath)
	if err != nil {
		fmt.Fprintf(stderr, "audiodrop-agent: %v\n", err)
		return 1
	}
	if len(cfg.Publish) > 0 && !opus.Available() {
		fmt.Fprintln(stderr, "audiodrop-agent: this binary was built without libopus; publishing requires a Linux build with cgo and libopus (pkg-config opus)")
		return 1
	}
	ag, err := agent.New(cfg, agent.Options{Logger: log})
	if err != nil {
		fmt.Fprintf(stderr, "audiodrop-agent: %v\n", err)
		return 1
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	log.Info("audiodrop-agent starting", "version", version.Version, "config", *configPath,
		"room", ag.Room(), "identity", ag.Identity(), "publish", len(cfg.Publish), "record", cfg.Record.Enabled)
	if err := ag.Run(ctx); err != nil {
		log.Error("agent stopped with error", "err", err)
		if agent.IsPermanentError(err) {
			// Permanent server rejection (bad token, replaced identity, ...): a distinct exit
			// code that the systemd unit lists in RestartPreventExitStatus, so the service
			// does not flap in a restart loop.
			return exitPermanent
		}
		return 1
	}
	log.Info("audiodrop-agent stopped")
	return 0
}
