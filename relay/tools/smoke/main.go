// Command smoke is a small no-phone verification client for audiodrop-server:
// it dials with an AD1 invite code, authenticates, prints the WELCOME summary
// and performs one PING/PONG round trip.
//
// Usage:
//
//	go run ./tools/smoke -invite "AD1...."
//	go run ./tools/smoke -invite-file invite.txt
package main

import (
	"context"
	"flag"
	"fmt"
	"os"
	"strings"
	"time"

	"github.com/sheenling/AudioDrop/relay/internal/client"
	"github.com/sheenling/AudioDrop/relay/internal/token"
)

func main() {
	invite := flag.String("invite", "", "AD1 invite code")
	inviteFile := flag.String("invite-file", "", "file containing an AD1 invite code")
	device := flag.String("device", "audiodrop-smoke", "device description sent in AUTH")
	timeout := flag.Duration("timeout", 10*time.Second, "connect/auth/ping timeout")
	flag.Parse()
	code := *invite
	if code == "" && *inviteFile != "" {
		data, err := os.ReadFile(*inviteFile)
		if err != nil {
			fail("read invite file: %v", err)
		}
		code = extractInvite(string(data))
	}
	if strings.TrimSpace(code) == "" {
		fail("pass -invite or -invite-file (an invite code starts with AD1.)")
	}
	if err := run(strings.TrimSpace(code), *device, *timeout); err != nil {
		fail("%v", err)
	}
}

// extractInvite finds the AD1. line in pasted text or an invite file that
// also contains the human-readable summary printed by "audiodrop-server invite".
// UTF-8/UTF-16 byte-order marks (Windows PowerShell redirection writes UTF-16)
// are tolerated.
func extractInvite(content string) string {
	content = decodeText(content)
	for _, line := range strings.Split(content, "\n") {
		line = strings.TrimSpace(line)
		if strings.HasPrefix(line, "AD1.") {
			return line
		}
	}
	return strings.TrimSpace(content)
}

func decodeText(s string) string {
	raw := []byte(s)
	switch {
	case len(raw) >= 3 && raw[0] == 0xEF && raw[1] == 0xBB && raw[2] == 0xBF:
		return string(raw[3:])
	case len(raw) >= 2 && raw[0] == 0xFF && raw[1] == 0xFE:
		return decodeUTF16(raw[2:], false)
	case len(raw) >= 2 && raw[0] == 0xFE && raw[1] == 0xFF:
		return decodeUTF16(raw[2:], true)
	}
	return s
}

func decodeUTF16(b []byte, bigEndian bool) string {
	u := make([]rune, 0, len(b)/2)
	for i := 0; i+1 < len(b); i += 2 {
		var v uint16
		if bigEndian {
			v = uint16(b[i])<<8 | uint16(b[i+1])
		} else {
			v = uint16(b[i+1])<<8 | uint16(b[i])
		}
		u = append(u, rune(v))
	}
	return string(u)
}

func fail(format string, args ...any) {
	fmt.Fprintf(os.Stderr, "smoke: "+format+"\n", args...)
	os.Exit(1)
}

func run(code, device string, timeout time.Duration) error {
	inv, caCert, err := token.ParseInvite(code)
	if err != nil {
		return fmt.Errorf("parse invite: %w", err)
	}
	claims, err := token.PeekClaims(inv.Token)
	if err != nil {
		return fmt.Errorf("invite token: %w", err)
	}
	fmt.Printf("server: %s:%d room=%s identity=%s grants(pub=%v sub=%v) expires=%s\n",
		inv.Host, inv.Port, claims.Room, claims.ID, claims.Pub, claims.Sub,
		time.Unix(claims.Exp, 0).UTC().Format(time.RFC3339))

	pongs := make(chan uint64, 4)
	opts := client.DialOptions{
		Host: inv.Host, Port: inv.Port, CA: caCert, Token: inv.Token,
		Device: device, Timeout: timeout,
		Handlers: client.Handlers{
			OnPong: func(nonce uint64) { pongs <- nonce },
		},
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	c, err := client.Dial(ctx, opts)
	if err != nil {
		return fmt.Errorf("dial/auth: %w", err)
	}
	defer c.Close()
	w := c.Welcome()
	fmt.Printf("WELCOME session_id=%d heartbeat_ms=%d max_frame_bytes=%d grants(pub=%v sub=%v) streams=%d peers=%d\n",
		w.GetSessionId(), w.GetHeartbeatMs(), w.GetMaxFrameBytes(),
		w.GetGrants().GetPub(), w.GetGrants().GetSub(), len(w.GetStreams()), len(w.GetPeers()))
	for _, st := range w.GetStreams() {
		fmt.Printf("  stream id=%d identity=%s label=%q source=%q channels=%d frame_ms=%d bitrate=%d\n",
			st.GetStreamId(), st.GetIdentity(), st.GetLabel(), st.GetSourceKind(), st.GetChannels(), st.GetFrameMs(), st.GetBitrateBps())
	}
	for _, p := range w.GetPeers() {
		fmt.Printf("  peer identity=%s device=%q grants(pub=%v sub=%v)\n",
			p.GetIdentity(), p.GetDevice(), p.GetGrants().GetPub(), p.GetGrants().GetSub())
	}
	const nonce = uint64(0x5A5A5A5A)
	if err := c.SendPing(nonce); err != nil {
		return fmt.Errorf("send PING: %w", err)
	}
	select {
	case n := <-pongs:
		if n != nonce {
			return fmt.Errorf("PONG nonce = %d, want %d", n, nonce)
		}
	case <-c.Done():
		return fmt.Errorf("connection closed before PONG: %v", c.Err())
	case <-time.After(timeout):
		return fmt.Errorf("timed out waiting for PONG")
	}
	fmt.Println("PING/PONG ok (nonce 0x5A5A5A5A)")
	fmt.Println("OK")
	return nil
}
