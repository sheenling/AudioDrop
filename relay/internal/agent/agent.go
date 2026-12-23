package agent

import (
	"context"
	"crypto/x509"
	"errors"
	"fmt"
	"log/slog"
	"math/rand"
	"net"
	"os"
	"strconv"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
	"github.com/sheenling/AudioDrop/relay/internal/client"
	"github.com/sheenling/AudioDrop/relay/internal/opus"
	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/token"
)

// Default reconnect backoff bounds (0.5/1/2/4/8 s with +/-20% jitter).
const (
	DefaultMinBackoff = 500 * time.Millisecond
	DefaultMaxBackoff = 8 * time.Second
)

// Encoder is the Opus encoder interface used by the agent. The default
// implementation wraps libopus through internal/opus; tests can inject a
// fake encoder on platforms without libopus.
type Encoder interface {
	SetBitrate(bps int) error
	Encode(pcm []int16, frameSamplesPerChannel int) ([]byte, error)
	Close() error
}

// EncoderFactory creates an encoder for 48 kHz audio with 1 or 2 channels.
type EncoderFactory func(sampleRate, channels int) (Encoder, error)

func defaultEncoderFactory(sampleRate, channels int) (Encoder, error) {
	enc, err := opus.NewEncoder(sampleRate, channels)
	if err != nil {
		return nil, err
	}
	return enc, nil
}

// Options tunes an Agent. Zero values select defaults.
type Options struct {
	Logger     *slog.Logger
	NewEncoder EncoderFactory
	MinBackoff time.Duration
	MaxBackoff time.Duration
}

// Agent is a relay room participant that publishes configured sources and
// optionally records subscribed streams.
type Agent struct {
	cfg        Config
	log        *slog.Logger
	newEncoder EncoderFactory
	minBackoff time.Duration
	maxBackoff time.Duration

	invite   *token.Invite
	ca       *x509.Certificate
	room     string
	identity string
	dialHost string
	dialPort int
	recorder *Recorder
}

// New validates cfg, resolves the invite, CA and dial address and prepares the
// recordings directory when recording is enabled.
func New(cfg *Config, opts Options) (*Agent, error) {
	if cfg == nil {
		return nil, errors.New("agent: nil config")
	}
	c := *cfg
	c.Publish = append([]PublishConfig(nil), cfg.Publish...)
	c.Record.Streams = append([]string(nil), cfg.Record.Streams...)
	c.Normalize()
	if err := c.Validate(); err != nil {
		return nil, err
	}
	inv, invCA, err := token.ParseInvite(c.Invite)
	if err != nil {
		return nil, fmt.Errorf("agent: invite: %w", err)
	}
	claims, err := token.PeekClaims(inv.Token)
	if err != nil {
		return nil, fmt.Errorf("agent: invite token: %w", err)
	}
	ca := invCA
	if c.CAFile != "" {
		data, err := os.ReadFile(c.CAFile)
		if err != nil {
			return nil, fmt.Errorf("agent: read ca_file: %w", err)
		}
		parsed, err := certgen.ParseCertPEM(data)
		if err != nil {
			return nil, fmt.Errorf("agent: parse ca_file: %w", err)
		}
		ca = parsed
	}
	host, port := inv.Host, inv.Port
	if c.Server != "" {
		h, portStr, err := net.SplitHostPort(c.Server)
		if err != nil {
			return nil, fmt.Errorf("agent: server %q: %w", c.Server, err)
		}
		p, err := strconv.Atoi(portStr)
		if err != nil || p < 1 || p > 65535 {
			return nil, fmt.Errorf("agent: server %q has an invalid port", c.Server)
		}
		host, port = h, p
	}
	log := opts.Logger
	if log == nil {
		log = slog.New(slog.NewTextHandler(os.Stderr, nil))
	}
	newEnc := opts.NewEncoder
	if newEnc == nil {
		newEnc = defaultEncoderFactory
	}
	minB := opts.MinBackoff
	if minB <= 0 {
		minB = DefaultMinBackoff
	}
	maxB := opts.MaxBackoff
	if maxB < minB {
		maxB = DefaultMaxBackoff
		if maxB < minB {
			maxB = minB
		}
	}
	a := &Agent{
		cfg:        c,
		log:        log,
		newEncoder: newEnc,
		minBackoff: minB,
		maxBackoff: maxB,
		invite:     inv,
		ca:         ca,
		room:       claims.Room,
		identity:   claims.ID,
		dialHost:   host,
		dialPort:   port,
	}
	if c.Record.Enabled {
		rec, err := NewRecorder(c.Record.Dir, log)
		if err != nil {
			return nil, fmt.Errorf("agent: %w", err)
		}
		a.recorder = rec
	}
	return a, nil
}

// Room returns the room name from the invite token.
func (a *Agent) Room() string { return a.room }

// Identity returns the client identity from the invite token.
func (a *Agent) Identity() string { return a.identity }

// Run connects, publishes and records until ctx is canceled. Dropped
// connections are retried with exponential backoff (0.5/1/2/4/8 s, +/-20%
// jitter, reset after a session that stayed up for at least 5 s).
func (a *Agent) Run(ctx context.Context) error {
	backoff := a.minBackoff
	for {
		if ctx.Err() != nil {
			return nil
		}
		connected, err := a.runOnce(ctx)
		if ctx.Err() != nil {
			return nil
		}
		if se, ok := client.AsServerError(err); ok && isTerminalServerError(se.Code) {
			// Permanent: a bad token / replaced session / unsupported protocol cannot be fixed by
			// reconnecting; stop retrying and report the error to the supervisor.
			a.log.Error("relay rejected the agent permanently; not retrying", "code", se.Code.String(), "message", se.Message)
			return err
		}
		// Reset the backoff only for sessions that stayed connected for >= 5 s; a slow or
		// stalled Dial (up to the 10 s dial timeout) must not count as a healthy session.
		if connected >= 5*time.Second {
			backoff = a.minBackoff
		}
		wait := jitterDuration(backoff)
		a.log.Warn("relay connection ended; reconnecting", "err", err, "backoff", wait.Round(time.Millisecond))
		if !sleepCtx(ctx, wait) {
			return nil
		}
		backoff *= 2
		if backoff > a.maxBackoff {
			backoff = a.maxBackoff
		}
	}
}

// IsPermanentError reports whether Run returned because the server rejected the agent
// permanently (bad token, replaced session, unsupported protocol, ...). A supervisor
// should not restart the agent for such an error.
func IsPermanentError(err error) bool {
	se, ok := client.AsServerError(err)
	return ok && isTerminalServerError(se.Code)
}

// isTerminalServerError reports whether a server ERROR is permanent for this invite: transient
// conditions (auth window, temporary limit, server heartbeat timeout) are retried with backoff,
// anything else (bad token, replaced, forbidden, unsupported, protocol error) stops the agent.
func isTerminalServerError(code pb.Error_Code) bool {
	switch code {
	case pb.Error_AUTH_TIMEOUT, pb.Error_LIMIT_EXCEEDED, pb.Error_TIMEOUT:
		return false
	default:
		return true
	}
}

// jitterDuration returns d * (0.8 .. 1.2).
func jitterDuration(d time.Duration) time.Duration {
	if d <= 0 {
		return 0
	}
	f := 0.8 + 0.4*rand.Float64()
	return time.Duration(float64(d) * f)
}
