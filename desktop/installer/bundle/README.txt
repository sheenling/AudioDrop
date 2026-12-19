AudioDrop 0.2.0 (x64)
=====================
Stream audio between your Windows PC and Android phone over the LAN —
PC sound on the phone (headphones or virtual microphone), or the phone
as the PC's wireless microphone.

Run audiodrop.exe. No service, no driver. Settings (settings.ini) and the log
(audiodrop.log) are written next to the exe — keep the folder writable; on first
run the app copies any old %APPDATA%\AudioDrop settings over automatically.
Uninstalling removes the program, settings.ini and audiodrop.log.

Requirements
- Windows 10 / 11, 64-bit
- Microsoft Visual C++ 2015-2022 Redistributable (x64). Most machines already
  have it; if launch fails with a missing VCRUNTIME140.dll, install it from
  https://aka.ms/vs/17/release/vc_redist.x64.exe
- Android app: https://github.com/sheenling/AudioDrop/releases

Licences: LICENSE.txt (Apache-2.0) and THIRD-PARTY-NOTICES.txt (Opus,
SoX Resampler LGPL-2.1, and other libraries).

--------------------------

AudioDrop 0.2.0 (x64)
=====================
在局域网内双向传输电脑与手机之间的声音——电脑的声音送到手机
（当耳机或虚拟麦克风），手机的声音也能回传给电脑当无线麦克风。

直接运行 audiodrop.exe，无需服务与驱动。设置（settings.ini）和日志
（audiodrop.log）写在 exe 同目录下——请保持该目录可写；从旧版升级时，
%APPDATA%\AudioDrop 里的旧设置会自动迁移过来。卸载会一并删除程序、
settings.ini 和 audiodrop.log。

系统要求
- Windows 10 / 11，64 位
- Microsoft Visual C++ 2015-2022 运行库（x64）。系统一般已自带；若启动时
  提示缺少 VCRUNTIME140.dll，请安装：
  https://aka.ms/vs/17/release/vc_redist.x64.exe
- 手机端应用：https://github.com/sheenling/AudioDrop/releases

许可证：LICENSE.txt（Apache-2.0）与 THIRD-PARTY-NOTICES.txt（Opus、
SoX Resampler LGPL-2.1 及其他第三方库）。
