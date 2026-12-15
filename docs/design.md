# How it works

## PC → phone (playback)

The Windows agent captures with WASAPI — the system mix via loopback for
电脑输出, or a real recording endpoint for 电脑输入. The format can follow the
device or be fixed: `44100`, `48000` or `96000 Hz`; 16/24/32-bit, 32-bit float or
8-bit; mono or stereo. Loopback must use the device mix format, so a mono request
is usually merged to stereo. `48000 Hz / stereo` is the recommended setting.

The captured PCM is sent as raw datagrams to `42730/UDP`. The phone decodes it to
its own output format and plays it — through the system mixer, or straight to a
hardware buffer when 低延迟模式 is on (the app falls back automatically if the
device refuses).

## Phone → PC (uplink)

Two independent lanes, both optional:

- **本机麦克风** — `AudioRecord` from the phone's microphone. The source can be
  the raw/unprocessed input or the voice-recognition preset (no AGC, no noise
  suppression); the input device (built-in, wired, USB, Bluetooth) and the
  channel count are selectable.
- **本机外放** — `AudioPlaybackCapture` through a `MediaProjection`, Android 10+.
  It captures other apps' media playback; calls cannot be captured and an app
  may opt out. The 设置 tab can scan which installed apps did.

The PC receives the uplink on `42732` and plays it on the output device chosen
on the 接收 page. Each lane costs 768 kbit/s mono or 1.5 Mbit/s stereo.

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
`48000 Hz`.

The 诊断 section reads the recorders the system actually created, so it can show
whether a target app landed on the injected device or is still on the real
microphone — the only reliable signal across ROMs.

## Transport

- Commands are a little-endian `u32` command word written as one TCP packet on
  `42730`. `heartbeat`, `play` and `pause` are the word alone; `uplink_start`
  adds `u16` channels + `u8` source, `uplink_stop` adds the `i32` stream id,
  and the `start_play` reply is the word plus its `i32` id. `get_format` has no
  payload and is answered with the word, a `u32` length and a protobuf format
  message.
- A UDP endpoint is registered by a **4-byte little-endian id**. Playback
  registration is re-sent every 200 ms until the first audio datagram arrives;
  the uplink re-registers every 2 s while sending. Losing one registration
  packet therefore does not silence a lane.
- Playback ids and uplink ids are separate spaces, and the UDP port a
  registration arrives on decides which map it belongs to (the uplink listens on
  `base + 2`).
- Audio datagrams carry raw PCM with no header. Buffers the capture engine flags
  as silent are dropped instead of being sent, so the phone writes true silence.

`adb reverse` forwards TCP only, so it can carry the uplink (`42732`) but not
PC → phone playback, which is UDP.

## Ports

| Port | Protocol | Direction |
|---|---|---|
| 42730 TCP | commands | phone → PC |
| 42730 UDP | playback PCM + 4-byte registration | PC → phone |
| 42732 TCP/UDP | uplink PCM + registration | phone → PC |
