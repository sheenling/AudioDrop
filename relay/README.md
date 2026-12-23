# AudioDrop Relay (`relay/`)

Go module for **AudioDrop Relay 0.3.0** — the optional single-port TLS audio
relay (ARP/1), the offline Linux server package, and the optional server-side
audio agent (`audiodrop-agent`).

- Message schema: [`../protos/relay.proto`](../protos/relay.proto) (the source of
  truth for field numbers and frame type bytes). The protocol notes and design
  record live in the internal AudioDrop workspace (`docs/19-relay-protocol.md`,
  `docs/18-server-relay-plan.md`) and are not part of this repository.

## Layout

```
relay/
├── go.mod, go.sum, vendor/        Go module (only dependency: google.golang.org/protobuf)
├── build.sh                       cross-compile linux amd64/arm64 + zip packages (Git Bash / Linux bash)
├── deploy/                        install.sh, uninstall.sh, systemd units, README.txt, THIRD-PARTY-NOTICES.txt
├── cmd/
│   ├── audiodrop-server/          init | reissue-cert | rotate-token-key | serve | invite | version
│   └── audiodrop-agent/           optional server-side audio sources + Ogg Opus recorder
├── internal/
│   ├── pb/                        generated relay.pb.go (from ../protos/relay.proto)
│   ├── wire/                      frame codec (u32le len | type | body) + 14-byte v2 media header validation
│   ├── token/                     ad1 tokens, AD1 invites, token.key helpers
│   ├── certgen/                   ECDSA P-256 CA + 398-day server cert, SAN classification, SHA-256 fingerprints
│   ├── fsutil/                    atomic file writes, best-effort root:audiodrop ownership (Linux)
│   ├── tlsutil/                   TLS 1.2+ AEAD-only configs (server/client)
│   ├── server/                    relay core: rooms, streams, subscriptions, queues, heartbeats, limits
│   ├── client/                    reusable Go client (tests, agent, tools)
│   ├── opus/                      libopus encoder (cgo && linux) + stub (!cgo || !linux)
│   ├── ogg/                       pure-Go Ogg Opus writer (CRC, pages, lacing, EOS)
│   ├── agent/                     agent config, sources (tone/wav48/exec), recorder, reconnect loop
│   └── version/                   Version = "0.3.0", Protocol = 1
├── tools/
│   ├── pack/                      stdlib zip packer used by build.sh (no zip binary required)
│   └── smoke/                     no-phone smoke client: dial with invite, AUTH, WELCOME, PING/PONG
└── dist/                          build output (zips; not committed)
```

## Toolchain

- Go **1.27.5** (module declares `go 1.27.5`).
- `protoc` + `protoc-gen-go` v1.36.12 are only needed when regenerating
  `internal/pb/relay.pb.go` (`REGEN_PROTO=1`). `relay.pb.go` is checked in;
  never edit `../protos/relay.proto` from this module.
- No C compiler is needed for the server. `audiodrop-agent` needs cgo +
  `libopus` development headers + `pkg-config` on Linux.

On the AudioDrop build machine (Windows) Go lives at `Z:\.toolchain\go`:

```bash
export GOROOT=/z/.toolchain/go
export PATH="$GOROOT/bin:$PATH"
export GOPROXY=https://goproxy.cn,direct
```

`build.sh` picks up `/z/.toolchain/go` automatically when `go` is not on `PATH`.

## Build and test

```bash
cd relay
go vet ./...
go test ./...
go build ./...

# Offline packages (run with Git Bash on Windows or bash on Linux):
bash build.sh                       # dist/AudioDrop-server-linux-amd64.zip + -arm64.zip
ARCHES=amd64 bash build.sh          # single architecture
REGEN_PROTO=1 PROTOC=/path/to/protoc bash build.sh   # also regenerate relay.pb.go
```

- `vendor/` is committed (`go mod vendor`), so `go build ./...` and
  `build.sh` work without network access (`-mod=vendor` is explicit in the
  build script; Go selects vendor mode automatically for plain `go build`).
- `build.sh` cross-compiles the server with
  `CGO_ENABLED=0 GOOS=linux GOARCH=<arch> go build -mod=vendor -trimpath -ldflags="-s -w"`
  which yields static ELF binaries (no libc, no cgo).
- **`audiodrop-agent` is only built when the build host is Linux, the target
  arch equals the host arch, and `pkg-config --exists opus` succeeds.** It
  links libopus via cgo (`#cgo pkg-config: opus`). On Windows (this repository's
  build machine) the agent cannot be compiled — the script prints
  `skipping audiodrop-agent ...` and produces server-only zips. Build the agent
  on a Linux host (or CI) with `libopus-dev`/`opus-devel` installed; then the
  zip also gets `bin/audiodrop-agent` and `systemd/audiodrop-agent.service`.
  `go build ./...` and `go test ./...` on Windows use the stub in
  `internal/opus/opus_stub.go`, so everything except real Opus encoding is
  exercised there (the agent end-to-end tests inject a fake encoder).
