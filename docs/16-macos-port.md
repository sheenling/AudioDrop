# 16 · macOS 桌面端（Mac ↔ Android）

> 状态：**macOS 移植已在 Intel Mac 上编译、单测与协议 smoke 实测通过**（2026-12-20，macOS 15.8.1 x86_64，
> VMware 虚拟机）。产物：`dist/AudioDrop-macos-x64.dmg`（`AudioDrop.app` + Applications 快捷方式），
> ad-hoc 签名，最低 macOS 12.0，依赖库也按 12.0 构建。**macOS 12–15 均受支持（15.8.1 已实测），macOS 26+ 按向前兼容设计**
> （详见 2.4；本机只有 15.8.1，26+ 尚未实跑）。构建命令仍是 `desktop/build-macos.sh`（自动装依赖、
> 构建、跑单测、签名、打 DMG）。首次运行需手动允许麦克风 / 屏幕与系统音频录制 / 防火墙入站；
> 真机手机播放和 ScreenCaptureKit 系统声音还需按「实测结果与人工检查表」人工确认。
>
> 本机没有 Metal（VMware 虚拟显卡），因此 macOS 界面新增 **OpenGL 3.2 Core 回退**；有 Metal 的 Mac 仍走
> Metal。VM 里 TCC 权限弹窗无法自动点击，真实权限授予路径需人工点“允许”。
>
> Windows 侧回归（2026-12-19）：共享核心改造 + `main.cpp` 平台分支后，已用 `desktop/build.ps1` 全量重建
> `audiodrop.exe` 并通过 `pcm_v2_test`（`all passed`）；`desktop/vcpkg.json` 未改动，Windows 依赖清单不变。

## 1. 目标

- macOS 端与 Windows 端的桌面代理职责相同：**电脑声音 → 手机**（外放 / 注入）、**手机麦克风/手机输出 → 电脑**
  （上行两路），复用同一套协议（PCM v2 / Opus / v1 回退）与 `desktop/core` 里的传输、抖动缓冲、Opus、pcm_v2 framer。
- 对 Android APK **零改动**：手机端连的还是同一个 TCP/UDP 端口组（`port`、`port+1`、`port+2`），
  握手、`cmd_get_format_v2`、`cmd_uplink_start` 等完全一致。
- 版本：桌面 `0.2.0`，`Info.plist` 最低系统 **macOS 12.0**（Monterey），二进制 `LC_BUILD_VERSION minos 12.0`；`build-macos.sh` 按主机架构出包（Intel 为 `x64`，Apple Silicon 为 `arm64`）。本次在 Intel Mac 上只构建了 `x64` 包，`arm64` 包需在 Apple Silicon Mac 上执行同一脚本。最低系统 12.0 的可行性依据见 2.4。
- 支持范围：**macOS 12.0 及以上**（包括 macOS 15 Sequoia 与 macOS 26 Tahoe 及后续版本）。已在 macOS 15.8.1 实测；macOS 26+ 未在本机实跑，但代码与构建配置没有版本上限，兼容性分析见 2.4。

## 2. 平台实现对照

