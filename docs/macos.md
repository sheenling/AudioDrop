# macOS 桌面端（Mac ↔ Android）

AudioDrop 的 macOS 桌面端与 Windows 端职责相同：把 Mac 的声音发给 Android 手机
（外放或作为虚拟麦克风注入），并把手机麦克风 / 手机输出声的声音回传到 Mac。它复用
同一套界面、传输实现与线协议（局域网 42730–42732，默认 PCM v2 / Opus，兼容
PCM v1）；0.3.0 起同样提供可选的**云端中继（AudioDrop Relay）**与**直连
（Direct LAN）**。页面与控件说明见 [usage.md](usage.md)，协议细节见
[design.md](design.md)。

## 安装与系统要求

| 项目 | 要求 |
|---|---|
| 系统 | macOS 12.0（Monterey）及以上；系统声音采集需要 macOS 13+ |
| 发布包 | `AudioDrop-macos-x64.dmg`（Intel x86_64，GitHub 最新发布 0.3.0） |
| 源码版本 | 0.3.1（2026-12-31 已用当前源码构建 x64 DMG 并通过四项单测（macOS 15.8.4）；已打 `v0.3.1` 标签，尚未发布到 GitHub Releases） |
| Apple Silicon | 通过 Rosetta 2 运行 x64 包，或用 `desktop/build-macos.sh` 构建原生 `arm64` 包 |

1. 打开 DMG，把 `AudioDrop.app` 拖入 Applications，然后启动。
2. 首次运行按提示允许**麦克风**（麦克风源）、**屏幕与系统音频录制**（系统声音源，
   macOS 13+）以及**传入连接 / 本地网络**（开始监听端口时）。
3. 在 状态 页把显示的地址和端口 `42730` 填到手机的 主机 / 端口。

- 配置与日志：`settings.ini`、`audiodrop.log` 与单实例锁 `instance.lock` 位于
  `~/Library/Application Support/AudioDrop/`（签名后的 `.app` 包内不可写）。
- 单实例：再次启动只唤回已有窗口，不会产生第二个进程，也不会截断运行中的日志。
- 打包为 **ad-hoc 签名、未公证**。从网络下载的副本会带隔离属性，macOS 15 起
  「右键 → 打开」不再绕过 Gatekeeper：到 系统设置 → 隐私与安全性 点「仍要打开」，
  或执行 `xattr -dr com.apple.quarantine /Applications/AudioDrop.app`。
  ad-hoc 签名的包重新构建后签名会变化，系统可能把它当作新应用重新询问权限。

## 权限（TCC）

| 用途 | 权限 | 何时请求 |
|---|---|---|
| 发送源 = 电脑输出（系统声音） | 屏幕与系统音频录制（macOS 13+） | 第一次开始系统声音采集时由 ScreenCaptureKit 触发系统弹窗 |
| 发送源 = 电脑输入（麦克风） | 麦克风 | 开始采集前请求，未决定时弹窗 |
| 监听局域网端口 | 传入连接（防火墙）、本地网络 | 首次监听端口时询问是否允许 AudioDrop 接受传入连接；macOS 15+ 访问本地网络时另有系统提示 |

被拒绝后：到 系统设置 → 隐私与安全性 → 麦克风 / 屏幕与系统音频录制 勾选
AudioDrop，然后重启程序。`Info.plist` 已包含 `NSMicrophoneUsageDescription`、
`NSScreenCaptureUsageDescription`、`NSAudioCaptureUsageDescription` 与
`NSLocalNetworkUsageDescription` 四项用途说明。

在 macOS 12 上没有 ScreenCaptureKit 音频采集：系统声音模式会提示需要 macOS 13 或
更高版本，请改用麦克风源；麦克风、上行播放与界面不受影响。

## 界面与行为

