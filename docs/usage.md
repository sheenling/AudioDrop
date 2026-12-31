# Usage

## Windows agent

Run `audiodrop.exe` — the installer and the portable folder run the same app.
`settings.ini` and `audiodrop.log` are written **next to the exe**, so keep that
folder writable (the per-user installer under
`%LOCALAPPDATA%\Programs\AudioDrop` always is). The log is truncated at each
launch. A legacy `%APPDATA%\AudioDrop\settings.ini` is migrated on first launch;
uninstalling removes the program, `README.txt`, `LICENSE.txt`,
`THIRD-PARTY-NOTICES.txt`, `settings.ini`, `audiodrop.log` and the shortcuts.

The installer refuses to run while AudioDrop is running and shows 「AudioDrop
正在运行。请先从托盘图标退出，然后重新运行安装程序。」 — quit from the tray icon,
then run the installer again. Only one instance runs: launching the exe again
brings the existing window back, even from the tray.

### Pages

The sidebar lists, from top to bottom, 状态 / Status, 发送 / Send, 接收 /
Receive, 直连 / Direct, 云端 / Cloud (only while 设置 → 云端中继 is on) and
设置 / Settings. At the bottom of the sidebar, on every page, are the global
启动 / 停止 button (it turns into 重新启动 / Restart if capture died), the
run-state line and the version. Capture is started and stopped only there.

| Page | What it does |
|---|---|
| 状态 / Status | run state (运行中 / 未运行 / 采集已中断), the listening address and the current source, three live stats (已连接设备 / 采样率 / 声道), the bind address (choose an adapter, `127.0.0.1` for local/adb reverse, or `0.0.0.0` for all) and port (default `42730`), and a card showing the address to type on the phone with a copy button; the old 链路 / Link page was merged here |
| 发送 / Send | pick the source — 电脑输出 · 系统声音 (WASAPI loopback of what the PC plays) or 电脑输入 · 麦克风 (a real recording device) — and the stream format: protocol (PCM v2 / PCM v1 legacy), codec (PCM / Opus), PCM bit depth and frame length; at the bottom, the publish cards (see below) |
| 接收 / Receive | which output device plays the phone's audio; the two uplink lanes (麦克风 / 外放, the phone's real microphone and its own output) are independent and are started from the phone |
| 设置 / Settings | launch behaviour, log level, language, log folder, About, and the optional 云端中继（AudioDrop Relay）switch |
| 直连 / Direct | Direct LAN (ADP/1), no server: host or join another endpoint on the same network with an address, port and 6-digit pairing code; play the peer's audio (version 0.3.0) |
| 云端 / Cloud | optional AudioDrop Relay, shown when 设置 → 云端中继 is on: paste/import the invite, connect, pick room streams and listen mode |

Format details on 发送: **protocol** is `PCM v2` (default) or `PCM v1` legacy
(`settings.ini` `proto_version=2|1`) and applies on the next connection.
**Codec** is `PCM` or `Opus` (10 ms frames, ~160 kbps stereo); the phone
follows the negotiated codec and falls back to PCM v2 if its APK has no Opus
library. **PCM bit depth** defaults to `16-bit` (zero-conversion on the phone)
and can be `8-bit` (unsigned with TPDF dither, half bandwidth, hissy) or
`24-bit` / `32-bit` / `32-bit float` for debug/compat. **Frame length** is
`7.5 ms` (1440 B at 16-bit) by default or `5 ms`; 24-bit auto-fits to 5 ms and
32-bit/float to 3.5 ms so one frame fits the 1454-byte datagram. The wire
format is always 48 kHz stereo: mono devices are upmixed on the PC and other
device rates are resampled by soxr. Codec, bit depth and frame length changes
apply after Stop → Start; the protocol version applies on the next connection.

### Publishing from 发送 / Send

The publish cards at the bottom of 发送 / Send reuse the capture selected above
them (电脑输出 · 系统声音 or 电脑输入 · 麦克风) and never start capture by
themselves:

- **发布本机采集到云端 / Publish local capture to the cloud** — only shown
  while 设置 → 云端中继 is on; stored as `cloud_publish`.