| 能力 | Windows（既有） | macOS（新增） |
|---|---|---|
| 系统声音采集 | WASAPI loopback（共享模式混音格式） | **ScreenCaptureKit** 音频流（macOS 13+）：`capturesAudio=YES`、`sampleRate=48000`、`channelCount=2`、`excludesCurrentProcessAudio=YES`，配 2×2 px / 1 fps 的视频配置把显示管线开销压到最低；只加 `SCStreamOutputTypeAudio` 输出 |
| 麦克风/声卡输入采集 | WASAPI capture | **AUHAL 输入单元**（`kAudioUnitSubType_HALOutput`，开 element 1、关 element 0），客户端格式 = 设备标称采样率 / 设备输入通道数 / interleaved float32 |
| 采集 → 发送格式 | `pcm_v2::framer` | 同一个 `pcm_v2::framer`（已去掉 `_WINDOWS` 依赖，改为 `pcm_v2::native_format`），转换/重采样/位深/Opus/漂移控制逻辑完全共享 |
| 手机 → 电脑 播放（上行两路） | WASAPI render + 环形缓冲 + soxr | **AUHAL 输出单元** + 200 ms 有界环形缓冲（满丢最旧）+ 仅在设备标称采样率 ≠ 48 kHz 时用 soxr 重采样（回调内零分配） |
| 设备枚举 | MMDevice（WASAPI） | CoreAudio HAL：`endpoint_id` 存设备 **UID**（跨重启稳定），名称取 `kAudioObjectPropertyName`；`"default"` 解析为系统默认输入/输出；默认设备排第一 |
| 网络 | asio（WinSock + iphlpapi） | 同一份 asio 代码；`get_address_list()` 的 `ifaddrs` 分支扩到 macOS；macOS 的 UDP 无需 `SIO_UDP_CONNRESET` |
| 界面 | ImGui + DX11 + Win32 | 同一份 `main.cpp` UI；`macos_shell.mm`（Cocoa 窗口）+ `imgui_impl_osx` + `imgui_impl_metal`（`CAMetalLayer`；vcpkg imgui 1.93.1 的 `osx-binding`+`metal-binding`）。没有 Metal 的 Mac/VM（`MTLCreateSystemDefaultDevice()` 返回 nil）自动回退到 `NSOpenGLView` + `imgui_impl_opengl3`（OpenGL 3.2 Core，必要时 Apple Software Renderer；vcpkg 增加 `opengl3-binding`） |
| 设置/日志位置 | 可执行文件旁（便携） | `~/Library/Application Support/AudioDrop/`（`settings.ini`、`audiodrop.log`） |
| 后台驻留 | 关闭到托盘 | 关闭窗口后驻留 Dock（设置里可关闭；关掉则关闭窗口即退出） |

### 2.1 权限（TCC）

| 用途 | 需要的权限 | 触发时机 / 提示 |
|---|---|---|
| 系统声音（发送源 = 电脑输出） | **屏幕录制 / 屏幕与系统音频录制** | 第一次开始采集时 `SCShareableContent` 触发系统弹窗；被拒绝时状态页显示红色错误（含中英文指引：系统设置 → 隐私与安全性 → 屏幕录制（或“屏幕与系统音频录制”）里允许 AudioDrop 并重启程序） |
| 麦克风（发送源 = 电脑输入） | **麦克风** | 开始采集前 `AVCaptureDevice requestAccessForMediaType`（未决定才弹窗），被拒绝时给出同样指引（系统设置 → 隐私与安全性 → 麦克风） |
| 局域网监听 | **入站连接**（应用防火墙） | macOS 首次监听端口时询问“是否允许 AudioDrop 接受传入连接”，选“允许” |

`Info.plist.in` 已包含 `NSMicrophoneUsageDescription`、`NSScreenCaptureUsageDescription`、`NSAudioCaptureUsageDescription`。

> ad-hoc 签名（`codesign --sign -`）的包重新编译后签名变化，macOS 可能把新构建当成新应用重新询问一次权限。
> 若压缩包是从网络/聊天工具下载的，macOS 15+ 需在「系统设置 → 隐私与安全性」点「仍要打开」（Open Anyway），或执行
> `xattr -dr com.apple.quarantine /Applications/AudioDrop.app` 再启动（右键→打开在 macOS 15 起不再绕过 Gatekeeper）。

### 2.2 关键设计点

- **无回声风险**：ScreenCaptureKit 用 `excludesCurrentProcessAudio=YES`，手机两路回来在本机播放的声音属于
  AudioDrop 自身进程，不会被系统声音采集再次采到。因此 macOS 上 `uplink_echo_risk()` 恒为 `false`，
  上行设备可以随便选（包括默认输出），不会把手机自己的声音回灌。Windows 上的“上行设备 = 采集设备”回声警告在 macOS 不适用。
