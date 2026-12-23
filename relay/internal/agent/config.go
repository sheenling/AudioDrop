// Package agent implements audiodrop-agent, the optional AudioDrop Relay
// participant that publishes server-side audio sources (tone, wav48, exec) and
// records subscribed streams to Ogg Opus files.
package agent

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"

	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/token"
)

// Defaults for agent.json fields.
const (
	DefaultRecordDir  = "/var/lib/audiodrop/recordings"
	DefaultFrameMs    = 10
	DefaultBitrateBps = 96000
	DefaultToneFreqHz = 440.0

	MinBitrateBps = 6000
	MaxBitrateBps = 256000
	MinGain       = 0.0
	MaxGain       = 2.0
)

// Config is the on-disk agent.json configuration.
type Config struct {
	// Server optionally overrides the address:port used to reach the relay
	// (useful for a local agent connecting to 127.0.0.1). Defaults to the
	// host:port embedded in Invite.
	Server string `json:"server"`
	// CAFile optionally overrides the CA certificate embedded in Invite.
	CAFile string `json:"ca_file"`
	// Invite is the AD1.... invite code (host, port, CA, token).
	Invite string `json:"invite"`
	// Publish lists the audio sources this agent publishes.
	Publish []PublishConfig `json:"publish"`
	// Record configures Ogg Opus recording of subscribed streams.
	Record RecordConfig `json:"record"`
}

// PublishConfig describes one published stream.
type PublishConfig struct {
	Label      string   `json:"label"`
	Source     string   `json:"source"`                // "tone" | "wav48" | "exec"
	FreqHz     float64  `json:"freq_hz,omitempty"`     // tone: sine frequency (default 440)
	Channels   int      `json:"channels,omitempty"`    // tone/exec: 1 or 2 (default 1); wav48: from the file
	Path       string   `json:"path,omitempty"`        // wav48: WAV file path
	Cmd        []string `json:"cmd,omitempty"`         // exec: command and arguments
	Loop       bool     `json:"loop,omitempty"`        // wav48: restart at EOF instead of ending
	Gain       *float64 `json:"gain,omitempty"`        // volume 0..2 (default 1.0); nil means default
	FrameMs    int      `json:"frame_ms,omitempty"`    // 10 or 20 (default 10)
	BitrateBps int      `json:"bitrate_bps,omitempty"` // 6000..256000 (default 96000)
}

// RecordConfig describes recording of subscribed streams.
type RecordConfig struct {
	Enabled bool     `json:"enabled"`
	Dir     string   `json:"dir"`     // default /var/lib/audiodrop/recordings
	Streams []string `json:"streams"` // "*" or label/identity/source_kind names; empty means ["*"]
}

// LoadConfig reads agent.json, applies defaults and validates it.
func LoadConfig(path string) (*Config, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("agent: read config: %w", err)
	}
	var cfg Config
	if err := json.Unmarshal(data, &cfg); err != nil {
		return nil, fmt.Errorf("agent: parse config %s: %w", path, err)
	}
	cfg.Normalize()
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	return &cfg, nil
}

// Normalize fills in defaults for omitted fields. It must be called before
// Validate.
func (c *Config) Normalize() {
	c.Invite = strings.TrimSpace(c.Invite)
	c.Server = strings.TrimSpace(c.Server)
	c.CAFile = strings.TrimSpace(c.CAFile)
	if c.Record.Dir == "" {
		c.Record.Dir = DefaultRecordDir
	}
	if c.Record.Enabled && len(c.Record.Streams) == 0 {
		c.Record.Streams = []string{"*"}
	}
	for i := range c.Publish {
		p := &c.Publish[i]
		p.Label = strings.TrimSpace(p.Label)
		p.Source = strings.ToLower(strings.TrimSpace(p.Source))
		if p.FrameMs == 0 {
			p.FrameMs = DefaultFrameMs
		}
		if p.BitrateBps == 0 {
			p.BitrateBps = DefaultBitrateBps
		}
		switch p.Source {
		case "tone":
			if p.FreqHz == 0 {
				p.FreqHz = DefaultToneFreqHz
			}
			if p.Channels == 0 {
				p.Channels = 1
			}
		case "exec":
			if p.Channels == 0 {
				p.Channels = 1
			}
		}
	}
}

// EffectiveGain returns the configured gain or 1.0 when unset.
func (p PublishConfig) EffectiveGain() float64 {
	if p.Gain == nil {
		return 1.0
	}
	return *p.Gain
}