- 页面与 Windows 端相同：侧栏从上到下为 状态 / 发送 / 接收 / 直连 / 云端 /
  设置。**直连 / Direct** 始终可见；在 设置 打开 **云端中继（AudioDrop Relay）**
  后出现 **云端 / Cloud** 页。旧的 链路 / Link 页已并入 状态 页（监听地址与端口
  在 状态 页里改）。侧栏底部是全局的 启动 / 停止 按钮（每页都有）与运行状态、
  版本号；云端与直连的发布开关在 **发送 / Send** 页底部。云端与直连的操作步骤见
  [usage.md](usage.md)。
- 菜单栏为标准的 App 与 Window 菜单（关闭 ⌘W、最小化 ⌘M、退出 ⌘Q），菜单标题
  跟随应用内的 简体中文 / English 设置；退出时停止服务并保存配置。
- 关闭窗口默认让程序留在 Dock 中继续串流，点 Dock 图标可重新显示窗口；在
  设置 → 关闭窗口后继续在后台运行 关闭后，关闭窗口即退出。Dock 相当于 Windows
  端的托盘图标（没有独立的菜单栏图标）。
- 窗口隐藏、最小化或被完全遮挡时暂停渲染，采集与串流继续。

## 平台实现

macOS 端只替换采集 / 播放后端与窗口外壳：传输、framer、抖动缓冲、Opus 与漂移
控制沿用 `desktop/core` 的共享代码（Windows 后端在 `src/win32/`，macOS 后端在
`src/macos/`，窗口外壳为 `desktop/app/src/macos_shell.mm`）。

| 部分 | macOS 实现 |
|---|---|
| 系统声音采集 | ScreenCaptureKit 音频流（48 kHz / 立体声 float32，`excludesCurrentProcessAudio=YES`）；仅 macOS 13+，用 `@available` 守卫，CMake 用 `find_library` 条件链接（macOS 12 SDK 下构建仅麦克风版本） |
| 麦克风采集 | AUHAL 输入单元（`kAudioUnitSubType_HALOutput`），按设备原生采样率 / 通道数 / float32 送入共享 framer 做声道映射与重采样 |
| 采集 → 发送 | 共享的 `pcm_v2::framer`（位深、Opus、自适应漂移控制）；实时回调不分配内存、不加锁 |
| 上行播放 | AUHAL 输出单元 + 200 ms 无锁环形缓冲（满时丢最旧）；设备采样率 ≠ 48 kHz 时用 soxr 重采样，欠载填零 |
| 设备枚举 | CoreAudio HAL：保存设备 UID（跨重启稳定），名称取 `kAudioObjectPropertyName`；保存的 UID 用 `kAudioHardwarePropertyTranslateUIDToDevice` 解析（限定符为 `CFStringRef`，直接返回 `AudioDeviceID`；未知 UID 返回 `kAudioObjectUnknown`），`default` 解析为系统默认输入/输出设备 |
| 网络 | 共享的 asio 传输层；地址枚举用 `ifaddrs`，过滤回环、点对点与 169.254 链路本地地址，默认地址按 RFC 1918 私网掩码选取 |
| 云端中继 / 直连 | 共享的 `relay_client` / `relay_mixer` / `relay_publish` / `direct_peer`；OpenSSL 经 vcpkg 静态链接 |
| 界面 | 共享的 ImGui 界面（`desktop/app/src/main.cpp`）+ Cocoa 窗口外壳：`imgui_impl_osx` 与 Metal（`CAMetalLayer`）；无 Metal 设备（如部分虚拟机）或 Metal 不可用时回退到 `NSOpenGLView`（OpenGL 3.2 Core）+ `imgui_impl_opengl3` |
| 图标 | `desktop/app/AppIcon.icns`（与 Windows `app.ico`、Android 启动图标同一标志），由 CMake 拷入 `Contents/Resources/`，`Info.plist` 用 `CFBundleIconFile=AppIcon` 引用 |

- ScreenCaptureKit 排除本进程音频，所以手机两路回传在 Mac 上播放的声音不会被系统
  声音采集再次采到，macOS 上不会出现 Windows 端的「上行设备与采集设备相同」回声警告。