- **发布本机采集（给对端收听）/ Publish local capture (for the peer to
  listen)** — always shown; stored as `direct_publish`.

Ticking either card switches the capture to Opus (PCM v2, 10 ms frames) if it
is still PCM and notes that 停止 → 启动 is needed; the relay and Direct LAN
only carry Opus. Use the global 启动 / 停止 button in the sidebar to run
capture; while capture is stopped or still encodes PCM the card warns that
there are no Opus frames to send.

### 状态 / Status page

The first card shows the run state (运行中 / 未运行 / 采集已中断 with the
capture error), the address the server is actually listening on and the
source. Three live stats follow: 已连接设备 (phones holding a playback), 采样率
and 声道. The **监听地址** card holds the old 链路 / Link controls: the address
is the network adapter to listen on — an adapter's address, `127.0.0.1` (local
only, for `adb reverse`) or `0.0.0.0` (all adapters) — and the port (default
`42730`, clamped to 1–65533 because the uplink listens on port + 2). While the
agent is running, address and port edits apply only after 停止 → 启动 and the
page keeps showing the address it is actually listening on so phones can keep
using it. Below it, a card shows the address to type on the phone with a
复制 / Copy button, then any start error (启动失败) and the connection notes.

### 接收 / Receive page

麦克风 (the phone's real microphone) and 外放 (the phone's own output) are
independent lanes, each with its own PC output device, 音量 and 增益. A device
change applies the next time the phone starts that lane (toggle 发送 off/on on
the phone to move a running lane); 音量 and 增益 act on audio already arriving.
If a lane's device is the same device the 发送 page captures, the page warns
that the phone may hear its own echo and offers 换成其它设备. To use phone audio
as a microphone in another PC app, pick a virtual cable (e.g. VoiceMeeter
Input / CABLE Input) and select the matching Output device as the microphone
in WeChat or Discord.

正在接收的手机 lists every live uplink lane as `#id` plus `mic`/`out`, channels,
data sent, and on v2 `buf` (buffered ms), `late`, `plc`, `lost` and `drop`
counters; the same phone can appear twice, once per lane. Each lane costs
768 kbit/s (mono) or 1.5 Mbit/s (stereo). Several phones can send at once, and
stopping a lane on the phone does not affect the PC → phone stream.

### Settings page

| Item | Meaning |
|---|---|
| 打开程序后自动开始 | start streaming as soon as the app launches. This does **not** create a Windows start-up entry; it only affects the current launch |
| 关闭窗口时最小化到托盘 | the X button parks the app in the tray and keeps streaming; turn it off if X should quit |
| 日志级别 | `trace`, `debug`, `info`, `warn`, `error` |
| 语言 | 简体中文 / English |
| 云端中继（AudioDrop Relay） | master switch for the optional cloud relay (off by default); when on, a 云端 / Cloud page appears in the sidebar |
| 打开日志文件夹 | opens the folder that contains `audiodrop.log`; the full path is shown below the button |
| 关于 | version and the GitHub releases button |

With close-to-tray on, reopen or quit from the tray icon (显示 AudioDrop /
退出). The first run may raise a Windows Firewall prompt — allow it on
**private** networks.

### USB and adb reverse

USB tethering is the most stable link: enable it on the phone, the PC gets
another adapter, and the phone connects to that adapter's address.

`adb reverse` forwards **TCP only**. Forward all three ports so both directions
work over USB (42731 TCP carries the v2 downlink in place of UDP, and 42732
carries the uplink) and point the Android app at `127.0.0.1`:

```
adb reverse tcp:42730 tcp:42730
adb reverse tcp:42731 tcp:42731
adb reverse tcp:42732 tcp:42732
```

With a v1 legacy connection the downlink is UDP only, which `adb reverse`
cannot carry — use Wi-Fi or USB tethering for v1 playback.

## macOS agent