- **系统声音 / 麦克风的原生格式**：系统声音固定 48 kHz / 2 ch / float32（SCK 请求值，回调里按 ASBD 再校验并兼容
  interleaved / non-interleaved 两种布局）；麦克风是设备标称采样率 / 设备输入通道数 / float32，由 framer 做通道映射
  （>2 通道取前两路）和重采样。framer 的 `native_format` 就是为这条路径抽出来的平台无关描述。
- **接入系统提示（`get_format_notice()`）**：与 Windows 同格式的“设备原生格式 … → 已转换为 48 kHz / …-bit / 立体声（PCM/Opus）”，
  发送页显示。
- **上行播放环形缓冲**：200 ms 容量，`write()` 拷贝入环，溢出丢最旧帧（有界延迟）；回调线程只在 `open()` 预分配的
  缓冲里做拷贝/转换/soxr，不做堆分配。设备只有 1 个输出通道时混成单声道写；>2 通道时写 0/1 通道、其余写 0。
- **生命周期**：`audio_manager::stop()` 置 `_stopped` 后 join 采集线程；采集线程每 50 ms 轮询 `_stopped` 与失败标志。
  SCK 会话在 `stop()` 里等待 `stopCaptureWithCompletionHandler`（2 s 超时）；停止回调块会强引用会话对象，
  即使超时返回，delegate/上下文也会活到系统真正回调完成，迟到的音频块不会访问已销毁的对象；AUHAL
  输入/输出都是 `AudioOutputUnitStop → Uninitialize → Dispose`。
- **macOS 12 上的降级**：`ScreenCaptureKit` 音频采集是 macOS 13.0+ 的 API（代码里 `@available(macOS 13.0, *)` 守卫）。
  系统声音模式在 12.x 上会直接报“系统声音采集需要 macOS 13 或更高版本；请改用麦克风”，麦克风模式、上行播放、界面在 12.0 正常工作。
- **界面缩放/窗口**：macOS 坐标是 AppKit point。共享 UI 原本按 Windows 100% DPI 的 15.5 px 正文设计，macOS 正文按
  HIG 习惯用 13 pt，因此 Mac 端 `g_scale = 0.9`（正文 ≈14 pt，小字 ≈11.7 pt），默认窗口内容 **1030×650 pt**
  （整窗 1030×678 pt）：在 13" MacBook 的 1280×800 逻辑屏上，菜单栏和 Dock 之外仍放得下；屏幕更小时按
  `NSScreen.visibleFrame` 自动收缩。最小内容 880×560 pt，内容超高时页面纵向滚动。窗口大小/位置用
  `setFrameUsingName` + `setFrameAutosaveName` 记忆（macOS 惯例），并关闭 AppKit 的通用状态恢复。
  Retina 清晰度仍由 ImGui 的 `DisplayFramebufferScale`（= `backingScaleFactor`）自动处理。
- **字体**：`macos_shell::resolve_ui_font()` 用 CoreText 按 PostScript 名（PingFangSC-Regular → HiraginoSansGB-W3 →
  STHeitiSC-Medium/Light）取真实字体文件，再退回常见系统字体路径；仍失败则用 ImGui 默认字体（中文会显示为方块，日志里会有记录外的表现）。

### 2.3 渲染回退与虚拟机实测

- 启动时先尝试 `MTLCreateSystemDefaultDevice()`；有 Metal 就创建 `CAMetalLayer` 并走 `imgui_impl_metal`。
- 返回 nil（VMware 虚拟显卡等）时创建 `NSOpenGLView`：先要硬件加速的 3.2 Core 像素格式，失败再用
  `kCGLRendererGenericFloatID` 软件渲染器；后端换成 `imgui_impl_opengl3`，`end_frame()` 用
  `glViewport` + `ImGui_ImplOpenGL3_RenderDrawData` + `flushBuffer`。