- 输入（麦克风采集）与上行播放（接收页两路的输出设备）保存的都是 CoreAudio 设备
  UID；解析时把 UID 作为 `kAudioHardwarePropertyTranslateUIDToDevice` 的限定符传给
  系统对象，直接取回 `AudioDeviceID`（不是 `AudioValueTranslation`）。设备已移除时
  解析到 `kAudioObjectUnknown`，该路启动会报设备不可用；`default` / 空值始终解析为
  当前系统默认设备。
- `settings.ini` 在 macOS 上先写临时文件再原子 `rename`。

## 从源码构建

前置：macOS 12.0+、Xcode Command Line Tools（`xcode-select --install`）、git、curl。

```bash
cd <仓库根目录>
chmod +x desktop/build-macos.sh
./desktop/build-macos.sh
```

脚本流程：

1. 查找 vcpkg：`$VCPKG_ROOT` → 仓库 `.toolchain/vcpkg` → `~/vcpkg`，都没有则克隆并
   bootstrap 到 `~/vcpkg`。
2. 用 macOS 专用清单 `desktop/macos/vcpkg.json` 安装依赖（asio、spdlog、fmt、
   protobuf、opus、soxr、openssl，以及带 `osx-binding`、`metal-binding`、
   `opengl3-binding` 的 imgui），三元组为宿主架构（Intel `x64-osx`，Apple Silicon
   `arm64-osx`），`MACOSX_DEPLOYMENT_TARGET=12.0`；`desktop/vcpkg.json` 仍为 Windows
   专用。首次需从源码编译依赖，耗时较长。
3. 用 CMake + Ninja 构建 `AudioDrop.app` 以及 `pcm_v2_test`、`relay_frame_test`、
   `relay_loopback_test`、`direct_loopback_test`，并运行这四项测试；任何测试二进制
   缺失或测试失败都会中止，不会签名或打包。
4. `Contents/Resources/` 包含 `AppIcon.icns` 和 `desktop/macos/bundle/` 下的
   `LICENSE.txt`、`NOTICE.txt`、`THIRD-PARTY-NOTICES.txt`；脚本要求这三份
   licence / notice 与源文件逐字节一致，缺失或被改动则拒绝签名、打包。
5. 规范化 bundle 权限（目录 755、文件 644、`Contents/MacOS/*` 755）后
   `codesign --force --deep --sign -` 做 ad-hoc 签名；随后自检：`plutil -lint`
   校验 `Info.plist`，`LC_BUILD_VERSION minos` 必须为 12.0，`otool -L` 不得出现
   Homebrew 动态库路径。
6. 打包 `dist/AudioDrop-macos-<x64|arm64>.dmg`（内含 `AudioDrop.app` 与
   `Applications` 快捷方式），`hdiutil verify` 校验并输出 SHA-256。

产物：Intel Mac 上为 `dist/AudioDrop-macos-x64.dmg`，Apple Silicon 上为
`dist/AudioDrop-macos-arm64.dmg`。bundle id 为 `io.github.sheenling.AudioDrop`，
`LSMinimumSystemVersion=12.0`。

## 兼容性说明

- **部署目标**：macOS 12.0 及以上，系统声音采集需要 macOS 13.0+。二进制只依赖系统
  框架与 `/usr/lib` 下的系统库，没有第三方动态库和 Homebrew 依赖。
- **渲染回退**：有 Metal 的 Mac 走 Metal；`MTLCreateSystemDefaultDevice()` 返回
  `nil`（如部分虚拟机）或 layer / 命令队列不可用时自动回退到 OpenGL 3.2 Core。
  OpenGL 自 macOS 10.14 起已被弃用，新系统上建议使用带 Metal 的 Mac。
- **Apple Silicon**：发布的 DMG 是 Intel x64 构建，可通过 Rosetta 2 运行，或在
  arm64 Mac 上用同一脚本构建原生 `arm64` 包。