The macOS agent (`AudioDrop.app` from `AudioDrop-macos-x64.dmg`, or built with
`desktop/build-macos.sh`; `Contents/Resources/` ships `LICENSE.txt`,
`NOTICE.txt` and a macOS `THIRD-PARTY-NOTICES.txt`) reuses the same UI, pages,
Send format options, protocol and ports as the Windows agent below. The
sidebar is the same as on Windows: 状态 / 发送 / 接收 / 直连 / 云端 (only after
设置 → 云端中继（AudioDrop Relay）is turned on) / 设置, with the global
启动 / 停止 button at the bottom and the publish cards on 发送 / Send. The
cloud and Direct pages keep their settings as `cloud_*` / `direct_*` keys in
the same `settings.ini`, and the cloud relay's OpenSSL is linked into the app
statically (no third-party dylibs). With the cloud switch off (the default) no
cloud socket is opened and the LAN behaviour is unchanged. Use the cloud and
Direct LAN steps further down in this document.

- **State** — `settings.ini` and `audiodrop.log` live in
  `~/Library/Application Support/AudioDrop/` (a signed `.app` bundle is not
  writable); 打开日志文件夹 opens that folder.
- **Send source** — 电脑输出 · 系统声音 captures the Mac's playback with
  ScreenCaptureKit (macOS 13+, excluding AudioDrop's own output so uplink
  playback is never captured back); 电脑输入 · 麦克风 captures the selected
  input device with AUHAL. Both are converted to 48 kHz / stereo by the same
  framer and sent in the same PCM v2 / Opus / v1 formats on UDP `42730`
  (TCP `42731` over `adb reverse`).
- **Receive** — the two uplink lanes play through AUHAL output units to the
  devices chosen on 接收; the default device is listed first. A device change
  applies the next time the phone starts that lane, while 音量/增益 act
  immediately. The Windows "same device as capture" echo warning is not shown
  on macOS because system capture excludes this process.
- **Closing the window** — with 关闭窗口后继续在后台运行 on (the default),
  closing the window keeps the app in the Dock and streaming continues; click
  the Dock icon, or launch AudioDrop again (only one instance runs — a second
  launch brings the existing window back to the front), to reopen it, and use
  Cmd+Q to quit. Turn it off to quit when the window closes. The menu bar has
  the standard App and Window menus (⌘W close, ⌘M minimize, ⌘Q quit — which
  stops the server and saves settings); their titles follow the in-app
  简体中文 / English setting. The window remembers its size and position, and
  an error alert is shown if it cannot be created. There is no menu-bar icon;
  the Dock is the macOS equivalent of the tray.
- **Permissions** — the first capture raises the system prompt for **麦克风**
  (microphone source) or **屏幕与系统音频录制** (system-sound source, macOS
  13+); the firewall also asks whether AudioDrop may accept incoming
  connections when the server starts, and macOS 15+ may ask for local-network
  access. Allow them. After a denial, enable AudioDrop in System Settings →
  Privacy & Security → Microphone / Screen & System Audio Recording and restart
  the app; an ad-hoc rebuild can be treated as a new app and prompt again. The DMG is ad-hoc signed and not notarized: a
  downloaded copy is quarantined, and on macOS 15+ right-click → Open no longer
  bypasses Gatekeeper — use System Settings → Privacy & Security → **Open
  Anyway**, or run `xattr -dr com.apple.quarantine /Applications/AudioDrop.app`.
- **macOS versions** — macOS 12.0 or later; system-sound capture needs
  macOS 13+. On a Mac without Metal (some virtual machines) the UI falls back
  to OpenGL 3.2 Core automatically; OpenGL is deprecated, so on macOS 26+ use a
  Mac with Metal.
- **Apple Silicon** — the published DMG is Intel x64; run it through Rosetta 2
  or build the native `arm64` package on an arm64 Mac with
  `desktop/build-macos.sh`.

## Android app

Five tabs: **首页**, **注入**, **声音**, **直连**, **设置**. Turning on
**设置 → 云端中继** adds the **云端 / 房间** (Cloud / Room) entry under
设置 (see Cloud relay below).

### 首页 / Home

- **主机 / 端口** and **连接** — connects to the PC. Connecting does not start
  audio; the two cards below own that.