- 2026-12-20 在这台 VMware macOS 15.8.1 上实测：`MTLCreateSystemDefaultDevice()==nil`，OpenGL 软件渲染器可用；
  从 OpenGL 后缓冲抓帧确认状态页、中文、侧栏、按钮、IP 地址全部正常渲染。真实 Mac 的 Metal 路径已编译，
  但本机没有 Metal 设备，未实跑。

### 2.4 macOS 15 与 26+ 兼容性

**结论：同一个 x64 DMG 面向 macOS 12.0 及以上，覆盖 macOS 15 与 macOS 26+，无需为 15/26 另做版本分支。**
其中 macOS 15.8.1 已实测；macOS 26+ 未在本机（只有 15.8.1）实跑，以下是兼容性依据与注意事项。

- **部署目标低、只有下限**：`Info.plist` 的 `LSMinimumSystemVersion=12.0`、App 与 vcpkg 静态库都是
  `minos 12.0`；没有最高版本限制，Apple 的系统版本只增不减，12.0 目标二进制可在 15、26 及更新系统上运行。
- **只依赖系统框架**：`otool -L` 只有 `/System/Library/Frameworks/*`（Cocoa、Metal、QuartzCore、CoreAudio、
  AudioToolbox、AudioUnit、AVFoundation、ScreenCaptureKit、OpenGL、CoreText、CoreMedia、GameController、
  CoreFoundation），没有第三方动态库、没有 `/usr/local` 或 Homebrew 路径，不随系统升级失效。
- **运行时可用性守卫**：ScreenCaptureKit 仅用 `@available(macOS 13.0, *)` 包住，通配 `*` 对 macOS 26+ 恒为真；
  麦克风/AUHAL/上行 AUHAL 用的是十年未变的 CoreAudio API。ScreenCaptureKit 在 12.0–12.2 不存在，链接器已自动按
  weak framework 处理（`otool -L` 显示 `ScreenCaptureKit ... (weak)`），12.0 上缺少该框架也不会影响启动；
  系统声音采集在 12.x 上给出“需要 macOS 13”提示，麦克风/上行/界面正常。
- **渲染路径**：有 Metal 的真机（包括 macOS 15/26 的 Apple Silicon 与受支持 Intel Mac）走 Metal；没有 Metal 的
  虚拟机走 OpenGL 3.2 Core。`NSOpenGLView`/OpenGL 虽自 10.14 起标记弃用，但 macOS 26 仍随系统提供（未移除），
  所以 VMware 等无 Metal 环境在 26 上仍有回退路径。ImGui 1.93.1 的 `imgui_impl_osx` / `imgui_impl_metal` /
  `imgui_impl_opengl3` 均为当前版本。
- **权限文案/键**：`Info.plist.in` 已包含 `NSMicrophoneUsageDescription`、`NSAudioCaptureUsageDescription`、
  `NSScreenCaptureUsageDescription`；macOS 15 与 26 的「屏幕与系统音频录制」权限使用同一套 ScreenCaptureKit/TCC 流程。
- **在 macOS 26 上从源码重建**：`build-macos.sh` 不锁 Xcode/SDK 版本；在装好 Xcode 26 Command Line Tools 的 Mac 上
  直接执行即可，会按该 SDK 重新构建依赖（`MACOSX_DEPLOYMENT_TARGET=12.0`）。本次发布的 x64 包是用 SDK 15.5 构建的，
  在 26 上以兼容模式运行（Apple 对旧 SDK 链接的 App 自动提供兼容行为）。
- **签名/隔离**：包是 ad-hoc 签名、未公证。本机构建或局域网拷贝无 `com.apple.quarantine`，可直接打开；从 GitHub/浏览器
  下载的 DMG 会带隔离属性。macOS 15 起右键“打开”不再能绕过 Gatekeeper，需到「系统设置 → 隐私与安全性」点
  「仍要打开 / Open Anyway」，或执行 `xattr -dr com.apple.quarantine /Applications/AudioDrop.app`。
