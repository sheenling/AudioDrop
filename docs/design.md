# How it works

## PC → phone (playback)

The Windows agent captures with WASAPI — the system mix via loopback for
电脑输出, or a real recording endpoint for 电脑输入 — and the macOS agent does
the same with ScreenCaptureKit (system audio, macOS 13+) or AUHAL (microphone).
Either way the capture is converted on the PC/Mac to 48 kHz / stereo PCM in
the selected bit depth:

- **16-bit** (default) — the phone writes it to AudioTrack/injection with zero
  conversion.
- **8-bit** — unsigned with TPDF dither, half bandwidth, clearly hissy.
- **24-bit / 32-bit / 32-bit float** — debug/compat modes; the phone converts
  back to 16-bit in the sink thread.

Frame length is selectable: 7.5 ms (360 frames, 1440 B at 16-bit) by default or
5 ms (960 B). High bit depths shorten the frame automatically (24-bit → 5 ms,
32-bit/float → 3.5 ms) so one frame stays inside the 1454-byte UDP datagram.
The phone plays the frames — through the system mixer, or straight to a hardware
buffer when 低延迟模式 is on (the app falls back automatically if the device
refuses).

The default wire protocol is **PCM v2**:

- A 14-byte little-endian header: `u16 magic 0x4441` ('A','D'), `u8 version 2`,
  `u8 flags` (bit0 reset/first frame, bit1 silence, bit2 FEC/reserved, bit3
  Opus), `u32 seq`, `u32 timestamp` (48 kHz sample count), `u16 payload_len`
  (≤ 1440). PCM payloads follow the header; Opus payloads are Opus packets.
- The phone keeps a sequence-ordered jitter buffer (default 15 ms target,
  slider 5–80 ms). Duplicate/late frames are dropped; missing slots are
  concealed for up to 40 ms with a faded last frame (PCM) or libopus PLC, then
  silence. `FLAG_RESET` clears the queue and re-anchors when the PC capture
  restarts or a new downlink attaches.
- **Optional Opus**: selected on the PC (`codec=opus`), 10 ms frames (480
  samples), `OPUS_APPLICATION_AUDIO`, VBR, complexity 10, ~160 kbps stereo.
  The phone decodes to 16-bit PCM into the same jitter buffer/sink.
- **Clock drift** is corrected on the PC: the phone sends a 1 Hz stats report
  (`CMD_STATS_REPORT`: buffered tenths-ms, arrival jitter, late, PLC, missing,
  jitter target); the controller trims the PC's variable-rate soxr resampling
  ratio by ±300 ppm (slewed over ~2048 output frames, no clicks) to hold the
  buffer near its target.
- **UDP registration**: the phone sends the 4-byte little-endian playback id to
  the PC base port from its bound UDP socket, repeated every 200 ms until the
  first audio datagram arrives (then paused until reception is turned on
  again). v2 does not auto-start playback from a registration; the phone sends
  `CMD_PLAY` / `CMD_PAUSE`.
- **Over `adb reverse`**: TCP 42731 carries the v2 downlink (`u32` playback id
  once, then `u16 len + frame`).

Legacy **PCM v1** peers keep working: `CMD_GET_FORMAT` returns the `AudioFormat`
protobuf, and bare PCM datagrams (no header, no sequence/timestamp) flow on
UDP 42730 with the phone's optional pre-buffer. The PC's Protocol selector
(`PCM v2` default / `PCM v1` legacy; `settings.ini` `proto_version=2|1`) decides
per handshake; in v1 mode `CMD_GET_FORMAT_V2` is answered with `CMD_ERROR 0`
so a 0.2.0 phone falls back to v1 on the same connection. Codec, bit depth and
frame length changes apply after Stop → Start; the protocol version applies on
the next connection.

## Phone → PC (uplink)

Two independent lanes, both optional:

- **手机麦克风 / Phone microphone** — `AudioRecord` from the phone's microphone. The source is
  chosen automatically between the raw/unprocessed input and the
  voice-recognition preset (no AGC, no noise suppression); the input device
  (built-in, headset — wired or USB; Bluetooth SCO is not supported) and the
  channel count are selectable.
- **手机输出声 / Phone output** — `AudioPlaybackCapture` through a `MediaProjection`, Android 10+.
  It captures other apps' media playback; calls cannot be captured and an app
  may opt out. The 设置 tab can scan which installed apps did.

Uplink is negotiated over the control channel: the phone sends
`CMD_UPLINK_START` (v1: `u16 channels + u8 source`; v2 after a v2 handshake: a
9-byte body with channels, source, version, flags, frame length, codec and
reserved) and receives a lane id; it registers on UDP 42732 (`base + 2`) with
that id and sends v2 PCM frames (mono 10 ms 960 B or stereo 7.5 ms 1440 B) or
Opus 10 ms frames. The PC keeps a per-lane jitter buffer (25 ms target, 80 ms
max), PLC and volume/gain and plays the lane on the output device selected on
the 接收 page (WASAPI on Windows, AUHAL on macOS). `CMD_UPLINK_STOP` must come
from the connection that owns the lane. Each PCM 16-bit lane costs 768 kbit/s
mono or 1.5 Mbit/s stereo.

The transport, framing, jitter buffers, Opus wrapper and drift controller are
shared between platforms; only the capture/playback backends and the window
shell differ (`desktop/core/src/win32/` vs `desktop/core/src/macos/`,
`desktop/app/src/macos_shell.mm`). On macOS, ScreenCaptureKit excludes
AudioDrop's own process audio, so uplink playback is never fed back into the
system-sound capture.

## Multiple phones

Each control TCP connection is a peer of its own. `CMD_START_PLAY` allocates a
per-peer playback id (the PC's 已连接设备 count is the number of peers holding
one) and snapshots that peer's negotiated protocol version, codec and frame
length. The captured stream is broadcast to every peer that sent `CMD_PLAY`:
v2 peers receive frames in the codec they negotiated; if the PC encodes Opus
but a v2 peer negotiated PCM (a phone without the Opus library), the PC
rebuilds 7.5 ms PCM v2 frames from the Opus frame's PCM payload for that peer;
v1 peers receive bare PCM split into datagrams of at most 1464 bytes. Playback
UDP endpoints are stored per playback id, so each phone receives on its own
address and the same PC capture feeds all of them.

Uplink lanes are per peer too: one control connection may own several uplink
ids (a phone's microphone and output lanes), each lane has its own sink, PC
output device and (on v2) jitter buffer, and `CMD_UPLINK_STOP` is honoured only
from the connection that owns that id. Several phones can therefore send at once, and
the same phone appears once per active lane.

## Virtual microphone (Android 12+)

麦克风 and 外放 + 注入 hand **other apps** a fake microphone that carries the
PC's audio. The app registers a real `MIX_ROLE_INJECTOR` `AudioPolicy` (falling
back to `MIX_TYPE_RECORDERS` where the role constant is missing) and asks the
framework for the `AudioTrack` that feeds the mix. Everything is reflection:
these classes are `@SystemApi` and absent from the public SDK.

Two matching modes:

- **接管全部录音应用** matches capture presets, so every recorder that uses a
  standard preset hears the injection.
- **跟随应用** matches UIDs, so only the selected apps do. UIDs are expanded to
  the app's subprocesses for ROMs that isolate them.

The policy needs a shell identity, obtained three ways — all of them run
`am instrument --no-restart` against the app's own instrumentation:

| Channel | Needs | Notes |
|---|---|---|
| 无线 ADB | wireless debugging on | pair once with the six-digit code; the port is discovered first and the code is typed in the notification shade |
| Shizuku | the Shizuku app, authorised once | `Shizuku.newProcess` forks the instrumentation |
| Root | a rooted phone | `su 2000 -c am instrument`; falls back to `su -c` when the uid switch is refused |