- **接收（电脑 → 手机）** — the master switch turns reception on. Pick how the
  phone uses the PC's audio:
  - **外放** — play it on the speaker or headphones.
  - **麦克风** — inject it into other apps as a microphone (set up 注入 first).
  - **外放 + 注入** — both.
  If nothing was chosen yet, turning the switch on defaults to 外放.
  **注入增益** (0–200 %) sets what injected apps record; **外放音量** (0–100 %)
  sets the speaker level. Neither follows the phone's volume keys.
- **发送（手机 → 电脑）** — the master switch starts the last-used lane. The
  chips are toggles:
  - **手机麦克风 / Phone microphone** — stream the phone's real microphone.
  - **手机输出声 / Phone output** — stream other apps' playback (Android 10+,
    screen-capture consent; calls cannot be captured and apps may opt out).
  - **两个都发 / Both** — both lanes at once.
  Each sending lane shows its state, data sent, dropped frames, queue delay,
  input device / channels and errors.
- **状态** — playback log and errors; when playback drops samples it adds
  `已丢弃 N KiB（缓冲不足，可在「声音」页调大缓冲）`.

The two directions are independent: you can receive, send, both or neither.

### 直连 / Direct

Direct LAN (0.3.0) links two AudioDrop endpoints on the same network without a
server — phone ↔ phone, phone ↔ computer or computer ↔ computer over Wi-Fi, a
phone hotspot, USB tethering, an Ethernet cable or `adb reverse`. It is always
available (no master switch) and does not change the PC-hosted LAN mode or the
cloud relay.

- **主机 / Host (this device)** — port (default `42740`), then **开始主机 /
  Start hosting**. The tab shows a fresh 6-digit pairing code (new for every
  start) and this device's local IPv4 addresses (including `169.254.x.x` for a
  direct Ethernet cable); give the other device one address, the port and the
  code. One guest is accepted at a time; the host keeps listening after a guest
  leaves and refuses extra connections without disturbing the active one. On
  Android the default port 42740 lies inside the system's ephemeral port range,
  so a momentarily busy bind is retried for up to 5 seconds; if it still fails,
  wait a moment and retry or choose another port.
- **加入主机 / Join a host** — enter the host address, port and 6-digit code,
  then **连接 / Connect**. There is one attempt and no automatic reconnect: if
  it fails, check the values and retry.
- **Status** — state, last error, peer device, RTT, session id, rx/tx bytes and
  media frames, the received stream's label/source/channels/frame/bitrate and
  the local jitter/PLC/late/drop counters while listening.
- **Publish** — 关闭 / 手机麦克风 / 手机输出声 (Off / Phone microphone / Phone
  output) sends this phone's audio to the peer; 手机输出声 needs Android 10+,
  the microphone permission and screen-capture consent, exactly as for the
  cloud relay. Publishing is enabled while a peer is connected.
- **Injection** — “将直连收到的声音注入” feeds the peer's audio into the
  injection channel when injection is attached and the Home receive mode is
  麦克风 or 外放 + 注入 (same gate as the cloud relay).
- Direct LAN is **plaintext** on the local network; the pairing code only
  gates joining and does not encrypt audio. Use it on trusted networks only.

### 注入 / Injection

Requires **Android 12 or newer**. The page shows 已生效 / 未生效 / 失败 and a
Stop button, then the setup:

1. **Channel** — 无线 ADB, Shizuku or Root. Any of them works; they differ only
   in how the shell identity is obtained, not in audio latency.
   - **无线 ADB** — 配对无线调试. Open Developer options → 无线调试 →
     使用配对码配对设备 and leave that dialog open; the app finds the
     port and asks for the six-digit code in the notification shade, so the
     dialog is never closed. Pair once. Notification permission is required.
   - **Shizuku** — open Shizuku and authorise AudioDrop once.
   - **Root** — a rooted phone that has granted AudioDrop root.
2. **麦克风处理** — **接管全部录音应用** (every recorder hears the PC) or
   **跟随应用** (only the ticked apps). The choice is applied when injection
   starts; changing it needs Stop → Start again.