- **架构**：`AudioDrop-macos-x64.dmg` 是 Intel x86_64。Intel Mac 原生运行；Apple Silicon（M 系列，包括 macOS 26）
  运行 x64 版需安装 Rosetta 2，或按第 3 节在 arm64 Mac 上用同一脚本生成原生 `arm64` 包（本 Intel 机无法代出 arm64 包）。
- **尚未实跑的部分**：macOS 26 真机/虚拟机上的启动、渲染与权限弹窗未在本轮验证；按 4.2 人工检查表逐项确认即可，
  预期行为与 macOS 15 一致。

## 3. 构建（在 Mac 上）

前置：macOS 12+、Xcode Command Line Tools（`xcode-select --install`）、git、curl。

```bash
cd /path/to/AudioDrop/desktop
chmod +x build-macos.sh
./build-macos.sh
```

脚本流程：
1. 找 vcpkg：`$VCPKG_ROOT` → 仓库 `.toolchain/vcpkg` → `~/vcpkg` → 都没有就 `git clone --filter=blob:none` + bootstrap 到 `~/vcpkg`。
2. `MACOSX_DEPLOYMENT_TARGET=12.0 vcpkg install --triplet=<arm64-osx|x64-osx> --x-manifest-root=... --x-install-root=...`
   （macOS 专用 manifest `desktop/macos/vcpkg.json`：asio/spdlog/fmt/protobuf/opus/soxr + imgui `osx-binding`+`metal-binding`+`opengl3-binding`；
   `desktop/vcpkg.json` 保持原样，Windows 构建清单完全不受影响）。带 `MACOSX_DEPLOYMENT_TARGET=12.0` 是为了让静态库也按
   `minos 12.0` 编译（否则会跟随构建机系统版本，例如 15.0）。首次会从源码编译 protobuf/abseil/opus/soxr/imgui，约 8 分钟。
3. CMake 配置并编译 `AudioDrop.app` + `pcm_v2_test`（`CMAKE_OSX_DEPLOYMENT_TARGET=12.0`）。
4. 运行 `pcm_v2_test`（framer 用例全量跑）。
5. `codesign --force --deep --sign - --timestamp=none AudioDrop.app`（ad-hoc）。打包 DMG：暂存目录放 `AudioDrop.app` 和
   `Applications -> /Applications` 符号链接，`hdiutil create -format UDZO`，`hdiutil verify`，复制到
   `dist/AudioDrop-macos-<x64|arm64>.dmg` 并打印 SHA-256。

共享目录（VMware `vmhgfs`，不支持符号链接且 clang 直接读源码会报 `source file is not valid UTF-8`）：
脚本用 `ln -s` 探测，失败时把 `desktop/app`、`desktop/core`、`desktop/tests`、`desktop/macos`、`protos` 同步到本机
`$AUDIODROP_WORK_DIR`（默认 `~/audiodrop-build`，即 `src/`、`manifest/`、`vcpkg_installed/`、`build/`、`out/`），
touch 同步后的文件避免 Ninja 沿用旧的 patched 目标文件，产物造好后只把 DMG 复制回共享 `dist/`。
普通本地仓库仍用 `desktop/macos/vcpkg_installed` 和 `desktop/app/out/build/macos-<arch>`。
若 PATH 中同时有 cmake 和 ninja（脚本也会把 `~/macbuild-tools/bin` 加入 PATH），脚本会设
`VCPKG_FORCE_SYSTEM_BINARIES=1`，让 vcpkg 用本机工具而不去 GitHub 下载 cmake。

