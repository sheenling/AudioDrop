# Usage

## Windows agent

Run `audiodrop.exe` — the installer and the portable folder run the same app.
`settings.ini` and `audiodrop.log` are written **next to the exe**, so keep that
folder writable (the per-user installer under
`%LOCALAPPDATA%\Programs\AudioDrop` always is). The log is truncated at each
launch. A legacy `%APPDATA%\AudioDrop\settings.ini` is migrated on first launch;
uninstalling removes the program, `settings.ini` and `audiodrop.log`.

### Pages

| Page | What it does |
|---|---|
| 状态 / Status | start/stop/restart, run state, the listening address, the current source and the number of connected phones; a card shows the address to type on the phone with a copy button |
| 发送 / Send | pick the source — 电脑输出 · 系统声音 (WASAPI loopback of what the PC plays) or 电脑输入 · 麦克风 (a real recording device) — and the format: encoding, channels, sample rate |
| 链路 / Link | bind address (choose an adapter, `127.0.0.1` for local/adb reverse, or `0.0.0.0` for all) and port (default `42730`) |
| 接收 / Receive | which output device plays the phone's audio; the two uplink lanes (本机麦克风 / 本机外放) are independent and are started from the phone |
| 设置 / Settings | launch behaviour, log level, language, log folder, About |

Format details on 发送: encoding defaults to `16-bit`; it can also follow the
device or be fixed at `32-bit float`, `24-bit`, `32-bit` or `8-bit`. Channels
follow the device (mono/stereo), and the sample rate can follow the device or be
fixed at `44100`, `48000` or `96000 Hz`. **48000 Hz / stereo is the recommended
setting.** Loopback capture
must use the device mix format, so a mono request is usually merged to stereo.
Format changes apply after Stop → Start.

### Settings page

| Item | Meaning |
|---|---|
| 打开程序后自动开始 | start streaming as soon as the app launches. This does **not** create a Windows start-up entry; it only affects the current launch |
| 关闭窗口时最小化到托盘 | the X button parks the app in the tray and keeps streaming; turn it off if X should quit |
| 日志级别 | `trace`, `debug`, `info`, `warn`, `error` |
| 语言 | 简体中文 / English |
| 打开日志文件夹 | opens the folder that contains `audiodrop.log`; the full path is shown below the button |
| 关于 | version and the GitHub releases button |

With close-to-tray on, reopen or quit from the tray icon. The first run may
raise a Windows Firewall prompt — allow it on **private** networks.

### USB and adb reverse

USB tethering is the most stable link: enable it on the phone, the PC gets
another adapter, and the phone connects to that adapter's address.

`adb reverse` forwards **TCP only**. It therefore carries the phone → PC
(uplink) direction; it cannot carry PC → phone playback, which is UDP. On the
PC run an extra forward for the uplink:

```
adb reverse tcp:42732 tcp:42732
```

## Android app

Four tabs: **首页**, **注入**, **声音**, **设置**.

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
  - **本机麦克风** — stream the phone's real microphone.
  - **本机外放** — stream other apps' playback (Android 10+, screen-capture
    consent; calls cannot be captured and apps may opt out).
  - **两个都发** — both lanes at once.
- **状态** — per-lane state, queue delay, dropped KiB (raise 预缓冲 on 声音) and errors.

The two directions are independent: you can receive, send, both or neither.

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
| 当前音频信息 | read-only: the format the PC actually sends and the track the phone opened — sample rate, channels, encoding, track buffer, whether low-latency is active. Empty until playback starts |
| 麦克风（注入） | 降噪, 单声道, 自动音量 (AGC), 房间混响 — applied to what injected apps record |
| 外放 | the same four switches — applied to the speaker |
| 延迟与抗卡顿 | **缓冲区倍数** (1×–10× MinBufferSize; higher is safer, lower is faster) and **预缓冲** (0–150 ms in 10 ms steps; 0 = off, adds the same amount of latency) |
| 外放响度 | **响度增强器** (0–3000 mB in 100 mB steps; 0 = unchanged, 500–1500 mB is the useful range, louder clips) |
| 音量在哪调 / Where is volume | a pointer card: speaker volume and injection gain sit on 首页 next to the 接收 switch |

Buffer, prebuffer and loudness changes apply on the next connection, and the
loudness enhancer also disables low-latency (an effect needs the system mixer).
The four processing switches apply on the next audio packet. Volume and gain
are not here — they live on 首页, next to the 接收 switch, and 本机音频能力 is
on 设置.

### 设置 / Settings

| Group | Items |
|---|---|
| 播放与连接 | 断线自动重连, Wi-Fi 高性能锁 (keeps Wi-Fi low-latency, costs battery), 低延迟模式 (direct hardware buffer, falls back when unsupported; off = system mixer), 注入重采样 |
| 本机音频能力 | one row; opens a dialog with the phone's native rate, frames per buffer, burst, output channels, output device and low-latency support |
| 注入 | 打开无线调试页面, 清除已保存的配对密钥 (after a failed pairing or a new wireless-debugging session) |
| 后台运行 | 请求忽略电池优化 / 电池优化设置 — needed for long sessions on aggressive ROMs; the 悬浮球 row turns on the floating ball (overlay permission). Its panel has connect, inject, the three receive modes, volume/gain, the three send lanes and start/stop |
| 麦克风 | 用哪个麦克风发送 (跟随系统 / 手机内置 / 耳机麦克风), 发送声道数 (自动 / mono / stereo) — both in one dialog |
| 外放捕获支持 | lists the apps whose audio cannot be captured |
| 通知 | 通知设置 |
| 关于 | 许可证, GitHub 发布页 |

The **Quick Settings tile** toggles playback. The floating ball can start and
stop both directions from its panel; on Android 14+ microphone capture must be
started from the app itself, so the ball asks you to open AudioDrop for
本机麦克风.

## Troubleshooting

| Symptom | What to check |
|---|---|
| 连不上 / 连接超时 | same LAN; firewall allowed; the address on the PC's 状态 page; port `42730` |
| 电脑端还没有开始采集声音 | press 启动 on the PC's 状态 page |
| 需要屏幕录制授权 | allow the consent dialog, then turn 本机外放 on again |
| 麦克风正被其它应用占用 | close the other recorder (call app, voice assistant) |
| 外放捕获需要 Android 10 及以上 | 本机外放 is unavailable on Android 8/9; 本机麦克风 still works |
| Android 14+ 只允许从应用内启动麦克风采集 | open AudioDrop and start the lane there, not from the floating ball |
| 注入需要 Android 12 及以上 | injection is unavailable below Android 12 |
| 注入需要 48 kHz | enable 注入重采样 or set the PC to `48000 Hz` |
| 策略已注册，但系统没有给出注入通道 | the ROM refused the mix; diagnostics will keep showing the real mic |
| 未接管（诊断） | re-open the target app; if it stays on the real mic, the ROM does not honour audio-policy injection |
| 卡顿 / 断音 | raise 预缓冲 and/or 缓冲区倍数, enable Wi-Fi 高性能锁, leave battery optimisation alone |
| 只有 TCP（adb reverse）时没有电脑声音 | adb reverse cannot carry PC → phone playback; use Wi-Fi or USB tethering |

## Ports

| Port | Protocol | Direction |
|---|---|---|
| 42730 TCP | commands | phone → PC |
| 42730 UDP | playback PCM + 4-byte registration | PC → phone |
| 42732 TCP/UDP | uplink PCM + registration | phone → PC |
