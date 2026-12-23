package agent

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/certgen"
	"github.com/sheenling/AudioDrop/relay/internal/pb"
	"github.com/sheenling/AudioDrop/relay/internal/token"
)

// testInvite creates a fresh CA and an invite code for room/id with the given
// grants.
func testInvite(t *testing.T, room, id string, pub, sub bool) (invite string, ca *certgen.KeyPair, key []byte) {
	t.Helper()
	ca, err := certgen.GenerateCA(time.Now())
	if err != nil {
		t.Fatal(err)
	}
	key = make([]byte, token.KeySize)
	for i := range key {
		key[i] = byte(0x40 + i)
	}
	tok, err := token.Issue(key, token.Claims{
		Room: room, ID: id, Pub: pub, Sub: sub,
		Iat: time.Now().Unix(), Exp: time.Now().Add(24 * time.Hour).Unix(),
	})
	if err != nil {
		t.Fatal(err)
	}
	code, err := token.EncodeInvite("203.0.113.10", 443, ca.Cert.Raw, tok)
	if err != nil {
		t.Fatal(err)
	}
	return code, ca, key
}

func TestLoadConfigExampleAndDefaults(t *testing.T) {
	inv, _, _ := testInvite(t, "home", "agent", true, true)
	dir := t.TempDir()
	path := filepath.Join(dir, "agent.json")
	raw := `{
  "server": "203.0.113.10:443",
  "ca_file": "/etc/audiodrop/ca.pem",
  "invite": "` + inv + `",
  "publish": [
    {"label": "tone", "source": "tone", "freq_hz": 440, "channels": 2},
    {"label": "music", "source": "wav48", "path": "/srv/music/hello.wav", "loop": true, "gain": 1.0},
    {"label": "announce", "source": "exec", "cmd": ["cat", "/run/audiodrop/announce.pcm"]}
  ],
  "record": {"enabled": false, "dir": "/var/lib/audiodrop/recordings", "streams": ["*"]}
}`
	if err := os.WriteFile(path, []byte(raw), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := LoadConfig(path)
	if err != nil {
		t.Fatalf("LoadConfig: %v", err)
	}
	if cfg.Server != "203.0.113.10:443" || cfg.CAFile != "/etc/audiodrop/ca.pem" || len(cfg.Publish) != 3 {
		t.Fatalf("cfg = %+v", cfg)
	}
	tone := cfg.Publish[0]
	if tone.Source != "tone" || tone.FreqHz != 440 || tone.Channels != 2 || tone.FrameMs != 10 || tone.BitrateBps != 96000 || tone.EffectiveGain() != 1.0 {
		t.Fatalf("tone = %+v", tone)
	}
	music := cfg.Publish[1]
	if !music.Loop || music.EffectiveGain() != 1.0 || music.FrameMs != 10 || music.BitrateBps != 96000 {
		t.Fatalf("music = %+v", music)
	}
	announce := cfg.Publish[2]
	if announce.Channels != 1 || announce.FrameMs != 10 || announce.BitrateBps != 96000 || announce.EffectiveGain() != 1.0 {
		t.Fatalf("announce = %+v", announce)
	}
	if len(announce.Cmd) != 2 || announce.Cmd[0] != "cat" {
		t.Fatalf("announce cmd = %v", announce.Cmd)
	}
	if cfg.Record.Enabled || cfg.Record.Dir != "/var/lib/audiodrop/recordings" || len(cfg.Record.Streams) != 1 {
		t.Fatalf("record = %+v", cfg.Record)
	}

	// Minimal config: defaults for record dir/streams and tone freq/channels.
	inv2, _, _ := testInvite(t, "home", "agent", true, true)
	minPath := filepath.Join(dir, "min.json")
	raw2 := `{"invite":"` + inv2 + `","publish":[{"label":"t","source":"tone"}],"record":{"enabled":true}}`
	if err := os.WriteFile(minPath, []byte(raw2), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg2, err := LoadConfig(minPath)
	if err != nil {
		t.Fatalf("LoadConfig minimal: %v", err)
	}
	if cfg2.Publish[0].FreqHz != 440 || cfg2.Publish[0].Channels != 1 {
		t.Fatalf("tone defaults = %+v", cfg2.Publish[0])
	}
	if cfg2.Record.Dir != DefaultRecordDir || len(cfg2.Record.Streams) != 1 || cfg2.Record.Streams[0] != "*" {
		t.Fatalf("record defaults = %+v", cfg2.Record)
	}
	if cfg2.Server != "" || cfg2.CAFile != "" {
		t.Fatalf("optional overrides not empty: %+v", cfg2)
	}
}

func TestConfigValidation(t *testing.T) {
	pubSub, _, _ := testInvite(t, "home", "agent", true, true)
	subOnly, _, _ := testInvite(t, "home", "agent", false, true)
	pubOnly, _, _ := testInvite(t, "home", "agent", true, false)

	base := func(inv string) *Config {
		return &Config{Invite: inv}
	}
	check := func(name string, cfg *Config, wantErr bool) {
		t.Helper()
		cfg.Normalize()
		err := cfg.Validate()
		if wantErr && err == nil {
			t.Errorf("%s: expected validation error", name)
		}
		if !wantErr && err != nil {
			t.Errorf("%s: unexpected error: %v", name, err)
		}
	}

	check("empty invite", base(""), true)
	check("bad invite", base("AD1.xxx"), true)
	check("good invite", base(pubSub), false)
	check("server bad", &Config{Invite: pubSub, Server: "no-port"}, true)
	check("server bad port", &Config{Invite: pubSub, Server: "h:99999"}, true)
	check("server ok", &Config{Invite: pubSub, Server: "127.0.0.1:8443"}, false)
	check("publish without pub grant", &Config{Invite: subOnly, Publish: []PublishConfig{{Label: "t", Source: "tone"}}}, true)
	check("record without sub grant", &Config{Invite: pubOnly, Record: RecordConfig{Enabled: true}}, true)

	toneCfg := func(mod func(*PublishConfig)) *Config {
		c := base(pubSub)
		p := PublishConfig{Label: "tone", Source: "tone"}
		mod(&p)
		c.Publish = []PublishConfig{p}
		return c
	}
	check("tone ok", toneCfg(func(p *PublishConfig) {}), false)
	check("tone bad freq low", toneCfg(func(p *PublishConfig) { p.FreqHz = 5 }), true)
	check("tone bad freq high", toneCfg(func(p *PublishConfig) { p.FreqHz = 30000 }), true)
	check("tone bad channels", toneCfg(func(p *PublishConfig) { p.Channels = 3 }), true)
	check("tone bad frame_ms", toneCfg(func(p *PublishConfig) { p.FrameMs = 15 }), true)
	check("tone 20ms ok", toneCfg(func(p *PublishConfig) { p.FrameMs = 20 }), false)
	check("tone bad bitrate", toneCfg(func(p *PublishConfig) { p.BitrateBps = 5000 }), true)
	check("tone bad path", toneCfg(func(p *PublishConfig) { p.Path = "/x.wav" }), true)
	g2 := 2.5
	check("tone bad gain", toneCfg(func(p *PublishConfig) { p.Gain = &g2 }), true)
	g0 := 0.0
	check("tone gain 0 ok", toneCfg(func(p *PublishConfig) { p.Gain = &g0 }), false)
	check("empty label", toneCfg(func(p *PublishConfig) { p.Label = "  " }), true)
	check("unknown source", toneCfg(func(p *PublishConfig) { p.Source = "radio" }), true)

	wavCfg := func(mod func(*PublishConfig)) *Config {
		c := base(pubSub)
		p := PublishConfig{Label: "music", Source: "wav48", Path: "/a.wav"}
		mod(&p)
		c.Publish = []PublishConfig{p}
		return c
	}
	check("wav ok", wavCfg(func(p *PublishConfig) {}), false)
	check("wav no path", wavCfg(func(p *PublishConfig) { p.Path = "" }), true)
	check("wav with channels", wavCfg(func(p *PublishConfig) { p.Channels = 2 }), true)
	check("wav with cmd", wavCfg(func(p *PublishConfig) { p.Cmd = []string{"x"} }), true)

	execCfg := func(mod func(*PublishConfig)) *Config {
		c := base(pubSub)
		p := PublishConfig{Label: "in", Source: "exec", Cmd: []string{"cat"}}
		mod(&p)
		c.Publish = []PublishConfig{p}
		return c
	}
	check("exec ok default mono", execCfg(func(p *PublishConfig) {}), false)
	check("exec stereo ok", execCfg(func(p *PublishConfig) { p.Channels = 2 }), false)
	check("exec no cmd", execCfg(func(p *PublishConfig) { p.Cmd = nil }), true)
	check("exec bad channels", execCfg(func(p *PublishConfig) { p.Channels = 6 }), true)
	check("exec with path", execCfg(func(p *PublishConfig) { p.Path = "/x" }), true)

	// FrameSamples helper.
	if (PublishConfig{FrameMs: 10}).FrameSamples() != 480 || (PublishConfig{FrameMs: 20}).FrameSamples() != 960 {
		t.Fatal("FrameSamples helper mismatch")
	}
}

func TestMatchRecordSelection(t *testing.T) {
	info := &pb.StreamInfo{StreamId: 3, Identity: "speaker", Label: "mic", SourceKind: "mic"}
	ownInfo := &pb.StreamInfo{StreamId: 4, Identity: "agent", Label: "tone", SourceKind: "tone"}
	cases := []struct {
		sel  []string
		inf  *pb.StreamInfo
		own  bool
		want bool
	}{
		{[]string{"*"}, info, false, true},
		{[]string{"*"}, ownInfo, true, false},
		{[]string{"tone"}, ownInfo, true, true},
		{[]string{"mic"}, info, false, true},
		{[]string{"speaker"}, info, false, true},
		{[]string{"other", "mic"}, info, false, true},
		{[]string{"other"}, info, false, false},
		{[]string{}, info, false, false},
		{[]string{""}, info, false, false},
		{nil, info, false, false},
	}
	for _, c := range cases {
		if got := matchRecordSelection(c.sel, c.inf, c.own); got != c.want {
			t.Errorf("match(%v, %s, own=%v) = %v, want %v", c.sel, c.inf.GetLabel(), c.own, got, c.want)
		}
	}
}

func TestLoadConfigMissingOrBadJSON(t *testing.T) {
	dir := t.TempDir()
	if _, err := LoadConfig(filepath.Join(dir, "missing.json")); err == nil {
		t.Error("missing file must fail")
	}
	bad := filepath.Join(dir, "bad.json")
	if err := os.WriteFile(bad, []byte("{not json"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadConfig(bad); err == nil || !strings.Contains(err.Error(), "parse config") {
		t.Errorf("bad json err = %v", err)
	}
}