3. **目标应用** — search or tick the apps for 跟随应用. The list can be filtered
   to apps that declare recording permission.
4. **诊断** — once injection is active, shows each recorder (UID / package /
   muted) and whether it landed on the injected channel. Use it to confirm that
   the target app really took the injected mic.

A backup section prints the equivalent ADB command, so injection can also be
started from a PC over USB or wireless ADB.

Injection always runs at 48 kHz. If the PC sends 44.1 or 96 kHz, turn on
**注入重采样** (设置); with it off, the PC must be set to `48000 Hz`.

### 声音 / Audio

Processing is split per path. Every switch takes effect on the next audio packet.

| Section | Controls |
|---|---|
| 当前音频信息 | read-only: the negotiated stream (codec, frame length, sample rate, channels, wire encoding) and the track the phone opened — buffer size, whether low-latency is active, plus codec/frame/jitter/late/plc counters. Empty until playback starts |
| 麦克风（注入） | 降噪, 单声道, 自动音量 (AGC), 房间混响 — applied to what injected apps record |
| 外放 | the same four switches — applied to the speaker |
| 延迟与抗卡顿 | **抖动缓冲** (5–80 ms, default 15 ms; PCM v2 / Opus target, next connect), **缓冲区倍数** (1×–10× MinBufferSize; higher is safer, lower is faster; skipped while low-latency mode is active) and **预缓冲** (legacy PCM v1 only; 0–150 ms in 10 ms steps; 0 = off, adds the same amount of latency) |
| 外放响度 | **响度增强器** (0–3000 mB in 100 mB steps; 0 = unchanged, 500–1500 mB is the useful range, louder clips) |
| 音量在哪调 / Where is volume | a pointer card: speaker volume and injection gain sit on 首页 next to the 接收 switch |

Buffer, prebuffer, jitter target and loudness changes apply on the next
connection, and the loudness enhancer also disables low-latency (an effect needs
the system mixer).
The four processing switches apply on the next audio packet. Volume and gain
are not here — they live on 首页, next to the 接收 switch, and 本机音频能力 is
on 设置.

### 设置 / Settings

| Group | Items |
|---|---|
| 播放与连接 | 断线自动重连, Wi-Fi 高性能锁 (keeps Wi-Fi low-latency, costs battery), 低延迟模式 (direct hardware buffer, falls back when unsupported; off = system mixer), 注入重采样 |
| 云端中继 | master switch (off by default); when on, 云端 / 房间 (Cloud / Room) opens invite import, connection, room streams and publishing |
| 本机音频能力 | one row; opens a dialog with the phone's native rate, frames per buffer, burst, output channels, output device and low-latency support |
| 注入 | 打开无线调试页面, 清除已保存的配对密钥 (after a failed pairing or a new wireless-debugging session) |
| 后台运行 | 请求忽略电池优化 / 电池优化设置 — needed for long sessions on aggressive ROMs; the 悬浮球 row turns on the floating ball (overlay permission). Its panel has connect, inject, the three receive modes, volume/gain, the three send lanes and start/stop |
| 麦克风 | 用哪个麦克风发送 (跟随系统 / 手机内置麦克风 / 耳机麦克风), 发送声道数 (自动 / 单声道 / 立体声) — both in one dialog |
| 手机输出声捕获支持 | lists the apps whose audio cannot be captured |
| 通知 | 通知设置 |
| 关于 | 许可证, GitHub 发布页 |

Defaults: 主机 starts as `192.168.` and 端口 is `42730`; 断线自动重连, 低延迟模式
and 注入重采样 are on, Wi-Fi 高性能锁 is off; 抖动缓冲 15 ms, 缓冲区倍数 1×,
预缓冲 0 and 响度增强器 0.

The **Quick Settings tile** toggles playback. The floating ball can start and
stop both directions from its panel; on Android 14+ microphone capture must be
started from the app itself, so the ball asks you to open AudioDrop for
手机麦克风 (Phone microphone).

### Permissions

