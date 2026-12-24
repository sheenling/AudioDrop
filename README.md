# AudioDrop

[![GitHub release](https://img.shields.io/github/v/release/sheenling/AudioDrop?logo=github)](https://github.com/sheenling/AudioDrop/releases)
[![Licence](https://img.shields.io/github/license/sheenling/AudioDrop)](LICENSE)

AudioDrop streams audio both ways between a Windows PC or Mac and an Android
phone over the local network.

- **PC → phone** — listen to the PC on the phone (wireless headphones), or feed
  the PC's audio to other Android apps as a **virtual microphone**.
- **Phone → PC** — use the phone as a **wireless microphone**, or capture what
  the phone plays and send it back to the PC.

No cloud, no account, no driver — by default. The Windows agent captures with
WASAPI and the macOS agent with ScreenCaptureKit (system sound, macOS 13+) or
AUHAL (microphone); both stream 48 kHz stereo audio to the phone and reuse the
same UI and wire protocol. The Android app is Jetpack Compose. Virtual-mic
injection on Android 12+ works through wireless ADB, Shizuku or root — plain
playback needs none of them.

Version 0.2.0 added the **PCM v2** wire protocol (14-byte frame header,
per-frame sequence/timestamp, jitter buffer, packet-loss concealment,
closed-loop clock-drift correction) as the default, plus an optional **Opus**
codec (10 ms frames, VBR ~160 kbps stereo) selected on the PC. Legacy 0.1.1
peers keep working through the v1 handshake fallback.

Version 0.3.0 (2026-12-23) adds two optional transport modes on top of the
unchanged 42730 LAN protocol:

- **AudioDrop Relay** (`CLOUD_RELAY`, off by default): desktop and Android join
  a self-hosted room over one outbound TLS/TCP port (default 443) through the
  Go `audiodrop-server`, relay Opus streams without transcoding and mix
  subscribed streams on the device. A private CA generated at install time is
  trusted only through the imported invite code. The same release includes
  `audiodrop-agent` (Linux, optional) for server-side tone / WAV / command-pipe
  audio sources and Ogg Opus recording, offline
  `AudioDrop-server-linux-amd64.zip` / `-arm64.zip` server packages, and a new
  Android foreground service for cloud sessions. The desktop builds now link
  OpenSSL (via vcpkg) for pinned-CA TLS.
- **Direct LAN** (`ADP/1`, always available, no master switch, no relay
  server): two endpoints on the same network — phone ↔ phone, PC ↔ PC or phone
  ↔ PC — link directly over plain TCP (default port `42740`). One side hosts
  and shows its local IPv4 addresses, port and a fresh 6-digit pairing code;
  the other joins with those three values. Both sides can publish Opus audio
  (desktop: the Send-page capture with codec Opus, capture started on the
  Status page; Android: microphone or device audio) and mix the peer's stream
  locally; one guest is accepted at a time. Direct LAN is plaintext on the
  local network (the pairing code only gates joining); the cloud relay keeps
  its TLS / private-CA / token model. The desktop app gains a **Direct** page;
  Android gains a **直连 / Direct** tab.

The 0.3.0 Windows installer, macOS DMG, `relay` packages and both Android APKs
are built from this tree (the macOS 0.3.0 DMG was rebuilt on 2026-12-24 on
macOS 15.8.1 x86_64 with the same Direct and Cloud pages). 0.2.0 remains the
last build tested on a real Android phone.

## Features

| | |
|---|---|
| Three receive modes | 外放 (speaker/headphones), 麦克风 (virtual mic for other apps), 外放 + 注入 (both) |
| Two send lanes | 本机麦克风 (real microphone) and 本机外放 (other apps' playback, Android 10+); either or both |
| Two wire protocols | PCM v2 (default; 14-byte header, jitter buffer + PLC, closed-loop drift control) and PCM v1 legacy (selected on the PC; applies on the next connection) |
| Audio formats | 48 kHz stereo over the wire; 16-bit default (zero-conversion on the phone), 8-bit low-bandwidth and 24/32-bit/float debug/compat modes; 7.5 ms default frames (5 ms optional; high bit depths auto-fit to stay inside one UDP datagram) |
| Optional Opus | PC-selected (PCM / Opus, applies after Stop → Start); 10 ms frames; the phone decodes to 16-bit PCM into the same jitter buffer |
| Low latency | optional direct hardware buffer, adjustable jitter buffer, Wi-Fi high-performance lock |
| Bidirectional `adb reverse` | TCP 42730 (control), 42731 (v2 downlink), 42732 (uplink) |
| Optional cloud relay (0.3.0) | `CLOUD_RELAY` off by default: self-hosted `audiodrop-server` on one TLS/TCP port (default 443), Opus streams relayed unchanged per stream and mixed on the device; invite code carries host, port, token and CA; settings stay per app |
| Optional direct LAN (0.3.0) | server-less one-to-one TCP link (default port 42740, fresh 6-digit pairing code, plaintext) for phone ↔ phone and PC ↔ PC over Wi-Fi, a hotspot, USB tethering or an Ethernet cable; both sides publish Opus and mix the received stream locally; one guest at a time |
| Injection without root | pair wireless ADB once, or use Shizuku / root; per-app target list and live diagnostics |
| Everyday controls | floating ball, Quick Settings tile, tray icon, 简体中文 / English |
| Portable state | `settings.ini` and `audiodrop.log` live next to the exe |

## Requirements

| | |
|---|---|
| Windows | 10 / 11, 64-bit. The installer is per-user (no admin). A machine without the VC++ 2015-2022 redistributable needs it installed. |
| macOS | 12.0+ deployment target (Monterey or newer); the 0.3.0 `x64` DMG was built and runtime-tested only on macOS 15.8.1 x86_64 (12–14 and 26+ are untested; TCC-granted capture, real Metal and live Cloud/Direct peer sessions were not exercised there). OpenSSL 3.5.10 is linked statically for the optional cloud relay; Direct LAN uses plain TCP. The shipped `x64` DMG is for Intel Macs; on Apple Silicon run it through Rosetta 2 or build the native `arm64` package on an arm64 Mac (Apple has said macOS 26 is the last Intel Mac release and Rosetta 2 runs through macOS 27). System-sound capture needs macOS 13+ (mic capture, uplink and UI are designed to work on 12+). UI is Cocoa + Metal (layer-backed view) with an OpenGL 3.2 Core fallback for Macs/VMs without Metal (OpenGL is deprecated; use a Metal-capable Mac on 26+). The bundle includes the canonical app icon, localized App/Window menus, saves and clamps its window frame, writes `settings.ini` atomically, and runs only one instance (an `flock` lock; a second launch brings the existing window back, including from the background). The Mac UI uses a 0.84× type scale (13.02 pt body, 19.32 pt headings) and a 720×480 pt default window (min 680×430 pt) so it stays readable yet compact beside the menu bar and Dock even on a 1280×800 MacBook screen. |
| Android | 7.0+ (API 24). 麦克风 injection: Android 12+. 本机外放 capture: Android 10+. |
| Network | Same LAN, Wi-Fi or USB tethering (or `adb reverse`). Nothing is exposed to the internet — but see the trusted-network note under [Notes](#notes). |

## Download

| File | For |
|---|---|
| `AudioDrop-windows-x64.exe` | Windows 10/11 installer — choose the folder, shortcuts, optional launch (version 0.3.0) |
| `AudioDrop-macos-x64.dmg` | Intel Macs, macOS 12.0+ — version 0.3.0 (built 2026-12-24 on macOS 15.8.1, OpenSSL 3.5.10 static); drag `AudioDrop.app` to Applications; ad-hoc signed (not notarized); on Apple Silicon run via Rosetta 2 or build `arm64` with `desktop/build-macos.sh` |
| `AudioDrop-android-arm64.apk` | most phones (arm64-v8a) — version 0.3.0 (3019) |
| `AudioDrop-android-arm32.apk` | older 32-bit phones (armeabi-v7a) — version 0.3.0 (3019) |
| `AudioDrop-server-linux-amd64.zip` | offline Linux x86_64 relay server package (server, install/uninstall scripts, systemd unit, operator README; the optional agent is built on Linux with libopus) — version 0.3.0 |
| `AudioDrop-server-linux-arm64.zip` | offline Linux arm64 relay server package — version 0.3.0 |

All are attached to [Releases](https://github.com/sheenling/AudioDrop/releases).

## Quick start

1. **PC** — run `AudioDrop-windows-x64.exe` and allow the Windows Firewall prompt on
   private networks. **Mac** — open `AudioDrop-macos-x64.dmg`, drag `AudioDrop.app`
   to Applications and launch it, allowing the microphone / Screen & System Audio
   Recording and incoming-connection (local network) prompts when asked (see the macOS notes
   below if Gatekeeper blocks a downloaded copy). The 状态 page shows the address
   to type on the phone.
2. **Phone** — install the APK, enter that address and port `42730`, tap 连接.
3. **Pick a receive mode** on 首页 and turn the 接收 switch on:
   - 外放 — the phone plays the PC's audio.
   - 麦克风 — the PC's audio is injected into selected apps as a microphone
     (set up the 注入 tab first; Android 12+).
   - 外放 + 注入 — both at once.
4. **Send the phone's audio back** with the 发送 card: 本机麦克风, 本机外放, or
   两个都发. Pick the PC's output device on the 接收 page.

The two directions are independent: receiving does not require sending, and
vice versa.

On the PC's 发送 page you can choose the wire protocol (PCM v2 default or PCM
v1 legacy), the codec (PCM or Opus), the PCM bit depth and the frame length.
Codec, bit-depth and frame-length changes apply after Stop → Start; the
protocol version applies on the next connection. The jitter-buffer slider
(抖动缓冲, 5–80 ms, default 15 ms) on the phone's 声音 page sets the PCM v2 /
Opus target and applies on the next connection.

## The phone modes

| Mode | What the phone does | Needs |
|---|---|---|
| 外放 | plays the PC's audio on the speaker or headphones | — |
| 麦克风 | hands the PC's audio to other apps as a fake microphone (voice messages and recorders see it as a real mic) | Android 12+, the 注入 tab set up, all recorders or a chosen target list |
| 外放 + 注入 | plays and injects the same audio at once | same as 麦克风 |
| 本机麦克风 (send) | streams the phone's real microphone to the PC | microphone permission |
| 本机外放 (send) | streams other apps' playback to the PC | Android 10+, screen-capture consent |

注入增益 (what injected apps record) and 外放音量 (speaker level) are separate
sliders on 首页 and do not follow the phone's volume keys.

## Injection setup

1. Open the 注入 tab and choose a channel: 无线 ADB, Shizuku or Root.
2. **无线 ADB** — tap 配对无线调试, then open Developer options → 无线调试 →
   使用配对码配对设备 and leave that dialog open. The app finds the port and
   asks for the six-digit code in the notification shade, so the dialog never
   closes. Pair once; it reconnects while wireless debugging stays on.
3. Choose **接管全部录音应用** (every recorder hears the PC) or **跟随应用**
   (only the ticked apps do), then start injection.
4. Re-open the target app after the policy registers. The 诊断 section shows
   whether its recorders landed on the injected channel.

Injection is fixed at 48 kHz. If the PC sends another rate, enable 注入重采样
in 设置 — otherwise set the PC to `48000 Hz`.

## Notes

- The installer is **per-user**: it goes to `%LOCALAPPDATA%\Programs\AudioDrop`
  with no UAC prompt. Settings and logs stay in that folder; an old
  `%APPDATA%\AudioDrop\settings.ini` is migrated on first launch. Re-running the
  installer while AudioDrop is running stops with a message — quit from the tray
  icon first. Uninstalling also removes `settings.ini`, `audiodrop.log` and the
  shortcuts.
- Closing the window can minimise to the tray (设置 → 关闭窗口时最小化到托盘),
  so streaming continues in the background. The tray menu has 显示 AudioDrop
  (show) and 退出 (quit). Only one instance runs; launching the exe again
  restores the existing window, even from the tray.
- **macOS** — `settings.ini` and `audiodrop.log` live in
  `~/Library/Application Support/AudioDrop/` (a signed `.app` bundle is not
  writable). Closing the window keeps the app running in the Dock so streaming
  continues; click the Dock icon (or launch AudioDrop again — only one instance
  runs; a second launch hands off without touching the running instance's log and
  brings the existing window back and to the front) to
  reopen it, or turn off 设置 → 关闭窗口后继续在后台运行 if closing should quit.
  The window opens at 720×480 pt (min 680×430 pt; resizable, pages scroll when
  short) and remembers its last size and position between launches. The menu bar
  has the standard App and Window menus (⌘W close, ⌘M minimize, ⌘Q quit) whose
  titles follow the in-app 简体中文 / English language setting; quitting stops the
  server and saves settings. If the app cannot create its window, it shows an
  error alert instead of exiting silently.
  Allow **麦克风** for the microphone source and **屏幕与系统音频录制** for the
  system-sound source (macOS 13+), plus incoming connections / local network when
  the system asks. The DMG is ad-hoc signed and not notarized: a copy downloaded from the
  internet is quarantined, and on macOS 15+ right-click → Open no longer bypasses
  Gatekeeper — use System Settings → Privacy & Security → **Open Anyway**, or
  run `xattr -dr com.apple.quarantine /Applications/AudioDrop.app`.
- **Cloud relay (optional, 0.3.0).** Turn on 设置 → 云端 / Settings → Cloud
  relay, paste an `AD1.` invite code created on the server
  (`audiodrop-server invite --dir /etc/audiodrop --room R --id ID --pub --sub`),
  then Connect. The server package and operator guide live in
  [relay/README.md](relay/README.md); the server only ever listens on its one
  TLS/TCP port, and clients only make outbound connections. With the switch off
  (default) the app opens no cloud socket and the LAN behaviour is unchanged.
- **Direct LAN (0.3.0).** On the desktop open 直连 / Direct, on Android open
  the 直连 / Direct tab. One device taps Start hosting and shows its local IPv4
  addresses (including 169.254.x.x for a direct Ethernet cable), the port
  (default 42740) and a fresh 6-digit pairing code; the other enters an
  address, the port and the code and taps Connect. Both sides can publish
  (desktop: tick "Publish local capture" and run the Send-page capture with
  codec Opus; Android: Off / Microphone / Device audio) and automatically play
  the peer's stream. No server and no cloud; plaintext on the local network.
- **Trusted local networks only** for the LAN modes. The LAN wire protocol is
  plaintext with no authentication or encryption: any device on the same
  network that can reach the port can connect, play the PC's audio and send
  audio to the PC. Direct LAN is plaintext too: its 6-digit pairing code only
  gates joining and does not encrypt audio. Never forward the LAN ports to the
  internet. (The optional cloud relay is separate: it requires TLS, a CA from
  the invite and a signed token, and must be exposed as its own port.)
- **Several phones at once.** One PC serves any number of phones; every phone
  negotiates its own protocol version and codec, so 0.1.1 phones keep working
  next to 0.2.0 ones. Phones sending back to the PC appear under 正在接收的手机
  on the 接收 page.
- **Bluetooth is not a supported transport** — link over Wi-Fi, USB tethering or
  `adb reverse`. Bluetooth SCO microphones are not captured; built-in, wired and
  USB microphones are.
- 本机外放 uses the screen-capture consent dialog. Calls cannot be captured and
  apps may opt out; 设置 → 扫描应用的外放捕获支持 lists the apps whose audio
  cannot be captured.
- Android 14+ only allows starting microphone capture from the app itself, not
  from the floating ball.
- USB tethering works and is the most stable link. `adb reverse` forwards TCP
  only; forward all three ports (`adb reverse tcp:42730 tcp:42730`,
  `adb reverse tcp:42731 tcp:42731`, `adb reverse tcp:42732 tcp:42732`) and
  both directions work over USB.

## Troubleshooting

- **Cannot connect** — same LAN? firewall allowed? type the address shown on the
  PC's 状态 page, port `42730`.
- **No sound in 外放** — check the 接收 switch, 外放音量 and the phone's media
  volume. Low-latency mode falls back automatically when the device refuses it.
  On v2, check 当前音频信息 on the 声音 page (codec, frame, jitter, late, plc).
- **注入 did not take effect** — Android 12+? target app re-opened? check the
  诊断 list; some ROMs do not honour audio-policy injection.
- **Stutter** — raise 抖动缓冲 on the 声音 page (or 预缓冲 for legacy PCM v1),
  keep the phone off power saving, and enable Wi-Fi 高性能锁 in 设置.

More: [docs/usage.md](docs/usage.md).

## How it works

Commands are little-endian `u32` words over TCP `42730`. PCM v2 and Opus
datagrams share a 14-byte header (magic `0x4441`, version 2, flags, sequence,
48 kHz sample timestamp, payload length ≤ 1440) on UDP `42730`; over `adb
reverse` the same frames travel on TCP `42731` (2-byte length prefix after the
playback id). The uplink uses `42732/UDP` (same header on v2) and `42732/TCP`.
Registration datagrams (4-byte ids) are repeated until audio flows, so one lost
packet does not silence a lane. Legacy v1 peers use bare PCM datagrams. See
[docs/design.md](docs/design.md).

The optional cloud relay (0.3.0) is a second, independent transport: a custom
length-prefixed protocol over TLS/TCP on the server's single port, carrying the
same 14-byte Opus v2 frames inside `MEDIA` frames, plus protobuf control
messages defined in `protos/relay.proto`. The server forwards each stream to
its subscribers without decoding it; receivers decode and mix locally. See
[relay/README.md](relay/README.md).

Direct LAN (0.3.0) is a third, server-less transport: the same framing,
`protos/relay.proto` control messages and 14-byte Opus v2 `MEDIA` frames over
plain TCP on one port (default 42740) between one host and one guest. The
handshake is AUTH (6-digit pairing code) → WELCOME; either side may request a
publish stream (PUBLISH_REQ / PUBLISH_RESULT / UNPUBLISH) and the receiver
assigns the stream id; PING/PONG heartbeat closes a dead link after 20 s.

## Build from source

Desktop: Windows — Visual Studio 2022, vcpkg, CMake + Ninja; macOS — Xcode
Command Line Tools and `desktop/build-macos.sh` (bootstraps vcpkg, builds the
bundle, runs `pcm_v2_test`, `relay_frame_test`, `relay_loopback_test` and
`direct_loopback_test`, signs ad-hoc and writes
`dist/AudioDrop-macos-<x64|arm64>.dmg`). Android: SDK 35, JDK 17, plus the
Android NDK only if you want to rebuild the Opus JNI library. The exact
commands, the Windows NSIS installer step and the repository layout are in
[docs/build.md](docs/build.md). The repository ships source only (the prebuilt
Opus `.so` is not committed) — dependencies come from vcpkg and Gradle.

## Documentation

- [docs/usage.md](docs/usage.md) — every page and control of both apps, injection pairing, troubleshooting
- [docs/design.md](docs/design.md) — transport, protocol, injection and ports
- [docs/build.md](docs/build.md) — build from source, repository layout
- [relay/README.md](relay/README.md) — optional cloud relay: Go server and agent layout, build/tests, offline Linux packages, server CLI
- [docs/16-macos-port.md](docs/16-macos-port.md) — macOS port details: ScreenCaptureKit/AUHAL backends, icon, localized menus, Metal/OpenGL views, termination, `flock` single-instance handoff, permissions, build steps, audit fixes and the macOS version compatibility notes (Chinese)

## Licence

Apache-2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).

AudioDrop is built on [audio-share](https://github.com/mkckr0/audio-share)
(Apache-2.0): the desktop capture/transport core and the Android app's UI,
networking and playback code. The injection design references VirtuMic and
Shellom (MIT) without copying code. NOTICE lists the desktop and Android
runtime libraries too (Opus, SoX Resampler, HiddenApiBypass, Shizuku, Kadb,
Conscrypt).