Injection is fixed at 48 kHz / stereo / 16-bit. If the PC sends another rate,
the phone resamples first (设置 → 注入重采样); with it off, the PC must send
`48000 Hz`. On Android 12–16 the non-SDK audio-policy classes are reached with
HiddenApiBypass 6.1 (Apache-2.0).

The 诊断 section reads the recorders the system actually created, so it can show
whether a target app landed on the injected device or is still on the real
microphone — the only reliable signal across ROMs.

## Transport

- Commands are little-endian `u32` words on TCP `42730`. Handshake (v2):
  `CMD_GET_FORMAT_V2 (9)` → `AudioFormat(proto_version=2, codec, frame_ms_x10,
  capabilities, downlink_tcp_port, uplink_port)`; the phone sends
  `CMD_CLIENT_CAPS (11)` + u32 caps and the PC returns the final format (PCM if
  the phone has no Opus). Old PCs answer `CMD_ERROR` and the phone falls back to
  `CMD_GET_FORMAT (1)`. `CMD_START_PLAY (2)` returns an `i32` playback id;
  `CMD_PLAY (7)` / `CMD_PAUSE (8)` gate the stream; `CMD_STATS_REPORT (10)`
  carries six `u32` stats once per second; `CMD_UPLINK_START (4)` /
  `CMD_UPLINK_STOP (5)` own the send lanes; `CMD_HEARTBEAT (3)` runs every
  second; errors are `CMD_ERROR (6)` + `u32 reason`.
- A UDP endpoint is registered by a **4-byte little-endian id**. Playback
  registration is re-sent every 200 ms until the first audio datagram arrives;
  the uplink re-registers every 2 s while sending. On v2 the PC may update a
  peer's UDP endpoint when a re-registration arrives from a new port, and
  re-arms `FLAG_RESET`.
- Playback ids and uplink ids are separate spaces, and the UDP port a
  registration arrives on decides which map it belongs to (the uplink listens on
  `base + 2`).
- Audio datagrams on the v2 path use the 14-byte header above; the v1 path
  carries raw PCM with no header. Buffers the capture engine flags as silent are
  dropped instead of being sent, so the phone writes true silence.

## Security model

AudioDrop assumes a trusted local network. The control channel and both media
paths are plaintext TCP/UDP with no authentication, password or encryption: any
host that can reach TCP 42730 can complete the handshake, receive the PC's
captured audio and register uplink lanes. The only access check is ownership —
`CMD_UPLINK_STOP` is refused unless the connection owns the lane id. Do not
expose the ports to the internet or use AudioDrop on an untrusted network. The
TLS connection in the Android app (Conscrypt, through Kadb) is only for
wireless-ADB pairing with the phone's own adbd and is separate from the
AudioDrop protocol.

The optional cloud relay (0.3.0) is a separate transport and does not change
the LAN security model: TLS 1.2+ with AEAD suites, a private CA trusted only
through the imported invite code, host/IP SAN verification, and HMAC-SHA256
tokens with room, identity, role and expiry claims. There is no plaintext or
"skip certificate" mode.

Direct LAN (0.3.0) is plaintext like the 42730 LAN mode: it runs over plain
TCP on the local network and its 6-digit pairing code only gates joining; it
is not encryption and does not stop eavesdropping on the same network.

## Ports

| Port | Protocol | Direction |
|---|---|---|
| 42730 TCP | commands | both |
| 42730 UDP | playback media (PC → phone); 4-byte playback-id registration (phone → PC) | both |
| 42731 TCP | v2 downlink for loopback / `adb reverse` (u32 id, then u16 len + frame) | PC → phone |
| 42732 TCP/UDP | uplink media + 4-byte lane-id registration | phone → PC |
| 42740 TCP (configurable) | optional Direct LAN: ADP/1 over plain TCP (host listens, one guest connects) | one host ↔ one guest |
| 443 TCP (configurable) | optional cloud relay: ARP/1 over TLS (clients → server, outbound only) | client ↔ server |

