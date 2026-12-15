# AudioDrop

[![GitHub release](https://img.shields.io/github/v/release/sheenling/AudioDrop?logo=github)](https://github.com/sheenling/AudioDrop/releases)
[![Licence](https://img.shields.io/github/license/sheenling/AudioDrop)](LICENSE)

AudioDrop streams audio both ways between a Windows PC and an Android phone over
the local network.

- **PC → phone** — listen to the PC on the phone (wireless headphones), or feed
  the PC's audio to other Android apps as a **virtual microphone**.
- **Phone → PC** — use the phone as a **wireless microphone**, or capture what
  the phone plays and send it back to the PC.

No cloud, no account, no driver. The Windows agent captures with WASAPI and
streams raw PCM over UDP; the Android app is Jetpack Compose. Virtual-mic
injection on Android 12+ works through wireless ADB, Shizuku or root — plain
playback needs none of them.

## Features

| | |
|---|---|
| Three receive modes | 外放 (speaker/headphones), 麦克风 (virtual mic for other apps), 外放 + 注入 (both) |
| Two send lanes | 本机麦克风 (real microphone) and 本机外放 (other apps' playback, Android 10+); either or both |
| Low latency | optional direct hardware buffer, adjustable jitter buffer, Wi-Fi high-performance lock |
| Injection without root | pair wireless ADB once, or use Shizuku / root; per-app target list and live diagnostics |
| Everyday controls | floating ball, Quick Settings tile, tray icon, 简体中文 / English |
| Portable state | `settings.ini` and `audiodrop.log` live next to the exe |

## Requirements

| | |
|---|---|
| Windows | 10 / 11, 64-bit. The installer is per-user (no admin). A machine without the VC++ 2015-2022 redistributable needs it installed. |
| Android | 7.0+ (API 24). 麦克风 injection: Android 12+. 本机外放 capture: Android 10+. |
| Network | PC and phone on the same LAN or Wi-Fi. Nothing is exposed to the internet. |

## Download

| File | For |
|---|---|
| `AudioDrop-x64.exe` | Windows 10/11 installer — choose the folder, shortcuts, optional launch |
| `AudioDrop-arm64.apk` | most phones (arm64-v8a) |
| `AudioDrop-arm32.apk` | older 32-bit phones (armeabi-v7a) |

All three are attached to [Releases](https://github.com/sheenling/AudioDrop/releases).

## Quick start

1. **PC** — run `AudioDrop-x64.exe` and allow the Windows Firewall prompt on
   private networks. The 状态 page shows the address to type on the phone.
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
  `%APPDATA%\AudioDrop\settings.ini` is migrated on first launch.
- Closing the window can minimise to the tray (设置 → 关闭窗口时最小化到托盘),
  so streaming continues in the background. Quit from the tray icon.
- 本机外放 uses the screen-capture consent dialog. Calls cannot be captured and
  apps may opt out; 设置 → 扫描应用的外放捕获支持 lists the apps whose audio
  cannot be captured.
- Android 14+ only allows starting microphone capture from the app itself, not
  from the floating ball.
- USB tethering works and is the most stable link; `adb reverse` forwards TCP
  only, so it carries the phone → PC direction and not PC → phone playback.

## Troubleshooting

- **Cannot connect** — same LAN? firewall allowed? type the address shown on the
  PC's 状态 page, port `42730`.
- **No sound in 外放** — check the 接收 switch, 外放音量 and the phone's media
  volume. Low-latency mode falls back automatically when the device refuses it.
- **注入 did not take effect** — Android 12+? target app re-opened? check the
  诊断 list; some ROMs do not honour audio-policy injection.
- **Stutter** — raise 预缓冲 on the 声音 page, keep the phone off power saving,
  and enable Wi-Fi 高性能锁 in 设置.

More: [docs/usage.md](docs/usage.md).

## How it works

Commands are little-endian `u32` words over TCP `42730`; playback PCM and its
4-byte UDP registration share `42730/UDP`; the uplink uses `42732/TCP` and
`42732/UDP` (registration). Registration datagrams are repeated until audio
flows, so one lost packet does not silence a lane. See
[docs/design.md](docs/design.md).

## Build from source

Desktop: Visual Studio 2022, vcpkg, CMake + Ninja. Android: SDK 35, JDK 17.
The exact commands, the NSIS installer step and the repository layout are in
[docs/build.md](docs/build.md). The repository ships source only — dependencies
come from vcpkg and Gradle.

## Documentation

- [docs/usage.md](docs/usage.md) — every page and control of both apps, injection pairing, troubleshooting
- [docs/design.md](docs/design.md) — transport, injection and ports
- [docs/build.md](docs/build.md) — build from source, repository layout

## Licence

Apache-2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).

AudioDrop is built on [audio-share](https://github.com/mkckr0/audio-share)
(Apache-2.0): the desktop capture/transport core and the Android app's UI,
networking and playback code. The injection design references
[VirtuMic](https://github.com/mc-playground/VirtuMic) and Shellom (MIT) without
copying code. NOTICE lists the runtime libraries too
(Shizuku, Kadb, Conscrypt).