也可手动（共享目录上先同步到本地再配置）：
`cmake -S desktop/app -B build -G Ninja -DCMAKE_TOOLCHAIN_FILE=.../vcpkg.cmake -DVCPKG_TARGET_TRIPLET=x64-osx -DVCPKG_MANIFEST_DIR=.../manifest -DVCPKG_MANIFEST_MODE=ON -DVCPKG_INSTALLED_DIR=.../vcpkg_installed -DCMAKE_OSX_DEPLOYMENT_TARGET=12.0`。

## 4. 实测结果与人工检查表（Mac）

### 4.1 已实测（2026-12-20，Intel x86_64，macOS 15.8.1 VMware 虚拟机）

- **构建/依赖**：`./build-macos.sh` 全流程成功；`vcpkg_installed` 中静态库 `LC_BUILD_VERSION minos 12.0`；
  `AudioDrop` 仅链接系统框架；`pcm_v2_test: all passed`；DMG `hdiutil verify` 通过，内含 `AudioDrop.app` 与 `Applications` 链接。
- **启动/界面**：应用启动成功并监听端口；默认窗口内容 1030×650 pt（整窗 1030×678 pt），按 13 英寸 1280×800
  逻辑屏设计，运行时按 `NSScreen.visibleFrame` 收缩；本机 1598×1032 屏幕上实测窗口 1030×678 pt、位于可见区内。
  窗口大小与位置会被记住（恢复的超大/屏外/过小尺寸由 AppKit 约束回屏幕和最小 880×560 pt 内容）。本 VM 无 Metal，
  走 OpenGL 3.2 Core（Apple Software Renderer）回退，从后缓冲抓帧确认 5 个页面在默认尺寸和最小尺寸 880×560 pt
  下均正常渲染（中文、侧栏、按钮、卡片、本机 IP 地址、采集错误长文案与按钮不重叠；内容超高时纵向滚动）。
  真实 Mac 的 Metal 路径已编译，但本机无 Metal 设备，未实跑。
- **本轮复检修复**：`build-macos.sh` 在 bash 3.2 + `set -u` 且找不到 ninja 时空数组展开报 `unbound variable`
  （改为安全展开 `${GEN_ARGS[@]+"${GEN_ARGS[@]}"}`）；`main.cpp` 5 处 `TextWrapped(T(...))` 非字面量格式串的
  `-Wformat-security` 警告（改为 `TextWrapped("%s", T(...))`）；SCK 停止 2 s 超时后 delegate 可能提前释放
  （停止块现在强引用会话）；AUHAL 麦克风 `MaximumFramesPerSlice` 失败现在记录警告（不致命，回调会按需扩容）；
  macOS 的 `--page` 参数现在在 `load_config()` 之后解析，不会被 settings.ini 覆盖。重建后零编译警告。
- **网络/协议**：监听 TCP/UDP 42730、downlink TCP 42731、uplink TCP/UDP 42732；`tools/smoke_client_v2.py` 对
  `127.0.0.1` 和局域网 IP `192.168.229.130` 均返回 `OK`（2–3 秒收到 267–386 帧、1440 字节/帧，`malformed=0`、
  `seq_jumps=0`、`ts_bad=0`；采集数据来自下条的绕过 TCC 临时测试构建）。最终发布包在 TCC 仍为拒绝状态下：
  上述两个地址都能连上 TCP 42730 并收到预期的 `CMD_ERROR reason=3`（采集未就绪），进程不崩溃。
- **采集**：通过临时测试构建（绕过 TCC 检查，仅用于本地验证、未进入发布包）确认 AUHAL 麦克风设备能打开（44.1/48 kHz、
  2 ch）并持续产出 PCM v2 帧，协议 smoke 正是在有真实采集帧的情况下通过的。最终包保留正常 TCC 检查：首次启动服务会弹
  “麦克风”权限弹窗，未授权时 60 秒后状态页显示红色中英文指引；系统声音采集被拒绝时同样显示红色错误、进程不崩溃。