- **Network** (Internet, Wi-Fi state/change) — install-time only. A Wi-Fi
  multicast lock is taken while 无线 ADB pairing searches for the pairing port
  over mDNS.
- **麦克风 (RECORD_AUDIO)** — requested from 首页 the first time a send lane
  starts; both lanes need it (手机输出声's playback capture requires it too).
- **通知 (Android 13+)** — foreground-service notifications for playback and
  sending; 无线 ADB pairing needs the notification permission to show the
  six-digit-code prompt.
- **屏幕录制** — the system consent dialog for 手机输出声, shown when the lane starts.
- **悬浮球** — the overlay permission is granted on the system screen when the
  switch under 设置 → 后台运行 is turned on.
- **忽略电池优化** — optional, from 设置 → 后台运行.
- **修改音频设置 (MODIFY_AUDIO_SETTINGS)** — install-time only. Lets 手机输出声
  capture (LAN uplink and cloud/Direct 手机输出声 publishing) mute the media
  stream while it records, since playback capture takes the mix before volume
  is applied, and restore the previous volume afterwards; if a ROM refuses the
  mute, playback simply stays audible.
- **Installed-app list (QUERY_ALL_PACKAGES)** — lists launcher apps and all
  recorders for the 跟随应用 picker, and the apps scanned by 手机输出声捕获支持.
- No location, contacts or storage permission is requested.

## Troubleshooting

| Symptom | What to check |
|---|---|
| 连不上 / 连接超时 | same LAN; firewall allowed; the address on the PC's 状态 page; port `42730` |
| 电脑端还没有开始采集声音 | press 启动 at the bottom of the PC app's sidebar (any page; the 状态 page shows the address) |
| 需要屏幕录制授权 | allow the consent dialog, then turn 手机输出声 on again |
| 麦克风正被其它应用占用 | close the other recorder (call app, voice assistant) |
| 手机输出声捕获需要 Android 10 及以上 | 手机输出声 is unavailable on Android 8/9; 手机麦克风 still works |
| Android 14+ 只允许从应用内启动麦克风采集 | open AudioDrop and start the lane there, not from the floating ball |
| 注入需要 Android 12 及以上 | injection is unavailable below Android 12 |
| 注入需要 48 kHz | enable 注入重采样 or set the PC to `48000 Hz` |
| 策略已注册，但系统没有给出注入通道 | the ROM refused the mix; diagnostics will keep showing the real mic |
| 未接管（诊断） | re-open the target app; if it stays on the real mic, the ROM does not honour audio-policy injection |
| 卡顿 / 断音 | raise 抖动缓冲 (or 预缓冲 on legacy PCM v1), raise 缓冲区倍数, enable Wi-Fi 高性能锁, leave battery optimisation alone |
| 只有 TCP（adb reverse）时没有电脑声音 | forward all three ports (42730/42731/42732 TCP); 42731 carries the v2 downlink |
| macOS: Gatekeeper 阻止打开下载的 DMG | System Settings → Privacy & Security → Open Anyway, or `xattr -dr com.apple.quarantine /Applications/AudioDrop.app` |
| macOS: 麦克风/屏幕与系统音频录制未授权 | enable AudioDrop in System Settings → Privacy & Security, then restart the app; an ad-hoc rebuild may prompt again |
| macOS: 系统声音采集需要 macOS 13 或更高版本 | ScreenCaptureKit audio capture starts at macOS 13; use the microphone source on macOS 12, or update macOS |
| macOS: 启动后提示已在运行 | only one instance runs; click the existing app in the Dock, or quit it with Cmd+Q and relaunch |

## Ports

| Port | Protocol | Direction |
|---|---|---|
| 42730 TCP | commands | both |
| 42730 UDP | playback media (PC → phone); 4-byte playback-id registration (phone → PC) | both |
| 42731 TCP | v2 downlink for loopback / `adb reverse` (u32 id, then u16 len + frame) | PC → phone |
| 42732 TCP/UDP | uplink media + 4-byte lane-id registration | phone → PC |
| 42740 TCP (configurable) | optional Direct LAN (ADP/1): host listens, one guest connects; plain TCP, no TLS | one host ↔ one guest |
| 443 TCP (configurable) | optional cloud relay (clients connect outbound to the server) | client ↔ server |

## Cloud relay (optional, desktop + Android)

The cloud relay connects endpoints that are not on the same LAN. It is off by
default and changes nothing while disabled.

1. On the Linux server, install the offline package and create an invite
   (details: `relay/README.md` and `relay/deploy/README.txt` in the server
   package):
   `audiodrop-server invite --dir /etc/audiodrop --room home --id my-phone --pub --sub`
2. Desktop: Settings → Cloud relay → turn **Cloud relay** on, open the Cloud
   page, paste the `AD1.…` invite code, press Import — compare the CA SHA-256
   fingerprint with the server administrator — then Connect.
   Android: 设置 → 云端中继 / Settings → Cloud relay → enable the master
   switch, open 云端 / 房间 (Cloud / Room), paste the invite, Import, Connect.
3. Room streams appear with their label and publisher; tick the streams to
   subscribe. Listen mode selects one stream, a mix of all subscribed streams,
   or server-side sources only (`tone` / `wav48` / `exec`). Cloud audio plays
   on the speaker; on Android an explicit send-cloud-audio-to-injection switch
   feeds it to the injection path when injection is attached.
4. Publishing: desktop ticks **发布本机采集到云端 / Publish local capture to
   the cloud** on 发送 / Send — it switches the capture codec to Opus (applies
   after 停止 → 启动), does not start capture by itself (use 启动 at the bottom
   of the sidebar) and reuses the source chosen on that page. Android offers
   关闭 / 手机麦克风 / 手机输出声 (Off / Phone microphone / Phone output;
   手机输出声 needs screen-capture consent) as the cloud publish source.
5. Turning the master switch off hides the cloud pages, disconnects, and
   removes the network callback and foreground service.

Troubleshooting: cannot connect → check the server port/firewall, the
host:port inside the invite, and that the device clock is roughly correct
(tokens expire); certificate errors mean the invite CA does not match the
server or the invite host is not in the certificate SANs (reissue with
`audiodrop-server reissue-cert --host ...` and hand out a fresh invite).

## Direct LAN (optional, no server)

Direct LAN pairs two endpoints directly over TCP (default port `42740`) on the
same local network: phone ↔ phone, PC ↔ PC or phone ↔ PC, over Wi-Fi, a hotspot,
USB tethering, an Ethernet cable (`169.254.x.x` link-local addresses are shown
by the desktop host) or `adb reverse`. No relay server and no account; it is
always available, and the PC-hosted LAN mode and cloud relay are unchanged.

1. On the host: desktop **直连 / Direct** page or Android **直连 / Direct** tab →
   choose the port (default `42740`) → **开始监听 / Start hosting**. The page
   shows the local IPv4 addresses, the port and a fresh 6-digit pairing code.
2. On the guest: enter any host address, the port and the 6-digit code →
   **连接 / Connect**. One guest at a time; a failed attempt is reported and
   retried manually (no automatic reconnect).
3. Either side may publish: desktop — tick **发布本机采集（给对端收听）/
   Publish local capture to the peer** at the bottom of 发送 / Send and start
   capture with 启动 / 停止 in the sidebar (the card switches the codec to Opus
   and notes that 停止 → 启动 is needed; turning publish on does not start
   capture by itself, and the publish source is the source chosen above on
   发送 / Send); Android — **关闭 / 手机麦克风 / 手机输出声** (Off / Phone
   microphone / Phone output) in the Publish card (the usual microphone /
   screen-capture permissions apply).
4. Received audio plays automatically on both sides; Android can additionally
   send it to the injection path with the injection switch (it needs injection
   attached and 麦克风 or 外放 + 注入 selected on 首页).
5. **Stop hosting / 断开 / Disconnect** ends the session; the host returns to
   listening after a guest leaves, the guest returns to idle.

Direct LAN is plaintext on the local network: the 6-digit pairing code only
gates joining and does not encrypt audio — use it on trusted networks only.