- Without libopus on a build machine, expect `go build ./...` on Linux with
  `CGO_ENABLED=1` to fail at the `#cgo pkg-config: opus` step for
  `internal/opus`. Use `CGO_ENABLED=0` (stub) or install libopus.
- `-race` requires cgo, so it cannot run on the Windows machine without a C
  compiler; run `CGO_ENABLED=1 go test -race ./...` on Linux.

### Zip layout

```
AudioDrop-server-linux-<arch>.zip
├── bin/audiodrop-server            (static linux/<arch> ELF, 0755)
├── bin/audiodrop-agent             (only when built on Linux with libopus)
├── scripts/install.sh
├── scripts/uninstall.sh
├── systemd/audiodrop-server.service
├── systemd/audiodrop-agent.service (only when the agent binary is included)
├── README.txt
└── THIRD-PARTY-NOTICES.txt
```

## Server CLI

```text
audiodrop-server init --dir /etc/audiodrop --host <ip-or-dns> [--host ...] [--port 443]
audiodrop-server reissue-cert --dir /etc/audiodrop --host <ip-or-dns> [--host ...]
audiodrop-server rotate-token-key --dir /etc/audiodrop
audiodrop-server serve --config /etc/audiodrop/server.json
audiodrop-server invite --dir /etc/audiodrop --room R --id ID [--pub] [--sub] [--days 180] [--host H] [--port P]
audiodrop-server version
```

- `init` is fully offline (no IP probing, no network): it generates the CA
  (`ca.key` 0600 root:root, `ca.pem` 0644 root:root), server cert/key
  (`server.pem` 0644, `server.key` 0640 root:audiodrop; 398 days; SANs =
  every `--host` + `127.0.0.1`, `::1`, `localhost`), `token.key` (32 random
  bytes, 0640), `server.json` (0640) and the directory `/etc/audiodrop`
  (0750 root:audiodrop). It refuses to overwrite an existing initialized
  directory and prints the CA and server SHA-256 fingerprints.
- `serve` reads certificate/key/token/config only at startup and shuts down
  gracefully on SIGINT/SIGTERM. After `reissue-cert` or `rotate-token-key`:
  `systemctl restart audiodrop-server`.
- `invite` prints summary lines, the CA fingerprint and then the `AD1....`
  invite code on its own line.

### CLI smoke test (no phone / no Linux needed)

```bash
# Terminal 1: initialize a throwaway config and start the server
go run ./cmd/audiodrop-server init --dir "$TMP/audiodrop-etc" --host 127.0.0.1 --port 18443
go run ./cmd/audiodrop-server invite --dir "$TMP/audiodrop-etc" --room home --id smoke --pub --sub > "$TMP/invite.txt"
go run ./cmd/audiodrop-server serve --config "$TMP/audiodrop-etc/server.json"

# Terminal 2: connect with the generated invite (TLS pinned to the invite CA, AUTH, WELCOME, PING/PONG)
go run ./tools/smoke -invite-file "$TMP/invite.txt"
```

`tools/smoke` prints the WELCOME summary (session id, heartbeat, grants,
streams, peers), performs a PING/PONG round trip and exits 0.

## `audiodrop-agent` (P2, optional)

Configuration `/etc/audiodrop/agent.json` (0640 root:audiodrop):

```json
{
  "server": "203.0.113.10:443",
  "ca_file": "/etc/audiodrop/ca.pem",
  "invite": "AD1....",
  "publish": [
    {"label": "tone", "source": "tone", "freq_hz": 440, "channels": 2},
    {"label": "music", "source": "wav48", "path": "/srv/music/hello.wav", "loop": true, "gain": 1.0},
    {"label": "announce", "source": "exec", "cmd": ["cat", "/run/audiodrop/announce.pcm"], "channels": 1}
  ],
  "record": {"enabled": false, "dir": "/var/lib/audiodrop/recordings", "streams": ["*"]}
}
```

- `server` / `ca_file` optionally override the address and CA from the invite
  (e.g. `"server": "127.0.0.1:443"` for a local agent while the invite carries
  the public host; the certificate always contains the loopback SANs).