- **未在 VM 自动验证**：TCC 弹窗无法在无人值守环境点击“允许”，因此授权后的真实麦克风/系统声音、手机真机互连播放、
  上行播放和关闭后台驻留按 4.2 人工确认。出问题先看 `~/Library/Application Support/AudioDrop/audiodrop.log`。

### 4.2 人工检查表（真机）

1. **安装/启动**：打开 `dist/AudioDrop-macos-x64.dmg`，把 `AudioDrop.app` 拖入 Applications（没有管理员密码时可直接从
   DMG 或桌面运行）。若 DMG 来自网络下载而被 Gatekeeper 拦截（macOS 15+ 没有右键直接打开，需「系统设置 → 隐私与
   安全性 → 仍要打开」，或 `xattr -dr com.apple.quarantine /Applications/AudioDrop.app`）。窗口出现，中文正常，
   状态页/发送/链路/接收/设置可切换。Apple Silicon 机器请用原生 arm64 包；跑 x64 包需 Rosetta 2。
2. **麦克风源**：发送页选“电脑输入 · 麦克风”，启动服务 → 系统弹“允许访问麦克风”→ 点允许。手机连同一 Wi-Fi 填
   `Mac IP:42730`，手机“外放”应能听到 Mac 麦克风。日志应有 `microphone capture started`、`capture started`。
3. **系统声音（macOS 13+，15/26 同）**：发送页选“电脑输出 · 系统声音”，启动服务 → 允许“屏幕与系统音频录制”→ 必要时退出重开
   程序再启动服务。手机应能听到 Mac 正在播放的声音；日志应有 `screencapturekit audio format: 48000.0 Hz / 2 ch / 32 bit …`、
   `pcm_v2 framer: 48000 Hz / 2 ch …` 与 `capture started`。
4. **发送注入**：手机切“注入”，Mac 继续系统声音 → 手机微信/录音机应听到 Mac 声音（注入是手机端既有逻辑，Mac 端无改动）。
5. **上行（手机 → Mac）**：接收页给“麦克风/外放”两路选输出设备（先把系统音量调低），手机上开麦/放音，应分别从所选设备
   听到；两路可指向不同设备；音量/增益立刻生效。44.1 kHz 输出设备日志应有
   `render opened: device 44100 Hz / 2 ch, source 48000 Hz / 1 ch (resampling)`。
6. **防火墙**：首次监听端口弹“是否允许 AudioDrop 接受传入连接”时选“允许”。
7. **稳定性/退出**：拔插耳机或切换输出设备后系统声音采集可能中断（SCK `didStopWithError`），按“停止→启动”恢复；
   设置里“关闭窗口后继续在后台运行”开/关分别验证关闭窗口、Dock 点击重开、Cmd+Q 保存配置退出。

### 4.3 仍存在的风险

1. **Metal 路径**：本机无 Metal，真实 Mac 的 `CAMetalLayer` 路径只编译未实跑；若真机出现 Metal 渲染异常，可强制走
   OpenGL 回退排查（回退代码已实测）。
2. **ScreenCaptureKit 系统声音**：权限拒绝错误路径与 framer 配置已实测，SCK 真实音频回调尚未在真机点“允许”后验证；
   若日志出现 `unexpected system audio format …` 或 `screencapturekit …` 错误，按日志调整/反馈。
3. **CoreAudio 上行播放**：AUHAL 输出单元已编译，本轮未连手机实测；若 `AudioUnitSetProperty` 等返回非 0，错误文本含 OSStatus 码。
4. **权限缓存**：ad-hoc 签名包每次重编译签名变化，macOS 可能把新构建当新应用重新询问权限；拒绝后需到
   系统设置 → 隐私与安全性 → 麦克风 / 屏幕与系统音频录制里手动打开 AudioDrop 开关并重启程序。