## Cloud relay (optional, 0.3.0)

The optional cloud relay runs alongside the LAN server and never changes the
LAN ports, handshake or datagram formats:

- One outbound TLS/TCP connection per client to the `audiodrop-server` port
  (default 443), TLS 1.2+ with AEAD suites, no ALPN. The server certificate is
  signed by a private CA generated on the server; clients trust only the CA
  carried in the invite code (`AD1.` + base64url JSON: host, port, CA, token)
  and verify the connected host against the leaf SANs (DNS or IP).
- Framing: `u32le len | u8 type | body`; control frames are protobuf
  (`protos/relay.proto`), `MEDIA` frames are raw
  `u16le stream_id | 14-byte v2 Opus header | Opus payload`. The relay only
  forwards Opus frames (flags bit 3 set); it never transcodes, mixes or
  rewrites seq/timestamp/payload. Token roles (`pub` / `sub`), per-connection
  limits and per-room limits are enforced by the server; `relay/README.md`
  documents the CLI, limits and tests.
- Desktop and Android decode each subscribed stream locally (Opus decoder +
  small jitter buffer + PLC), mix the selected streams to 48 kHz / 16-bit
  stereo PCM and write it through a separate render sink (desktop
  `render_manager`; Android `PcmSink`, optionally also the injection queue).
- `audiodrop-agent` is an ordinary room participant for server-side audio
  sources (`tone`, `wav48`, `exec` raw PCM pipe) and Ogg Opus recording.

The Android cloud session runs in its own foreground service (`RelayService`,
types `mediaPlayback|microphone|mediaProjection` declared dynamically as
needed). With `CLOUD_RELAY` off (the default) no cloud socket, service or
network callback exists.

## Direct LAN (optional, 0.3.0)

Direct LAN (`ADP/1`) is a server-less one-to-one transport for phone ↔ phone,
PC ↔ PC and phone ↔ PC on the same network (Wi-Fi, hotspot, USB tethering,
Ethernet cable or `adb reverse`). It is always available and changes nothing
in the 42730 LAN mode or the cloud relay:

- Plain TCP on one port (default `42740`); the host binds `0.0.0.0`, a single
  guest connects. The host shows its local IPv4 addresses, the port and a
  fresh 6-digit pairing code; the guest sends AUTH with that code, the host
  answers WELCOME. A second connection while a guest is active is refused with
  `ERROR{LIMIT_EXCEEDED}`. AUTH window 10 s, idle timeout 20 s, heartbeat 5 s.
- The framing (`u32le len | u8 type | body`), the control messages
  (`protos/relay.proto`: AUTH, WELCOME, PUBLISH_REQ, PUBLISH_RESULT,
  UNPUBLISH, PING, PONG, ERROR) and the `MEDIA` body
  (`u16le stream_id | 14-byte v2 Opus header | Opus payload`) are shared with
  the cloud relay. Either side may publish one Opus stream at a time; the
  receiver validates the request, assigns the stream id (`PUBLISH_RESULT`) and
  feeds the received frames to the same decoder/jitter/mixer path used by the
  cloud relay (desktop `relay_mixer`; Android `RelayMixer`), so listening and
  Android injection behave identically.
- The desktop app runs ADP/1 in `direct_peer.{hpp,cpp}` (asio) and adds a
  **Direct** page; publishing is the publish card on the Send page, which
  switches the Send-page capture to Opus and publishes that capture tap.
  Android adds `DirectClient` / `DirectService` (foreground service with the
  same dynamic mediaPlayback/microphone/mediaProjection types) /
  `DirectController` and a **直连 / Direct** bottom-navigation tab.
- The transport is plaintext; the 6-digit code only prevents casual joins.