// FrameSamples returns the 48 kHz samples per channel in one frame.
func (p PublishConfig) FrameSamples() int {
	if p.FrameMs == 20 {
		return 960
	}
	return 480
}

// Validate checks the normalized configuration.
func (c *Config) Validate() error {
	if c.Invite == "" {
		return errors.New("agent: invite is required")
	}
	inv, _, err := token.ParseInvite(c.Invite)
	if err != nil {
		return fmt.Errorf("agent: invalid invite: %w", err)
	}
	claims, err := token.PeekClaims(inv.Token)
	if err != nil {
		return fmt.Errorf("agent: invite token: %w", err)
	}
	if claims.Room == "" || claims.ID == "" {
		return errors.New("agent: invite token has an empty room or identity")
	}
	if len(c.Publish) > 0 && !claims.Pub {
		return errors.New("agent: invite does not grant the pub role but publish sources are configured")
	}
	if c.Record.Enabled && !claims.Sub {
		return errors.New("agent: invite does not grant the sub role but recording is enabled")
	}
	if c.Server != "" {
		host, portStr, err := net.SplitHostPort(c.Server)
		if err != nil || host == "" {
			return fmt.Errorf("agent: server must be host:port (got %q)", c.Server)
		}
		if p, err := strconv.Atoi(portStr); err != nil || p < 1 || p > 65535 {
			return fmt.Errorf("agent: server port out of range in %q", c.Server)
		}
	}
	if c.Record.Dir == "" {
		return errors.New("agent: record.dir must not be empty")
	}
	for i := range c.Publish {
		if err := c.Publish[i].Validate(); err != nil {
			return fmt.Errorf("agent: publish[%d]: %w", i, err)
		}
	}
	return nil
}

// Validate checks one normalized publish entry.
func (p *PublishConfig) Validate() error {
	if p.Label == "" {
		return errors.New("label is required")
	}
	if p.FrameMs != 10 && p.FrameMs != 20 {
		return fmt.Errorf("frame_ms must be 10 or 20 (got %d)", p.FrameMs)
	}
	if p.BitrateBps < MinBitrateBps || p.BitrateBps > MaxBitrateBps {
		return fmt.Errorf("bitrate_bps must be in [%d, %d] (got %d)", MinBitrateBps, MaxBitrateBps, p.BitrateBps)
	}
	if g := p.EffectiveGain(); g < MinGain || g > MaxGain {
		return fmt.Errorf("gain must be in [%.0f, %.0f] (got %v)", MinGain, MaxGain, g)
	}
	switch p.Source {
	case "tone":
		if p.FreqHz < 20 || p.FreqHz > 20000 {
			return fmt.Errorf("freq_hz must be in [20, 20000] (got %v)", p.FreqHz)
		}
		if p.Channels != 1 && p.Channels != 2 {
			return fmt.Errorf("channels must be 1 or 2 (got %d)", p.Channels)
		}
		if p.Path != "" || len(p.Cmd) > 0 {
			return errors.New("tone source does not take path or cmd")
		}
	case "wav48":
		if p.Path == "" {
			return errors.New("wav48 source requires path")
		}
		if p.Channels != 0 {
			return errors.New("wav48 channels come from the WAV file; do not set channels")
		}
		if len(p.Cmd) > 0 || p.FreqHz != 0 {
			return errors.New("wav48 source does not take cmd or freq_hz")
		}
	case "exec":
		if len(p.Cmd) == 0 || p.Cmd[0] == "" {
			return errors.New("exec source requires a non-empty cmd array")
		}
		if p.Channels != 1 && p.Channels != 2 {
			return fmt.Errorf("channels must be 1 or 2 (got %d)", p.Channels)
		}
		if p.Path != "" || p.FreqHz != 0 {
			return errors.New("exec source does not take path or freq_hz")
		}
	default:
		return fmt.Errorf("unknown source %q (want tone, wav48 or exec)", p.Source)
	}
	return nil
}

// matchRecordSelection reports whether a stream should be recorded. "*"
// matches every stream not published by this agent; any other entry matches a
// stream with the same label, identity or source_kind (own streams included).
func matchRecordSelection(selection []string, info *pb.StreamInfo, own bool) bool {
	if info == nil {
		return false
	}
	for _, sel := range selection {
		sel = strings.TrimSpace(sel)
		if sel == "" {
			continue
		}
		if sel == "*" {
			if !own {
				return true
			}
			continue
		}
		if sel == info.GetLabel() || sel == info.GetIdentity() || sel == info.GetSourceKind() {
			return true
		}
	}
	return false
}