5. **macOS 26+ 未实跑**：只在本机 macOS 15.8.1 验证过；26+ 的兼容性来自低部署目标、仅系统框架、运行时可用性守卫与
   OpenGL 仍随系统提供（见 2.4），没有针对 26 的已知阻断项，但首次在 26 上运行请按 4.2 逐项确认。
6. **Apple Silicon**：当前 `dist/AudioDrop-macos-x64.dmg` 是 Intel 包，M 系列 Mac 需 Rosetta 2 或自行构建 `arm64` 包；
   本轮未在 Apple Silicon 上构建/实测。

## 5. 改动文件清单

新增：
- `desktop/core/src/macos/audio_manager_impl.hpp` / `.mm` — 采集（SCK + AUHAL 输入）、设备枚举、默认设备；修复匿名
  `namespace` 与 Objective-C `@interface/@implementation` 混用的编译错误（SCK 类定义后关闭 namespace、麦克风段前重新打开）；
  SCK 停止回调强引用会话防超时后提前释放；麦克风 `MaximumFramesPerSlice` 失败记警告
- `desktop/core/src/macos/render_manager_impl.hpp` / `.mm` — 上行播放（AUHAL 输出 + 环形缓冲 + soxr）
- `desktop/app/src/macos_shell.h` / `.mm` — Cocoa 窗口（默认 1030×650 pt 内容、最小 880×560、按屏幕可见区钳制、窗口位置/大小记忆）、菜单、Metal 画布、无 Metal 时的 OpenGL 3.2 Core 回退视图（垂直同步间隔 1）、事件泵、字体/路径/打开链接等系统服务
- `desktop/app/Info.plist.in` — bundle 信息与权限用途说明
- `desktop/build-macos.sh` — Mac 一键构建脚本（部署目标 12.0、ad-hoc 签名、输出 `dist/AudioDrop-macos-<arch>.dmg`；共享目录自动同步到本机工作目录）
- `docs/16-macos-port.md` — 本文

修改（保持 Windows 路径不变）：
- `desktop/core/src/pcm_v2.hpp` / `.cpp` — 新增平台无关的 `pcm_v2::native_format` 与 `framer::configure(native_format…)`；
  `WAVEFORMATEX` 重载与 `<windows.h>`/`<mmreg.h>` 仍只在 `_WINDOWS` 下编译；framer 实现本身移出 `_WINDOWS`。
- `desktop/core/src/audio_manager.hpp`、`render_manager.cpp` — `__APPLE__` 下包含 macos 实现头。
- `desktop/core/src/network_manager.cpp` — `ifaddrs` 地址枚举与相关头文件扩到 `__APPLE__`。
- `desktop/app/src/main.cpp` — Win32/DX11/托盘/路径/字体/文案按平台分支；新增 macOS `main()`（共享 `draw_ui()`，
  Mac 端 `g_scale = 0.9`、窗口 1030×650 pt，`--page` 在 `load_config()` 之后解析）；5 处 `TextWrapped(T(...))` 改为
  `TextWrapped("%s", T(...))` 消除 `-Wformat-security` 警告。
- `desktop/app/CMakeLists.txt` — `APPLE` 分支：OBJCXX、`.mm` 源、`-fobjc-arc`、框架链接（含 OpenGL）、`GL_SILENCE_DEPRECATION`、`MACOSX_BUNDLE` 属性；`pcm_v2_test` 全平台。
- `desktop/tests/pcm_v2_test.cpp` — 改用 `native_format`，framer 测试不再只在 `_WINDOWS` 下编译。
- `desktop/macos/vcpkg.json` — macOS 依赖清单（asio/spdlog/fmt/protobuf/opus/soxr + imgui `osx-binding`+`metal-binding`+`opengl3-binding`）；
  `desktop/vcpkg.json`（Windows）**保持原样未动**，避免触发 Windows 侧依赖重装。
- `README.md` — 状态、产物表、构建任务行补充 macOS 说明（DMG 产物与实测状态）。