- Sources: `tone` (sine, amplitude 0.25, `freq_hz` default 440), `wav48`
  (48 kHz / 16-bit PCM mono or stereo WAV; other formats must be converted or
  piped through `exec`), `exec` (command stdout = raw s16le / 48 kHz PCM with
  `channels` 1 or 2, default 1). Per source: `frame_ms` 10|20 (default 10),
  `bitrate_bps` 6000..256000 (default 96000), `gain` 0..2 (default 1.0).
- Recording: one Ogg Opus (`.opus`) file per publisher under `record.dir`
  (created 0700, files 0600). Raw Opus packets are written into Ogg pages
  without re-encoding (`internal/ogg`, pure Go: CRC, lacing, granule, EOS).
  `streams: ["*"]` records all other publishers; a list matches streams by
  `label`, `identity` or `source_kind` (own streams included when named
  explicitly). Files are finalized on `LEFT`/`GONE` and on shutdown.
- Reconnects like other clients: backoff 0.5/1/2/4/8 s ±20%, reset after 5 s
  connected; republish and resubscribe automatically.
- Finite sources (non-looping WAV, `exec` EOF) are unpublished automatically
  while the connection stays up.
- Run: `audiodrop-agent --config /etc/audiodrop/agent.json` (systemd unit
  `deploy/audiodrop-agent.service`, installed but not enabled by default).
  If the binary was built without libopus, startup fails with a clear message
  when `publish` is non-empty.

> **Not compiled on the Windows build machine.** Real Opus encoding
> (`internal/opus/opus_cgo.go`) requires a Linux build with cgo, `pkg-config`
> and libopus ≥ 1.3 development headers. Everything else in the agent (sources,
> gain, pacing, headers, recording/Ogg writer, reconnect logic) is covered by
> pure-Go tests on Windows using a fake encoder; the cgo file must be compiled
> on Linux/CI.

## Deploy (offline Linux package)

```bash
unzip AudioDrop-server-linux-amd64.zip
cd AudioDrop-server-linux-amd64
sudo ./scripts/install.sh --host 203.0.113.10 --port 443
```

`install.sh` checks root/systemd/free port, creates user+group `audiodrop`,
installs binaries under `/opt/audiodrop/bin`, creates
`/var/lib/audiodrop` (0750 audiodrop:audiodrop), runs
`audiodrop-server init --dir /etc/audiodrop --host ... --port ...` (skipped
when `ca.key` exists), installs the unit with `User=audiodrop Group=audiodrop
AmbientCapabilities=CAP_NET_BIND_SERVICE CapabilityBoundingSet=CAP_NET_BIND_SERVICE
NoNewPrivileges=yes ProtectSystem=strict ProtectHome=yes PrivateTmp=yes
ReadWritePaths=/var/lib/audiodrop Restart=on-failure`, enables and restarts
`audiodrop-server`, and prints firewall (ufw / firewalld / nftables) and
invite examples. It performs no network calls and never probes the public IP.
`uninstall.sh` removes the units and `/opt/audiodrop`; `--purge` also removes
`/etc/audiodrop`, `/var/lib/audiodrop` and the `audiodrop` user/group. See
`deploy/README.txt` for the full operator guide.

## Notes and resolved ambiguities

These wire-visible choices are pinned by tests:

- AUTH check order: token → room/identity match → protocol range → replace old
  connection → room limits. A rejected AUTH never replaces the old connection.
- Protocol range must contain 1 (`proto_min <= 1 && proto_max >= 1`); a zero
  range is rejected with `UNSUPPORTED`. Clients send `proto_min = 1, proto_max = 1`.
- `SUBSCRIBE` applies `remove` before `add`; unknown ids in `add` are ignored
  and not counted; duplicates count once.
- When a stream ends (`LEFT`/`GONE`) all subscriptions to its `stream_id` are
  purged, so a later stream reusing the lowered free id is never
  auto-subscribed.
- Stream ids are the lowest free integer in `1..65535`.
- `PUBLISH_REQ` parameter errors are `PUBLISH_RESULT{ok=false}` (connection
  stays open); every limit violation is `ERROR{LIMIT_EXCEEDED}` + close.
- Duplicate `AUTH` or a client sending server-only frame types (`WELCOME`,
  `PUBLISH_RESULT`, `STREAM_EVENT`, `ERROR`) after authentication →
  `ERROR{PROTOCOL_ERROR}` + close. Unknown non-media frame types are ignored.
- Malformed protobuf in any control frame → `ERROR{BAD_REQUEST}` + close.
- `max_clients` rejects at accept after a (bounded) TLS handshake so the
  client receives `ERROR{LIMIT_EXCEEDED}` before the connection closes.
- `Device` strings are trimmed and truncated to 64 runes before being shown
  in `PeerInfo`.
- Agent recording selection semantics and file naming are as described above.
