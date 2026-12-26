# 16 · macOS 桌面端（Mac ↔ Android）

> 状态：**macOS 0.3.0 已在 Intel Mac 上重新构建、跑完四项单测并完成界面/启动/单实例/退出/打包实测**（2026-12-24，macOS 15.8.1 x86_64，
> VMware 虚拟机）。0.3.0 新增两项可选/附加传输：**AudioDrop Relay 云端中继**（`cloud_relay` 默认关）与始终可用的
> **Direct LAN / ADP/1 直连**（默认 TCP 42740）；既有 42730–42732 局域网协议与默认行为不变。macOS 端经 vcpkg 静态链接
> OpenSSL 3.5.10，新增「直连 / Direct」与「云端 / Cloud」页面及对应 `cloud_*` / `direct_*` 设置键。
> 产物：`dist/AudioDrop-macos-x64.dmg`（**5,745,701 字节**，SHA-256
> **`8af378d0bcaa8c767e46dd7b24153b7b9cf356e8ac9a59eefee84ed00beea9ca`**；含 `AudioDrop.app` 与 Applications 快捷方式，
> 内置 13,172,896 字节的 `Contents/MacOS/AudioDrop`、`Contents/Resources/AppIcon.icns` 与
> `LICENSE.txt` / `NOTICE.txt` / `THIRD-PARTY-NOTICES.txt`），ad-hoc 签名、未公证，
> 最低 macOS 12.0，依赖库同样按 12.0 构建。
> **部署目标为 macOS 12.0 及以上；运行时只在 macOS 15.8.1 上实测过**（macOS 12–14 与 26+ 未实跑，依据见 2.4）。
> 构建命令仍是 `desktop/build-macos.sh`（自动安装含 openssl 的 vcpkg 依赖、构建、跑 `pcm_v2_test` / `relay_frame_test` /
> `relay_loopback_test` / `direct_loopback_test`、规范化权限、签名、打包并做产物自检）。首次运行需手动允许麦克风 /
> 屏幕与系统音频录制 / 本地网络（防火墙入站）；本机测试环境没有管理员密码、无法点击 TCC 授权弹窗，因此授权后的真实
> 麦克风/系统声音采集、手机真机播放，以及云端/直连的真实对端互连需按「实测结果与人工检查表」在真机确认；本机验收以
> **“安装包能打开、主窗口与直连/云端页面显示正常、默认端口监听、单实例与退出正常”**为准。
>
> 本机没有 Metal（VMware 虚拟显卡），因此 macOS 界面使用 **OpenGL 3.2 Core 回退**；有 Metal 的 Mac 仍走
> Metal。VM 里 TCC 权限弹窗无法自动点击，真实权限授予路径需人工点“允许”。
> 0.2.1 的历史记录仍保留在第 4.2 节（其 DMG 2,945,627 字节、SHA-256
> `6b4400083412cde8911e827831a7aec14ce768db952d29cc72891d6528195723` 备份在 `tmp/prev-dist-0.2.1/AudioDrop-macos-x64.dmg`，
> 不再是 `dist/` 的当前文件）。2026-12-24 的这次重建只涉及 macOS 产物；随后的 2026-12-25 第四轮全检
> 只重建了两个 Android APK（真机问题修复），Windows 与 Go 服务端仍是 2026-12-23 的 0.3.0 产物，未再变动。
> **2026-12-26 再次只重新打包 macOS DMG**：把 Apache-2.0 `LICENSE.txt`、仓库 `NOTICE`（`NOTICE.txt`）和 macOS 专用
> `THIRD-PARTY-NOTICES.txt` 放进 `AudioDrop.app/Contents/Resources/` 并重签（可执行文件代码不变，仅签名槽位随资源变化），
> 其余 5 个发布文件仍逐字节不变；2026-12-24 的 4 文件旧 DMG（5,724,855 字节）备份在
> `tmp/prev-dist-0.3.0-macos-4files/AudioDrop-macos-x64.dmg`。
> 2026-12-21/22 的 0.2.1 审计修复（Apple 分支、图标、菜单、TCC、实时线程、生命周期与打包）全部保留在 0.3.0 中。

## 1. 目标

- macOS 端与 Windows 端的桌面代理职责相同：**电脑声音 → 手机**（外放 / 注入）、**手机麦克风/手机输出 → 电脑**
  （上行两路），复用同一套协议（PCM v2 / Opus / v1 回退）与 `desktop/core` 里的传输、抖动缓冲、Opus、pcm_v2 framer。
- 0.3.0 起桌面端还可通过**云端中继**（可选、TLS + 私有 CA，默认关）或 **Direct LAN（ADP/1，纯 TCP 配对）**与手机或另一台电脑互连；
  默认局域网 42730–42732 行为与手机端 LAN 协议完全未变。
- macOS 移植对 Android 端协议**零改动**：默认局域网仍连同一个 TCP/UDP 端口组（`port`、`port+1`、`port+2`），
  握手、`cmd_get_format_v2`、`cmd_uplink_start` 等完全一致；Android 端的 Cloud/Direct 是其 0.3.0 已有功能。
  2026-12-25 重建的 Android APK 只包含真机测试发现问题的修复，与 macOS 端口无关。
- 版本：桌面 `0.3.0`（与 Windows/Android 统一），`Info.plist` 最低系统 **macOS 12.0**（Monterey），二进制 `LC_BUILD_VERSION minos 12.0`；`build-macos.sh` 按主机架构出包（Intel 为 `x64`，Apple Silicon 为 `arm64`）。本次在 Intel Mac 上只构建了 `x64` 包，`arm64` 包需在 Apple Silicon Mac 上执行同一脚本。最低系统 12.0 的可行性依据见 2.4。
- 支持范围：**部署目标 macOS 12.0 及以上**（覆盖 macOS 12–15 与 26 及后续版本）；**本机只在 macOS 15.8.1 上实跑过**，macOS 12–14、26+ 未实跑，兼容性分析见 2.4。

## 2. 平台实现对照

| 能力 | Windows（既有） | macOS（新增） |
|---|---|---|
| 系统声音采集 | WASAPI loopback（共享模式混音格式） | **ScreenCaptureKit** 音频流（macOS 13+）：`capturesAudio=YES`、`sampleRate=48000`、`channelCount=2`、`excludesCurrentProcessAudio=YES`，配 2×2 px / 1 fps 的视频配置把显示管线开销压到最低；只加 `SCStreamOutputTypeAudio` 输出。CMake 用 `find_library` 条件链接，macOS 12 SDK 下仍可编出仅麦克风版本 |
| 麦克风/声卡输入采集 | WASAPI capture | **AUHAL 输入单元**（`kAudioUnitSubType_HALOutput`，开 element 1、关 element 0），客户端格式 = 设备标称采样率 / 设备输入通道数 / interleaved float32；实时回调零堆分配、不加锁、不写日志（缓冲区在 `start()` 预分配；溢出/OSStatus 以原子量记录，由采集线程 `poll()` 上报） |
| 采集 → 发送格式 | `pcm_v2::framer` | 同一个 `pcm_v2::framer`（已去掉 `_WINDOWS` 依赖，改为 `pcm_v2::native_format`），转换/重采样/位深/Opus/漂移控制逻辑完全共享；framer 内部 carry/float 缓冲在 `configure()` 预分配、soxr 在控制线程预创建，正常音频回调不分配内存 |
| 手机 → 电脑 播放（上行两路） | WASAPI render + 环形缓冲 + soxr | **AUHAL 输出单元** + 200 ms **无锁 SPSC 原子环形缓冲**（满丢最旧；原子槽 + 读写下标，回调内无互斥锁、无分配）+ 仅在设备标称采样率 ≠ 48 kHz 时用 soxr 重采样（`configure()` 预分配）；超过内部块大小的 slice 分块处理，欠载填零 |
| 设备枚举 | MMDevice（WASAPI） | CoreAudio HAL：`endpoint_id` 存设备 **UID**（跨重启稳定），名称取 `kAudioObjectPropertyName`；`"default"` 解析为系统默认输入/输出；默认设备排第一 |
| 网络 | asio（WinSock + iphlpapi） | 同一份 asio 代码；`get_address_list()` 的 `ifaddrs` 分支扩到 macOS：只取 `IFF_UP\|IFF_RUNNING` 的 IPv4 地址，排除回环、点对点（VPN/隧道）、169.254/16 链路本地与重复项；`select_default_address()` 用 `inet_pton` 校验并按正确的 RFC 1918 掩码选私网地址，跳过 169.254 与 0.0.0.0；macOS 的 UDP 无需 `SIO_UDP_CONNRESET` |
| 云端中继（0.3.0，可选） | 共享 relay 客户端/混音器 + Cloud 页（Windows） | 同一份共享 `relay_client` / `relay_mixer` / `relay_publish` 代码，OpenSSL 3.5.10 由 vcpkg `x64-osx` 静态链接（`find_package(OpenSSL REQUIRED)`）；Cloud 页仅在 `cloud_relay=1` 时显示，设置 → 云端中继默认关；`settings.ini` 键 `cloud_relay/cloud_host/cloud_port/cloud_ca/cloud_token/cloud_listen_mode/cloud_single_stream/cloud_publish` |
| Direct LAN（0.3.0） | 共享 `direct_peer` + Direct 页（Windows） | 同一份共享 `direct_peer`（asio 纯 TCP、无 TLS）与 `relay_mixer`（mix_all）；Direct 页始终可见（导航第 6 项）；默认端口 42740、6 位配对码、仅一个访客；`get_address_list(true)` 附带 169.254.x.x 链路本地地址；键 `direct_port/direct_host/direct_peer_port/direct_code/direct_publish` |
| 界面 | ImGui + DX11 + Win32 | 同一份 `main.cpp` UI；`macos_shell.mm`（Cocoa 窗口 + 自定义 layer-backed Metal 视图 + 本地化主菜单 + 错误弹窗）+ `imgui_impl_osx` + `imgui_impl_metal`（`CAMetalLayer`；vcpkg imgui 1.93.1 的 `osx-binding`+`metal-binding`）。没有 Metal 的 Mac/VM（`MTLCreateSystemDefaultDevice()` 返回 nil）或 layer/命令队列不可用时自动回退到 `NSOpenGLView` + `imgui_impl_opengl3`（OpenGL 3.2 Core，必要时 Apple Software Renderer；vcpkg 增加 `opengl3-binding`） |
| 设置/日志位置 | 可执行文件旁（便携） | `~/Library/Application Support/AudioDrop/`（`settings.ini`、`audiodrop.log`、`instance.lock`）；macOS 上 `settings.ini` 先写临时文件再原子 `rename`，写坏不会留下截断配置 |
| 后台驻留 | 关闭到托盘 | 关闭窗口后驻留 Dock（设置里可关闭；关掉则关闭窗口即退出）；窗口被隐藏/最小化/遮挡时暂停渲染、串流继续 |
| 应用图标 | exe 资源图标（`app.ico`，靛蓝 `#3E63DD` 圆角方块 + 三条白色波形竖条） | 同一标志的 `desktop/app/AppIcon.icns`（105,980 字节，10 个尺寸表示；824×824 圆角瓦片居中于 1024 透明画布并带轻微烘焙阴影，各尺寸直接矢量绘制），由 CMake 拷进 `Contents/Resources/`，`Info.plist` 的 `CFBundleIconFile=AppIcon` 引用 |

### 2.1 权限（TCC）

| 用途 | 需要的权限 | 触发时机 / 提示 |
|---|---|---|
| 系统声音（发送源 = 电脑输出） | **屏幕录制 / 屏幕与系统音频录制** | 第一次开始采集时 `SCShareableContent` 触发系统弹窗；被拒绝时状态页显示红色错误（含中英文指引：系统设置 → 隐私与安全性 → 屏幕录制（或“屏幕与系统音频录制”）里允许 AudioDrop 并重启程序） |
| 麦克风（发送源 = 电脑输入） | **麦克风** | 开始采集前 `AVCaptureDevice requestAccessForMediaType`（未决定才弹窗），被拒绝时给出同样指引（系统设置 → 隐私与安全性 → 麦克风） |
| 局域网监听 | **入站连接**（应用防火墙）+ 本地网络 | macOS 首次监听端口时询问“是否允许 AudioDrop 接受传入连接”，选“允许”；macOS 15+ 访问本地网络也会触发系统的本地网络隐私提示 |

`Info.plist.in` 已包含 `NSMicrophoneUsageDescription`、`NSScreenCaptureUsageDescription`、`NSAudioCaptureUsageDescription`
与 `NSLocalNetworkUsageDescription`（解释电脑作为监听端通过局域网与手机传输声音的用途）。

> 拒绝 TCC 时程序仍能正常打开、显示窗口和错误提示并持续监听端口（本机实测；日志出现 SCK TCC 拒绝与采集失败指引）。
> 授权后的采集路径需要人工在真机点“允许”，本机没有管理员密码、无法代测。
>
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
- **上行播放环形缓冲（本轮重写为无锁）**：200 ms 容量，`write()` 把 PCM 拷入环，溢出时通过读指针 CAS 丢弃最旧帧（有界延迟）；
  槽位是 `std::atomic<int16_t>`，CoreAudio 实时回调只做原子读写，不再拿 `std::mutex`，也不做堆分配。
  `buffered_ms()` 同样无锁读取。回调线程只在 `open()` 预分配的缓冲里做拷贝/转换/soxr（soxr 句柄在 `open()` 创建）；
  设备只有 1 个输出通道时混成单声道写；>2 通道时写 0/1 通道、其余写 0；`kAudioUnitProperty_MaximumFramesPerSlice`
  设置失败只记警告，回调会把超过内部块（4096 帧）的 slice 按 `mDataByteSize` 分块处理而不是截断；欠载不足的部分全部填零。
- **麦克风实时回调安全**：AUHAL 输入回调运行在实时线程上。`start()` 里按 `kMaxSliceFrames = 8192` 预分配
  `_buf`（`kMaxSliceFrames × channels`），并向单元请求 `kAudioUnitProperty_MaximumFramesPerSlice = 8192`（请求失败只记警告，
  不致命）；回调内**不扩容、不加锁、不写日志**（原实现在超大 slice 时会堆分配，后来曾在回调里打日志/拿锁）。
  超过预分配上限或收到非 0 OSStatus 时，回调只把原子标志/状态码记下来，由采集线程的 `poll()` 通过
  `_state->fail(...)` 上报一次给主循环，走正常的采集失败路径。
- **framer 实时路径**：`pcm_v2::framer::configure()` 在控制线程里预留 `_carry` / `_f32_in` / `_f32_out`（32768 输入帧，
  ~0.68 s @ 48 kHz），并在需要重采样/漂移控制时预先创建 soxr；`push()` 用读下标排空 `_carry`、每次 push 只在末尾压缩一次
  剩余尾巴，不再每帧 `vector::erase`；`_carry` 变长仍有上限保护。超大 push 超出预留时容器可安全增长而不是拒绝。
  去掉了未使用的 `push_streaming()`。自适应漂移与初始 drift 在 `configure()` 前就写入 framer，避免首帧用错重采样参数。
- **生命周期与可取消等待**：`audio_manager::stop()` 置 `_stopped` 后 join 采集线程；采集线程每 50 ms 轮询 `_stopped`、
  失败标志并调用 `session->poll()`。SCK 启动等待（30 s）和麦克风 TCC 等待（60 s）都按 50 ms 分片轮询取消标志，
  所以停止采集/退出程序不会卡满整段等待：取消后 `start()` 报“cancelled”，采集线程记 info 日志且不把它当成采集错误显示。
  SCK 启动时先在等待前 `__bridge_retained` 持有 `_cap`，流/队列生命周期用 `@synchronized(self)` 保护并检查 `stopping`
  标志；超时或取消时调用 `stop()` 清理，启动失败也走同一清理路径，迟到的完成回调不会访问已销毁对象。
  SCK 正常停止在 `stop()` 里等待 `stopCaptureWithCompletionHandler`（2 s 超时，停止回调块强引用会话对象）；
  AUHAL 输入/输出都是 `AudioOutputUnitStop → Uninitialize → Dispose`。
- **macOS 12 上的降级**：`ScreenCaptureKit` 音频采集是 macOS 13.0+ 的 API（代码里 `@available(macOS 13.0, *)` 守卫，
  头文件用 `__has_include`，CMake 用 `find_library` 条件链接）。系统声音模式在 12.x 上会直接报“系统声音采集需要 macOS 13
  或更高版本；请改用麦克风”，麦克风模式、上行播放、界面在 12.0 上按设计可正常工作（但 12.x 未在本机实跑）。
- **界面缩放/窗口（本轮按反馈放大字号）**：macOS 坐标是 AppKit point。共享 UI 原本按 Windows 100% DPI 的 15.5 px 正文设计；
  第一版 Mac 端口用 `g_scale = 0.85`（920×600 pt），第二轮缩到 `0.70` 后字号偏小，**最终定为 `g_scale = 0.84`**：
  正文 **13.02 pt**（15.5 × 0.84）、标题 **19.32 pt**（23 × 0.84），与 macOS HIG 的 13 pt 正文一致；普通文本全部用正文字体
  （移除了未使用的独立小字号字体）。默认窗口内容仍为 **720×480 pt**（整窗 720×508 pt），最小内容 **680×430 pt**
  （整窗 680×458 pt），在 1280×800 逻辑屏上留出充足余量；屏幕更小时按 `NSScreen.visibleFrame` 自动收缩。
  内容超高时页面纵向滚动。窗口大小/位置用 `setFrameUsingName` + `setFrameAutosaveName` 记忆（macOS 惯例），
  恢复的超大/屏外/过小尺寸会被 AppKit 约束回可见区和最小 680×430 pt 内容；关闭 AppKit 的通用状态恢复。
- **字体加载（本轮修复中文缺字）**：macOS 的 `.ttc` 字体集合有多个地区字形面——`PingFang.ttc` 的 face 0 是香港字形、
  face 3 才是简体中文；`STHeiti Medium.ttc` 的 face 0 是繁体、face 1 是简体。之前固定加载 face 0 会让“稳/远/迟”等字
  显示成 `?`。现在 `macos_shell.mm` 用 CoreText（`CTFontManagerCreateFontDescriptorsFromURL` 等）解析出**字体文件路径 +
  正确的 face index** 返回给 `main.cpp`（`platform_mac::UiFont`），候选字体带各自的简体 face 下标
  （PingFang、Hiragino Sans GB、STHeiti、Songti、Arial Unicode 等），逐个尝试直到成功；中文、英文与全角标点均正常。
  Retina 清晰度仍由 ImGui 的 `DisplayFramebufferScale`（= `backingScaleFactor`）自动处理。
- **小尺寸下的界面细节（本轮修复）**：文字对比度重新核对——正文/次要文字改用 `kMuted`（不再用仅作装饰的低对比 `kDim`），
  强调文字在浅色底上对比度 10.9:1，teal-11 按钮白字 5.0:1；恢复键盘导航焦点框（`NavHighlight`，之前被隐藏导致键盘焦点不可见）；
  `ScaleAllSizes` 会把 1 px 边框截断成 0，现显式恢复 `ChildBorderSize` / `FrameBorderSize` / `PopupBorderSize` 为 1 px；
  下拉框宽度按最长选项计算（`combo_width()`，并限制在可用宽度内）；发送页开始/停止按钮用屏幕坐标固定在卡片右边缘、
  并预留整行高度防止与换行文字重叠；侧栏标语在栏内换行；`adb reverse` 说明和端口行改用当前 `display_port()` 动态生成并换行；
  macOS 英文版把设备称作 “Mac” 而不是 “PC”（`AD_PC_LABEL`，中文仍是“电脑”）。
- **应用图标**：产品标志以 `tools/make_icon.py` 为准，Windows `desktop/app/app.ico` 与 Android 启动图标都是
  **靛蓝（`#3E63DD`）圆角方块 + 三条白色波形竖条**。`desktop/app/AppIcon.icns` 按同一标志重新生成（105,980 字节；
  `AppIcon.iconset/`、`AppIcon-1024.png` 只是生成中间物，不入库也不入包）：按 macOS 图标网格取 824×824 圆角瓦片居中于
  1024 透明画布、烘焙轻微阴影，16–1024 每个尺寸直接矢量绘制（小尺寸不糊），再经 `iconutil -c icns` 打包。
  `CMakeLists.txt` 把它加进 `MACOSX_BUNDLE_ICON_FILE "AppIcon"` 的 Resources，`Info.plist.in` 设 `CFBundleIconFile=AppIcon`。
  `iconutil -c iconset` 往返解出 10 个 PNG（16–512 的 @1x/@2x，含 512@2x = 1024×1024；`.icns` 内 1024×1024 的块是
  `ic10`，`ic12` 对应 64×64 的 32@2x 表示）；`NSWorkspace.icon(forFile:)` 渲染出的 32×32 PNG 与 iconset 的
  `icon_32x32.png` 逐字节一致。**Finder/IconServices 按 `.app` 目录的 mtime 缓存图标**：`build-macos.sh` 在打包前对暂存的
  `AudioDrop.app` 目录执行 `touch`，确保新旧 DMG 挂在同一 `/Volumes/AudioDrop` 路径时 Finder/Dock 立即刷新成新图标（本机已实测）。
- **主菜单（本轮改为中英双语）**：App 菜单（关于 AudioDrop、隐藏 AudioDrop ⌘H、隐藏其他 ⌥⌘H、全部显示、退出 AudioDrop ⌘Q）+
  Window 菜单（关闭 ⌘W、最小化 ⌘M、缩放、前置全部窗口）；英文设置下为 About AudioDrop / Hide AudioDrop / Hide Others /
  Show All / Quit AudioDrop 与 Window / Close / Minimize / Zoom / Bring All to Front。`build_main_menu()` 在
  `set_menu_language(english)` 时重建，设置页切换语言（并写入 `lang`）后菜单立即跟随。**故意不建 Edit 菜单**：文本编辑由 ImGui
  自己处理按键，AppKit 的 `paste:`/`copy:` 等 responder 动作没有实现，放上菜单只会让快捷键“哔”一声。
- **错误弹窗**：窗口或 ImGui 初始化失败时，`macos_shell` 用 `NSAlert`（`show_error_alert`）显示错误信息，而不是静默退出；
  启动失败（如无法创建 GL 上下文）会先激活应用再弹窗。
- **Metal 视图（layer-backed 自定义视图）**：`ADMainView` 设 `wantsLayer = YES` 并重写 `makeBackingLayer` 返回
  `[CAMetalLayer layer]`（Apple 文档的 custom Metal view 模式），不直接把 `view.layer` 赋成自建 layer——因为
  `ImGui_ImplOSX_Init()` 会加一个 `KeyEventResponder` 子视图，layer-hosting view 不支持子视图和 AppKit 的 layer 管理。
  若 layer 或命令队列创建失败，会回退到 OpenGL 路径而不是留下空窗口。layer 设不透明、sRGB 色彩空间、`contentsScale`、
  `displaySyncEnabled`、`allowsNextDrawableTimeout`；每帧用 `convertSizeToBacking:` 并四舍五入得到 drawable 尺寸，
  窗口换屏/改缩放时同步 `contentsScale`。窗口开 `acceptsMouseMovedEvents`，并强制 Aqua 外观（浅色 UI 在深色模式下不会配出
  深色标题栏/面板；不使用已弃用的 `NSRequiresAquaSystemAppearance`）。
- **遮挡/后台休眠**：`poll()` 依据 `NSWindowOcclusionStateVisible` 与窗口可见性上报 `window_hidden`；窗口关闭到后台、
  最小化、隐藏或被完全遮挡时主循环跳过 ImGui 帧并 `idle_wait(50)`，不空转 GPU，采集与串流照常进行。
- **退出与终止**：`main.cpp` 在 `platform_mac::init()` 之前注册 `set_termination_handler([] { if (server_running) server_stop();
  save_config(); })`。Cmd+Q / Dock“退出”/注销关机走 AppKit 的 `applicationShouldTerminate:`：在主线程同步执行该 handler
  （停服务 + 存配置），随即返回 `NSTerminateNow`，由 AppKit 结束进程。**不能返回 `NSTerminateLater` 再等主循环调用
  `finish_termination()`**：本地实测这会令 `-[NSApplication terminate:]` 停在一个嵌套 AppKit 循环里，手写主循环拿不回
  控制权，进程挂住。关闭窗口且“后台运行”关闭、SIGINT/SIGTERM/SIGHUP、以及主循环正常退出仍返回 `main()` 走完整清理
  （`server_stop()` + `save_config()` + `shutdown()` + `ImGui::DestroyContext()`）。信号处理用
  `volatile std::sig_atomic_t g_signal_quit` 置标志，清理期间再来第二个信号直接 `_exit(128 + sig)`。
  采集等待改成 50 ms 可取消分片后，退出时即使正卡在 TCC 弹窗/SCK 启动等待也不会拖住清理。
- **Dock 点击/重新打开**：`applicationShouldHandleReopen:hasVisibleWindows:` 在无可见窗口时把最小化的窗口
  `deminiaturize:` 并 `makeKeyAndOrderFront:`，然后激活应用（macOS 14+ 用 `[NSApp activate]`，更老系统回退
  `activateIgnoringOtherApps:`）。
- **单实例（flock + LaunchServices 交接，本轮加固）**：两个实例会抢同一组 TCP/UDP 端口，还会互相截断 `audiodrop.log`。
  现在 `run_app_mac()` 在打开日志和读取配置之前调用 `platform_mac::handoff_to_running_instance()`：对
  `<config_dir>/instance.lock`（0600）做 `flock(LOCK_EX | LOCK_NB)`；成功则把 PID 写进锁文件并在整个进程生命周期持有 fd
  （全局 `g_instance_lock_fd` 不关闭），返回继续启动。失败且 errno 为 `EWOULDBLOCK`/`EAGAIN` 时说明已有实例：读锁文件里的
  PID（若对方刚拿到锁还没写完 PID，每 20 ms 重试一次、最多 60 次 = 1.2 s），通过
  `activate_existing_pid(pid)` 对该 PID 的 `NSRunningApplication` 用**对方自己的** `bundleURL` 调
  `NSWorkspace openApplicationAtURL:configuration:completionHandler:`（`config.activates = YES`，信号量最多等 2 s；
  超时或取不到 URL 时退回 `[other activateWithOptions:NSApplicationActivateAllWindows]`），让 LaunchServices 给运行中的实例发
  reopen 请求——隐藏到后台的窗口会重新显示并置前——然后返回 0 退出。`flock` 让**同时启动两份**也不会互相看到对方后双双退出；
  `init()` 里不再重复扫描，锁文件无法创建时才退回旧的按 bundle id 扫描并交接。检查放在 `[NSApplication sharedApplication]`
  之前，所以第二个进程不会注册自己的 Dock 图标；因为没碰日志，运行实例的 `audiodrop.log` 不会被截断。
  实测（最终 DMG 干净二进制，第一份从挂载 DMG 运行）：直接起第二份二进制 0.24 s 内退出 0、stdout/stderr 为空、日志哈希不变、
  第一份继续存活监听；`open -n /Volumes/AudioDrop/AudioDrop.app` 启动第二份同样只剩一个进程、窗口仍在屏、日志哈希不变。

### 2.3 渲染回退与虚拟机实测

- 启动时先尝试 `MTLCreateSystemDefaultDevice()`；有 Metal 就创建 `ADMainView`（layer-backed，`makeBackingLayer` 返回
  `CAMetalLayer`，并确认 layer/命令队列可用）并走 `imgui_impl_metal`；不可用则回退到 OpenGL。
- 返回 nil（VMware 虚拟显卡等）时创建 `NSOpenGLView`（`ADGLView`）：先要硬件加速的 3.2 Core 像素格式，失败再用
  `kCGLRendererGenericFloatID` 软件渲染器；后端换成 `imgui_impl_opengl3`，`end_frame()` 用
  `glViewport` + `ImGui_ImplOpenGL3_RenderDrawData` + `flushBuffer`（垂直同步间隔 1）。
- 2026-12-21/22 在这台 VMware macOS 15.8.1 上实测：`MTLCreateSystemDefaultDevice()==nil`，OpenGL 软件渲染器可用；
  从 OpenGL 后缓冲抓帧确认中文、英文、五个页面、按钮、IP 地址、错误态在 0.84× 下的默认和最小窗口都正常渲染。
  0.3.0 复测扩充到 6/7 个页面（直连与云端页，见 4.1）；真实 Mac 的 Metal 路径（含 layer-backed 自定义视图）已编译、签名，
  但本机没有 Metal 设备，未实跑（见 4.4 风险 1）。

### 2.4 macOS 版本兼容性

**结论：这个 x64 DMG 的部署目标是 macOS 12.0 及以上，覆盖 macOS 12–15 与 26 及后续版本；但本机只在 macOS 15.8.1 上实跑过，
macOS 12–14、26/27 均未实跑。** 以下是兼容性依据与注意事项。

- **部署目标低、只有下限**：`Info.plist` 的 `LSMinimumSystemVersion=12.0`、App 与 vcpkg 静态库都是
  `minos 12.0`（打包脚本会检查 `LC_BUILD_VERSION minos`）；没有最高版本限制，Apple 的系统版本只增不减，12.0 目标的
  x86_64 二进制按设计可在 15、26 及更新系统上运行。
- **只依赖系统库**：`otool -L` 只有 `/System/Library/Frameworks/*`（Cocoa、Metal、QuartzCore、CoreAudio、
  AudioToolbox、AudioUnit、AVFoundation、ScreenCaptureKit、OpenGL、CoreText、CoreMedia、GameController、
  CoreFoundation、AppKit、CoreGraphics、Foundation）和 `/usr/lib` 下的 `libSystem`/`libc++`/`libobjc` 等系统库，
  没有第三方动态库、没有 `/usr/local` 或 Homebrew 路径（`build-macos.sh` 打包后会检查并拒绝 Homebrew 动态库依赖）。
- **运行时可用性守卫**：ScreenCaptureKit 仅用 `@available(macOS 13.0, *)` 包住，通配 `*` 对更高版本恒为真；
  麦克风/AUHAL/上行 AUHAL 用的是长期稳定的 CoreAudio API。ScreenCaptureKit 在 macOS 12.0–12.2 不存在，链接器已自动按
  weak framework 处理（`otool -L` 显示 `ScreenCaptureKit ... (weak)`），12.0 上缺少该框架也不会影响启动；
  CMake 在 SDK 里找不到 ScreenCaptureKit 时只链接其它框架并构建仅麦克风版本（macOS 12 SDK 可编译，但未在本机用 12 SDK 实测）。
  系统声音采集在 12.x 上给出“需要 macOS 13”提示，麦克风/上行/界面按设计可用。
- **渲染路径**：有 Metal 的真机（包括 macOS 15/26 的 Apple Silicon 与受支持 Intel Mac）走 Metal；没有 Metal 的虚拟机走
  OpenGL 3.2 Core。`NSOpenGLView`/OpenGL 自 macOS 10.14 起已标记弃用，在已验证的 macOS 15.8.1 上仍正常；macOS 26 是否
  仍保留可用、以及未来版本会不会移除，本机无法验证（Apple 只是弃用、目前仍随系统提供，但不再保证），因此 26+ 上应优先
  使用有 Metal 的真机。ImGui 1.93.1 的 `imgui_impl_osx` / `imgui_impl_metal` / `imgui_impl_opengl3` 均为当前版本。
- **权限文案/键**：`Info.plist.in` 已包含 `NSMicrophoneUsageDescription`、`NSAudioCaptureUsageDescription`、
  `NSScreenCaptureUsageDescription` 与 `NSLocalNetworkUsageDescription`；macOS 15 与 26 的「屏幕与系统音频录制」权限
  使用同一套 ScreenCaptureKit/TCC 流程，本地网络隐私提示读取 `NSLocalNetworkUsageDescription`。
- **在 macOS 26 上从源码重建**：`build-macos.sh` 不锁 Xcode/SDK 版本；在装好 Xcode 26 Command Line Tools 的 Mac 上
  直接执行即可，会按该 SDK 重新构建依赖（`MACOSX_DEPLOYMENT_TARGET=12.0`）。本次发布的 x64 包是用 SDK 15.5 构建的，
  在更高版本系统上以兼容模式运行（Apple 对旧 SDK 链接的 App 自动提供兼容行为）。
- **签名/隔离**：包是 ad-hoc 签名、未公证。本机构建或局域网拷贝无 `com.apple.quarantine`，可直接打开；从 GitHub/浏览器
  下载的 DMG 会带隔离属性。macOS 15 起右键“打开”不再能绕过 Gatekeeper，需到「系统设置 → 隐私与安全性」点
  「仍要打开 / Open Anyway」，或执行 `xattr -dr com.apple.quarantine /Applications/AudioDrop.app`。
- **架构与 Rosetta**：`AudioDrop-macos-x64.dmg` 是 Intel x86_64。Intel Mac 原生运行；Apple Silicon（M 系列）运行 x64 版
  需安装 Rosetta 2。Apple 已宣布 macOS 26 是最后支持 Intel Mac 的版本、Rosetta 2 支持到 macOS 27（之后仅保留少量用途），
  长期在 Apple Silicon 上使用建议按第 3 节在 arm64 Mac 上用同一脚本生成原生 `arm64` 包（本 Intel 机无法代出/实测 arm64 包）。
- **尚未实跑的部分**：macOS 12–14 与 26/27 上的启动、渲染与权限弹窗均未验证；首次在这些系统上运行请按 4.3 人工检查表确认。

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
   （macOS 专用 manifest `desktop/macos/vcpkg.json`：asio/spdlog/fmt/protobuf/opus/soxr/openssl + imgui `osx-binding`+`metal-binding`+`opengl3-binding`；
   `desktop/vcpkg.json` 保持原样，Windows 构建清单完全不受影响）。带 `MACOSX_DEPLOYMENT_TARGET=12.0` 是为了让静态库也按
   `minos 12.0` 编译（否则会跟随构建机系统版本，例如 15.0）。首次会从源码编译 protobuf/abseil/opus/soxr/openssl/imgui，耗时约 10+ 分钟
   （OpenSSL 3.5.10 编译较久；可先把 `openssl-openssl-openssl-3.5.10.tar.gz` 放到 `~/vcpkg/downloads/` 避免下载失败）。
3. CMake 配置并编译 `AudioDrop.app` + `pcm_v2_test` / `relay_frame_test` / `relay_loopback_test` / `direct_loopback_test`
   （`CMAKE_OSX_DEPLOYMENT_TARGET=12.0`；ScreenCaptureKit 用 `find_library` 条件链接，找不到时构建仅麦克风版本；OpenSSL 静态链接）。
   `APPLE` 分支把 `AppIcon.icns` 与 `desktop/macos/bundle/` 下的 `LICENSE.txt` / `NOTICE.txt` / `THIRD-PARTY-NOTICES.txt`
   一并列为 `MACOSX_PACKAGE_LOCATION "Resources"`，因此全部拷进 `AudioDrop.app/Contents/Resources/`（CMake 的
   `COPY_OSX_CONTENT` 步）；licence/notice 源文件由 `python3 tmp/build_macos_licenses.py` 生成并入库到 `desktop/macos/bundle/`。
4. 依次运行四项测试：`pcm_v2_test`、`relay_frame_test`、`relay_loopback_test`、`direct_loopback_test`。脚本先找 `$BUILD_DIR/<test>`
   （兼容多配置生成器的 `$BUILD_DIR/Release/<test>`），**任一测试二进制找不到就报错退出、拒绝打包未测试的代码**；测试失败也会中止。
   随后逐个检查 `Contents/Resources/{LICENSE.txt,NOTICE.txt,THIRD-PARTY-NOTICES.txt}` 存在、非空且与
   `desktop/macos/bundle/` 源文件逐字节一致，缺失或被改动的构建直接拒绝签名/打包。
5. 规范化 bundle 权限（目录 755、普通文件 644、`Contents/MacOS/*` 755）后再
   `codesign --force --deep --sign - --timestamp=none AudioDrop.app`（ad-hoc）——避免共享目录同步或 umask 带来的
   可执行位/权限差异进入签名包。随后做**产物自检**：`plutil -lint Contents/Info.plist`、
   `LC_BUILD_VERSION minos` 必须等于 `12.0`、`otool -L` 不得出现 Homebrew 动态库路径（`/opt/homebrew`、`/usr/local/opt`、`/usr/local/Cellar`）。
6. 打包 DMG：暂存目录放 `AudioDrop.app` 和 `Applications -> /Applications` 符号链接，对暂存 `AudioDrop.app` 目录 `touch`
   刷新 mtime（让 Finder/IconServices 重新读取新图标，见 2.2），`hdiutil create -format UDZO`，`hdiutil verify`，复制到
   `dist/AudioDrop-macos-<x64|arm64>.dmg` 并打印 SHA-256。

最终 0.3.0 bundle（2026-12-26）共 7 个文件：`Contents/Info.plist`（2,041 B）、`Contents/Resources/AppIcon.icns`
（105,980 B，SHA-256 `9ac522adca5248ed761041625112b7341842c2d149305a415bd59db9aa77e563`）、
`Contents/Resources/LICENSE.txt`（11,324 B，SHA-256 `50e6751797c50dedd75ef1b8a0d9e42f5f8472e9fbce91f34718e9f97b0c780a`，
与 Windows 安装包同一份 Apache-2.0 全文）、`Contents/Resources/NOTICE.txt`（2,940 B，SHA-256
`4dd89563c03a6781c1dea888f3a677f6df728e7aae77b3bb03ac2371d8a61b46`，与 `github-repo/NOTICE` 逐字节一致）、
`Contents/Resources/THIRD-PARTY-NOTICES.txt`（42,254 B，SHA-256
`8aaf32ccde928f15b92d13d7b6d512d8154526204afeedc8c112996d2b289f9d`，macOS 专用：Opus 1.6.1 BSD-3、SoXR 0.1.3
LGPL-2.1-or-later 全文与指向 `desktop/macos/vcpkg.json`/`desktop/build-macos.sh`/`AudioDrop.app` 的源码与重链接说明、
OpenSSL 3.5.10 Apache-2.0 全文及许可、asio/protobuf/spdlog/fmt/ImGui/abseil/utf8-range 列表，不含 Windows 的 WIL 或
`audiodrop.exe` 表述）、`Contents/MacOS/AudioDrop`（13,172,896 B）和 `Contents/_CodeSignature/CodeResources`（3,152 B）；
没有 Qt/第三方动态库、README、PNG 或 iconset 残留；OpenSSL 以静态库链入主二进制。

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

### 4.1 0.3.0 重建实测（2026-12-24 构建/实跑，2026-12-26 加 licence/notice 重打包，Intel x86_64，macOS 15.8.1 VMware 虚拟机）

- **构建**：`PATH="$HOME/macbuild-tools/bin:$PATH" VCPKG_ROOT="$HOME/vcpkg" VCPKG_FORCE_SYSTEM_BINARIES=1 ./desktop/build-macos.sh`
  两次全流程均 `EXIT=0`（共享目录自动同步到 `~/audiodrop-build/src`，在 `~/audiodrop-build/build` 构建，只把 DMG 复制回 `dist/`）。
  0.3.0 的共享代码首次在 clang/libc++ 下编译，只需修一处：`desktop/tests/relay_loopback_test.cpp` 的 POSIX 分支缺少
  `#include <fcntl.h>`（`fcntl`/`F_GETFL`/`F_SETFL`/`O_NONBLOCK`），已在非 Windows 分支补上；其余共享源码、CMake 与 vcpkg 清单一次通过。
  vcpkg 安装 `x64-osx` 依赖（含 OpenSSL 3.5.10，静态库全部按 `minos 12.0` 构建），首次编译 OpenSSL 耗时较长。
  2026-12-26 的第二次构建只新增三份 bundle licence/notice 资源（`desktop/macos/bundle/` → `Contents/Resources/`，由
  `python3 tmp/build_macos_licenses.py` 生成），重新跑完四项测试、自检、ad-hoc 重签与 DMG 打包（日志
  `~/audiodrop-build/licenses-build.log`）；代码与依赖未变。
- **单测（两次 `build-macos.sh` 内均实际运行）**：
  - `pcm_v2_test: all passed`
  - `relay_frame_test: all passed (411 checks)`
  - `relay_loopback_test: all passed (70 checks)`（含真实 127.0.0.1 TLS loopback 与 POSIX socket 分支）
  - `direct_loopback_test: all passed (889 checks)`（真实 127.0.0.1 host/guest socket、错误配对码 / 忙碌 / 心跳 / 超时 / 双向发布 / 取消，含 10 s AUTH_TIMEOUT 用例）
- **包 / 签名 / 元数据（2026-12-26 最终 DMG 与挂载后的 `AudioDrop.app`）**：
  - DMG `dist/AudioDrop-macos-x64.dmg`：**5,745,701 字节**，SHA-256
    `8af378d0bcaa8c767e46dd7b24153b7b9cf356e8ac9a59eefee84ed00beea9ca`；`hdiutil verify` 输出
    `checksum ... is VALID`；只读挂载包含 `AudioDrop.app` 与 `Applications -> /Applications`。
    2026-12-24 的 4 文件旧 DMG（5,724,855 字节，SHA-256 `bd2fec1d…1abb2`）已备份到
    `tmp/prev-dist-0.3.0-macos-4files/AudioDrop-macos-x64.dmg`。
  - bundle 共 **7 个文件**：`Contents/Info.plist`、`Contents/Resources/AppIcon.icns`、`Contents/Resources/LICENSE.txt`、
    `Contents/Resources/NOTICE.txt`、`Contents/Resources/THIRD-PARTY-NOTICES.txt`、`Contents/MacOS/AudioDrop`、
    `Contents/_CodeSignature/CodeResources`；目录 755 / 文件 644 / 可执行文件 755，无 xattr、无 `._*` / `.DS_Store` /
    iconset / PNG 残留；发布二进制中无测试钩子字符串（`AUDIODROP_TEST*`、`AUDIODROP_GL_SNAPSHOT` 均不存在）。
  - licence/notice 资源与源文件逐字节一致：`LICENSE.txt` 11,324 B（SHA-256
    `50e6751797c50dedd75ef1b8a0d9e42f5f8472e9fbce91f34718e9f97b0c780a`，与 `desktop/installer/bundle/LICENSE.txt` 相同）、
    `NOTICE.txt` 2,940 B（SHA-256 `4dd89563c03a6781c1dea888f3a677f6df728e7aae77b3bb03ac2371d8a61b46`，与
    `github-repo/NOTICE` 相同）、`THIRD-PARTY-NOTICES.txt` 42,254 B（SHA-256
    `8aaf32ccde928f15b92d13d7b6d512d8154526204afeedc8c112996d2b289f9d`，macOS 专用文本）；文件可读且权限 644。
  - `Info.plist`（`plutil -lint` OK）：`CFBundleShortVersionString=0.3.0`、`CFBundleVersion=0.3.0`、
    `CFBundleIdentifier=io.github.sheenling.AudioDrop`、`CFBundleIconFile=AppIcon`、`LSMinimumSystemVersion=12.0`、
    `NSHighResolutionCapable=true`，四项权限用途说明（麦克风 / 屏幕录制 / 系统音频录制 / 本地网络）齐全。
  - 可执行文件 `AudioDrop`：**13,172,896 字节**，SHA-256 `1aadaf42e250a025361f1746f6575524195a723d7307c8cf8a0be09e7efdeaf0`；
    `file` 为 `Mach-O 64-bit executable x86_64`；`LC_BUILD_VERSION minos 12.0`、`sdk 15.5`；`otool -L` 共 19 项，全部为
    `/System/Library/...` 或 `/usr/lib/...` 系统库，没有 `/usr/local`、`/opt/homebrew` 或第三方动态库；`strings` 含
    `OpenSSL 3.5.10 1 Dec 2026`。与 2026-12-24 构建相比仅 31 字节不同（偏移 13052795–13052826，位于 `LC_CODE_SIGNATURE`
    签名区；Mach-O UUID 同为 `965A65FA-615D-3C5B-A1C9-A185F00A0A22`，代码段逐字节相同）。
  - `codesign --verify --deep --strict --verbose=2`：`valid on disk` + `satisfies its Designated Requirement`；
    `codesign -dv`：`Identifier=io.github.sheenling.AudioDrop`、`Format=app bundle with Mach-O thin (x86_64)`、
    `Signature=adhoc`、`TeamIdentifier=not set`（ad-hoc、未公证；`spctl -a` 因未公证被拒属预期）；新 CDHash
    `695b0d60070ff519ff392179936c0e5ce2cee2b6`（旧 4 文件包 `293dfd4a498c0b620deef8993209031911c7815c`）。
  - 图标 `Contents/Resources/AppIcon.icns` 105,980 字节，SHA-256
    `9ac522adca5248ed761041625112b7341842c2d149305a415bd59db9aa77e563`，与 `desktop/app/AppIcon.icns` 一致；`sips` 识别为
    1024×1024 `icns`。
- **启动 / 默认监听（2026-12-24 的 4 文件 DMG 上实测；干净发布二进制、TCC 仍为拒绝状态。2026-12-26 重打包后的
  `AudioDrop` 可执行文件代码/ UUID 相同、仅签名区与 bundle 资源变化，单测、包内容、签名与静态自检已在新 DMG 上复检；
  界面/启动/单实例/退出未在新 DMG 上重跑）**：
  - 从挂载 DMG `open AudioDrop.app` 启动成功，stdout/stderr 为空、进程存活；删除 `NSWindow Frame AudioDropMainWindow` 后重开，
    主窗口为 **720×508 pt**（内容 720×480 pt，x=439, y=137，屏幕 1598×1043），退出时又把该帧记忆写回；记忆有最小尺寸帧时恢复为
    680×458 pt（内容 680×430 pt）。
  - `audiodrop.log` 记录 `tcp listen success on 0.0.0.0:42730`、`udp listen success on 0.0.0.0:42730`、`uplink ... 42732`、
    `downlink tcp listen success on 0.0.0.0:42731`、`server started`，随后因 TCC 拒绝记录
    `screencapturekit shareable content failed: 用户拒绝了应用程序、窗口、显示器捕捉的TCC` 与采集失败指引；`lsof` 实测监听
    **TCP `*:42730` / `*:42731` / `*:42732` 与 UDP `*:42730` / `*:42732`**。
  - `tools/smoke_client_v2.py 127.0.0.1 42730 2` 完成 TCP 握手并收到预期的 `PC CMD_ERROR reason=3`（采集未就绪），进程不崩溃。
  - 直接运行第二份二进制：正常退出 0、stdout/stderr 为空、`audiodrop.log` 哈希与 mtime 不变、第一份继续存活；
    `open -n AudioDrop.app` 后仍只有 1 个进程、日志哈希不变（flock 单实例 + LaunchServices 交接延续 0.2.1 行为）。
  - 发送 SIGTERM：进程正常退出、日志出现 `server stopped`、42730–42732 全部监听关闭、`settings.ini` 原子保存（529 字节，
    含 `cloud_*` / `direct_*` 全量默认键，无 `.tmp` 残留）。
- **0.3.0 新增页面与设置键（本地临时钩子构建，钩子不在发布包内）**：
  - `cloud_relay=0`（默认）时导航为 状态/发送/链路/接收/设置/直连（6 项，无云端）；`cloud_relay=1` 时出现第 7 项「云端 / Cloud」，
    状态页与设置页正常，导航 7 项在 720×480 与 680×430 下均完整显示。设置页新增「云端中继（AudioDrop Relay）」开关卡片
    （默认未勾选；下方说明开启后侧栏出现云端页，关闭时不创建中继客户端、不发起连接、不显示云端页，局域网功能保持不变）。
  - 本地测试构建（只在 `~/audiodrop-build`，临时加入 `AUDIODROP_GL_SNAPSHOT` / `AUDIODROP_TEST_FORCE_RENDER` / `AUDIODROP_TEST_SIZE`，
    **未进入共享源码或发布包**）用 OpenGL 后缓冲抓帧检查 0.84× 下的中文/英文：默认 720×480 与最小 680×430 的
    直连页（主机端口 42740 / 开始监听；访客主机地址 / 端口 / 6 位配对码 / 连接；连接状态与发布卡片在下方，页面可纵向滚动）、
    云端页（邀请码输入框、导入 / 连接、连接状态、房间音源与收听方式下拉框，纵向滚动）、状态页（7 项导航、地址卡片）与设置页。
    文字不重叠 / 不溢出、卡片与下拉框边框完整、中文无 `?` 缺字、最小窗口无横向裁切，滚动条可到达下方卡片（截图在
    `~/audiodrop-build/snaps030/`）。
  - 设置持久化：写入 `cloud_relay=1`、`cloud_host=relay.example.test`、`cloud_port=8443`、`cloud_ca=AAAA`、
    `cloud_token=ad1.aaaa.bbbb`、`cloud_listen_mode=1`、`cloud_single_stream=7`、`cloud_publish=1`、`direct_port=42741`、
    `direct_host=127.0.0.1`、`direct_peer_port=42742`、`direct_code=123456`、`direct_publish=1` 后启动再退出，13 个键全部原样保留；
    该次启动（未点按连接）日志只有退出时的 `relay: disconnected`，未写出 token。
  - **未实测**：没有管理员密码 / TCC 授权，真实麦克风或系统声音采集、真实手机连接与播放仍未跑；Cloud 页的「导入 / 连接」
    与真实 Go 中继服务器的 TLS 会话、Direct 页「开始监听 / 连接」与另一台设备（或本机 127.0.0.1 另一端）的真实界面互连未在本机点按验证；
    协议与客户端核心由 `relay_loopback_test` / `direct_loopback_test` 的真实 socket loopback 覆盖，macOS 上的真实端到端互连仍需按
    4.3 检查表人工确认。

### 4.2 0.2.1 历史实测记录（2026-12-22，Intel x86_64，macOS 15.8.1 VMware 虚拟机）

- **构建/依赖**：`./build-macos.sh` 全流程成功（EXIT=0，零编译警告）；`vcpkg_installed` 中静态库 `LC_BUILD_VERSION
  minos 12.0`；`AudioDrop` 只链接系统框架与 `/usr/lib` 系统库；`pcm_v2_test: all passed`（含本轮新增的 float32 立体声/
  单声道/6 声道、96k→48k、100 ms 大块 push、16-bit 大块 carry 用例）；`codesign --verify --deep --strict` 为
  `valid on disk` + `satisfies its Designated Requirement`；`plutil -lint` OK；`minos 12.0`、`sdk 15.5`、无 Homebrew
  动态库；DMG `hdiutil verify` 校验 VALID（SHA-256
  `6b4400083412cde8911e827831a7aec14ce768db952d29cc72891d6528195723`），大小 2,945,627 字节；内含 `AudioDrop.app` 与
  `Applications` 链接，挂载在 `/Volumes/AudioDrop` 正常。
- **产物/图标/签名/清理**：bundle 内 `Contents/Resources/AppIcon.icns`（105,980 字节；标志为靛蓝圆角方块 + 三条白色
  竖条，与 `desktop/app/app.ico` 同一标志）与 `desktop/app/AppIcon.icns` SHA-256 一致（`9ac522ad…77e563`）；
  `iconutil -c iconset` 往返解出 10 个 PNG；`plutil -lint` OK，`CFBundleShortVersionString=0.2.1`、
  `CFBundleIdentifier=io.github.sheenling.AudioDrop`、`CFBundleIconFile=AppIcon`、`LSMinimumSystemVersion=12.0`、
  `NSHighResolutionCapable=1`、四项权限用途说明均在；bundle 可执行文件 SHA-256 `65a12a28…280c`、大小 6,064,304 字节；
  bundle/DMG 无 xattr、无 `._*`/`.DS_Store`/PNG/iconset 残留；权限为目录 755、文件 644、可执行文件 755；
  二进制字符串里没有 `AUDIODROP_TEST*`、`AUDIODROP_GL_SNAPSHOT`、`[TEST]`、`[DBG]` 等测试钩子；`file` 为
  `Mach-O 64-bit executable x86_64`，`minos 12.0`。
- **启动/界面（最终 DMG 干净发布二进制，无测试钩子）**：从挂载的最终 DMG 直接运行二进制启动成功（stdout/stderr 为空），
  主窗口出现，屏幕实测 CG 窗口 720×508 pt（内容 720×480 pt）；`open /Volumes/AudioDrop/AudioDrop.app` 从 LaunchServices
  启动也成功，CGWindowList 显示同尺寸主窗口在屏（x=439, y=137）。写小尺寸记忆帧（100×100）会被约束到最小 680×458 pt
  （内容 680×430）；写屏外记忆帧（6000,6000）会被移回可见区（720×508）；删除记忆帧后按默认 720×508 打开。
  5 个页面 + 错误态在 0.84× 下的默认 720×480 和最小 680×430，用本地测试构建（临时钩子，未进入发布包）的 OpenGL
  后缓冲抓帧逐一检查（中文与英文，`~/audiodrop-build/snaps5/s84_*`、`en84_*`）：中文缺字修复、字号明显更易读、文字不溢出、
  不重叠、卡片/下拉框边框完整、开始/停止按钮贴右且不与文字重叠、侧栏标语换行、错误长文案换行正常，最小尺寸下页面纵向滚动
  可达全部控件。真实 Mac 的 Metal 路径（layer-backed 自定义视图）已编译，但本机无 Metal 设备，未实跑。
- **生命周期/单实例（最终 DMG 干净二进制）**：`auto_start=1` 且 TCC 为拒绝状态时日志出现
  `screencapturekit shareable content failed: 用户拒绝了应用程序、窗口、显示器捕捉的TCC` 与采集失败指引，进程保持存活；
  TCP 42730/42731/42732 与 UDP 42730/42732 均在监听。`tools/smoke_client_v2.py` 对 `127.0.0.1` 和局域网 IP
  `192.168.229.130` 都能连上 TCP 42730 并收到预期的 `CMD_ERROR reason=3`（采集未就绪），进程不崩溃。
  直接起第二份二进制：0.24 s 内以 0 退出、stdout/stderr 均为空、`audiodrop.log` 哈希不变，第一份继续存活；
  `open -n /Volumes/AudioDrop/AudioDrop.app` 同样只留一个进程、日志哈希不变。向运行中实例发 SIGTERM：进程正常退出、
  stdout/stderr 为空、日志有 `server stopped`、所有 TCP/UDP 监听关闭、`settings.ini` 被原子重写（mtime 更新、内容完整
  323 字节、无 `.tmp` 残留）、窗口帧已保存；随后 `open /Volumes/AudioDrop/AudioDrop.app` 重新启动后主窗口再次在屏。
- **生命周期（上一轮本地带临时钩子的测试构建，钩子未进入发布包，相关窗口/终止代码路径本轮仅做加固）**：
  `close_to_tray=1` 时 `performClose:` 只隐藏窗口（`visible=0`、进程继续），reopen 后 `visible=1`；
  `[NSApp hide:]` 隐藏应用后 reopen 恢复 `hidden=0`、`visible=1`、`active=1`、`key=1`；隐藏第一实例后用 LaunchServices
  重开，第一实例 `visible=1`、`active=1`；`close_to_tray=0` 关闭窗口退出 0，停服务、存配置、关闭监听；
  `[NSApp terminate:nil]` 进入 `applicationShouldTerminate:`，同步执行终止 handler，写出完整 `settings.ini`、退出 0、
  42730/42731 监听关闭，日志有 `server stopped`；SIGTERM/SIGINT 优雅退出 0。
- **网络/协议**：监听 TCP/UDP 42730、downlink TCP 42731、uplink TCP/UDP 42732（默认端口）。
  `tools/smoke_client_v2.py` 在 2026-12-20 曾用绕过 TCC 的临时测试构建实测：对 `127.0.0.1` 和局域网 IP `192.168.229.130`
  均返回 `OK`（2–3 秒收到 267–386 帧、1440 字节/帧，`malformed=0`、`seq_jumps=0`、`ts_bad=0`）。本轮最终发布包在 TCC
  拒绝状态下复测：两个地址都能完成 TCP 握手并收到预期的 `CMD_ERROR reason=3`（采集未就绪）。本轮还修复了
  `get_address_list()` 在 macOS 上收集无效/链路本地/隧道地址的问题和 `select_default_address()` 的掩码错误，以及 v1 PCM
  帧发送时的多余拷贝/负载偏移问题（v1 PCM 现在直接从 `frame_copy` 的 14 字节头之后发送，只有 Opus 帧才单独复制
  PCM 负载）。
- **采集**：上一轮通过临时测试构建（绕过 TCC 检查，仅用于本地验证、未进入发布包）确认 AUHAL 麦克风设备能打开
  （44.1/48 kHz、2 ch）并持续产出 PCM v2 帧，协议 smoke 正是在有真实采集帧的情况下通过的。最终包保留正常 TCC 检查：
  首次启动服务会弹“麦克风”权限弹窗，未授权时状态页显示红色中英文指引；系统声音采集被拒绝时同样显示红色错误、进程不崩溃。
  本轮无法实测授权后的采集：测试机没有管理员密码，无法在系统设置里授予 TCC 权限，也没有真机手机；按用户确认，
  当前以“应用能打开、界面正常、无崩溃”为验收标准。
- **本轮（2026-12-22）全面检查修复**：
  1. 字号按反馈放大：`g_scale` 0.70→0.84（正文 13.02 pt、标题 19.32 pt，默认/最小窗口不变）；移除未使用的
     `g_font_small`；字体按 CoreText 解析的 TTC face 下标加载（修复“稳/远/迟”等简体字形显示为 `?`），增加候选字体；
     次要文字改用 `kMuted`、强调色对比度 10.9:1、teal-11 按钮白字 5.0:1；恢复可见的键盘导航焦点框；恢复 1 px 卡片/输入框/
     按钮/下拉框边框；下拉框宽度按最长选项（`combo_width`）；开始/停止按钮贴卡片右缘并预留整行高度防重叠；侧栏标语换行；
     `adb reverse` 文案/端口行使用当前 `display_port()` 并换行；macOS 英文文案用 “Mac” 而非 “PC”。
  2. `settings.ini` 在 macOS 上改为临时文件写完 `flush` 后原子 `rename`，失败清理 `.tmp`，不再有写一半丢失全部设置的窗口。
  3. 主菜单中英双语并随设置页语言切换即时重建（`set_menu_language`）；窗口/ImGui 初始化失败用 `NSAlert` 明确报错。
  4. 单实例改用 `<config_dir>/instance.lock` 上的 `flock`（进程生命周期持有），PID 写入锁文件，竞争时 20 ms 轮询，
     解决同时启动两份可能都退出的竞态；`activate_existing_pid()` 统一 LaunchServices 交接与 `activateWithOptions` 回退。
  5. 采集等待可取消：SCK 启动 30 s、麦克风 TCC 60 s 改成 50 ms 分片轮询 `_stopped`；`stop()`/退出不再被等待卡住；
     SCK `start()` 等待前先持有 `_cap`，流/队列操作 `@synchronized(self)` + `stopping` 标志，超时/取消/启动失败都调用
     `stop()` 清理；正常取消记 info 日志、不显示为采集错误；framer 的自适应漂移与初始 drift 在 `configure()` 前写入。
  6. 麦克风实时回调去掉日志和锁：只记录原子溢出标志/OSStatus，由采集线程 `poll()` 上报；`pcm_v2::framer` 在
     `configure()` 预分配 carry/float 缓冲（32768 帧）并预创建 soxr，`push()` 用读下标排空 carry、每次只压缩一次尾巴，
     去掉未用的 `push_streaming()`；`pcm_v2_test` 增加对应的 float32/声道/重采样/大块测试并全部通过。
  7. 上行播放实时回调去掉互斥锁：200 ms 环形缓冲改为原子槽 SPSC 无锁队列（写端 CAS 丢最旧、读端无锁、`buffered_ms`
     无锁）；`MaximumFramesPerSlice` 失败记警告，超过内部块（4096 帧）的 slice 按 `mDataByteSize` 分块，欠载填零。
  8. 网络地址：Unix `get_address_list()` 只保留 `IFF_UP|IFF_RUNNING` 的 IPv4，跳过回环/点对点/169.254 与重复地址；
     `select_default_address()` 校验 `inet_pton`、使用正确 RFC 1918 掩码并跳过 169.254/0.0.0.0；v1 PCM 帧不再单独复制
     PCM 负载，直接从 `frame_copy` 头部偏移发送（`send_udp_chunks_to_peer(..., offset, length)`）。
  9. CMake 用 `find_library` 条件链接 ScreenCaptureKit，兼容 macOS 12 SDK（仅麦克风构建）。
  10. `build-macos.sh`：找不到 `pcm_v2_test` 时拒绝打包；打包后自检 `plutil -lint`、`minos == 12.0`、无 Homebrew 动态库。
- **前两轮审计修复（保留）**：
  1. 应用图标缺失/空白：补齐 `AppIcon.icns` 并接进 CMake 与 `Info.plist`，按反馈把误用的水滴图标换成与 Windows/Android
     相同的三条波形竖条标志，并在打包时 `touch` `.app` 目录刷新 Finder/IconServices 缓存。
  2. Cmd+Q 退出挂死：放弃 `NSTerminateLater` + 嵌套循环等待，改为 `applicationShouldTerminate:` 内同步执行终止 handler
     后返回 `NSTerminateNow`，同时保留窗口关闭退出与信号路径回 `main()` 全量清理。
  3. 第二实例启动把运行实例日志截断、且无法唤回隐藏窗口：改为在打开日志前经 LaunchServices 交接（本轮进一步加 flock）。
  4. 麦克风 AUHAL 实时回调在 slice 超预期时对 `std::vector` 扩容：改为预分配 + 请求 `MaximumFramesPerSlice`，超限走失败路径。
  5. 打包脚本在签名前规范化 bundle 权限；`Info.plist.in` 补 `NSLocalNetworkUsageDescription`；主菜单只保留 App 与 Window
     菜单；Metal 视图改为 `makeBackingLayer` 的 layer-backed 自定义视图；强制 Aqua 外观；窗口不可见/被遮挡时暂停渲染。
  6. 界面偏大与图标用错（第二轮反馈）：`g_scale` 0.85→0.70、默认窗口 920×600→720×480 pt、最小 820×520→680×430 pt；
     `AppIcon.icns` 重新生成；`build-macos.sh` 打包前 `touch` 暂存 `AudioDrop.app` 刷新图标缓存。
  7. `build-macos.sh` 在 bash 3.2 + `set -u` 下空数组展开报 `unbound variable`（安全展开）；`main.cpp` 5 处
     `TextWrapped(T(...))` 改为 `TextWrapped("%s", T(...))` 消除 `-Wformat-security`；SCK 停止 2 s 超时后 delegate 提前释放
     （停止块强引用会话）；AUHAL 麦克风 `MaximumFramesPerSlice` 失败记录警告（不致命）；macOS 的 `--page` 参数在
     `load_config()` 之后解析。
- **未在 VM 自动验证**：TCC 弹窗无法在无人值守环境点击“允许”（本机也没有管理员密码），因此授权后的真实麦克风/系统声音、
  手机真机互连播放、上行播放和关闭后台驻留按 4.3 人工确认。出问题先看 `~/Library/Application Support/AudioDrop/audiodrop.log`。

### 4.3 人工检查表（真机）

1. **安装/启动**：打开 `dist/AudioDrop-macos-x64.dmg`，把 `AudioDrop.app` 拖入 Applications（没有管理员密码时可直接从
   DMG 或桌面运行）。若 DMG 来自网络下载而被 Gatekeeper 拦截（macOS 15+ 没有右键直接打开，需「系统设置 → 隐私与
   安全性 → 仍要打开」，或 `xattr -dr com.apple.quarantine /Applications/AudioDrop.app`）。窗口出现（默认内容
   720×480 pt，可缩到 680×430 pt，正文约 13 pt），Dock/Finder 显示 AudioDrop 图标（靛蓝圆角方块 + 三条白色竖条），
   中文/英文正常、无 `?` 缺字，状态页/发送/链路/接收/设置/直连（开启云端中继后另有云端页）可切换，菜单栏有 AudioDrop 与 Window 菜单（⌘Q 退出、⌘W 关窗、
   ⌘M 最小化；界面语言切到 English 后菜单同步变英文）。Apple Silicon 机器建议用原生 arm64 包；跑 x64 包需 Rosetta 2。
2. **麦克风源**：发送页选“电脑输入 · 麦克风”，启动服务 → 系统弹“允许访问麦克风”→ 点允许。手机连同一 Wi-Fi 填
   `Mac IP:42730`，手机“外放”应能听到 Mac 麦克风。日志应有 `microphone capture started`、`capture started`。
3. **系统声音（macOS 13+）**：发送页选“电脑输出 · 系统声音”，启动服务 → 允许“屏幕与系统音频录制”→ 必要时退出重开
   程序再启动服务。手机应能听到 Mac 正在播放的声音；日志应有 `screencapturekit audio format: 48000.0 Hz / 2 ch / 32 bit …`、
   `pcm_v2 framer: 48000 Hz / 2 ch …` 与 `capture started`。
4. **发送注入**：手机切“注入”，Mac 继续系统声音 → 手机微信/录音机应听到 Mac 声音（注入是手机端既有逻辑，Mac 端无改动）。
5. **上行（手机 → Mac）**：接收页给“麦克风/外放”两路选输出设备（先把系统音量调低），手机上开麦/放音，应分别从所选设备
   听到；两路可指向不同设备；音量/增益立刻生效。44.1 kHz 输出设备日志应有
   `render opened: device 44100 Hz / 2 ch, source 48000 Hz / 1 ch (resampling)`。
6. **防火墙/本地网络**：首次监听端口弹“是否允许 AudioDrop 接受传入连接”时选“允许”；macOS 15+ 如弹出本地网络访问提示
   也应允许（说明文字来自 `NSLocalNetworkUsageDescription`）。
7. **稳定性/退出**：拔插耳机或切换输出设备后系统声音采集可能中断（SCK `didStopWithError`），按“停止→启动”恢复；
   设置里“关闭窗口后继续在后台运行”开/关分别验证：关闭窗口后串流继续、再点 Dock 图标窗口恢复；关闭后台运行后关窗即退出；
   关窗驻留后再启动一次 AudioDrop（或双击 DMG/Applications 里的 App）应只唤回已有窗口而不产生第二份实例；采集等待中途
   点停止/退出应立即响应而不是卡住；Cmd+Q 退出后应保存配置并正常结束、无残留进程，日志有 `server stopped`。
8. **Direct LAN（0.3.0）**：两台设备（Mac ↔ Android 或两台 Mac）同一 Wi-Fi / 热点 / 网线；一侧在「直连」页填本机端口
   （默认 42740）点「开始监听」，另一侧填对端 IP、端口和 6 位配对码点「连接」；连接后先在状态/直连页开启「发布」，
   另一端应听到本机麦克风/系统声音，再反向验证；配对码错误、对端已有一个访客、心跳超时应显示对应中文错误而不是卡死；
   本机无真实对端实测，协议层由 `direct_loopback_test` 覆盖。
9. **Cloud 中继（0.3.0，可选）**：按 `relay/deploy/README.txt` 起好 `audiodrop-server`（TLS + 私有 CA）后，在设置页
   打开「云端中继（AudioDrop Relay）」，重启/重开窗口确认侧栏出现「云端」页；把服务器给的邀请码粘进输入框点「导入」
   （或手填主机/端口/CA/令牌）再点「连接」，日志应出现连接成功且不打印 token；手机用同一邀请码连接后验证双向发布与
   单路/多路混音；关闭云端中继开关后云端页消失、默认局域网 42730–42732 仍正常。本机未对真实 Go 中继做 TLS 点按互测，
   客户端 TLS/配对由 `relay_loopback_test` 覆盖。

### 4.4 仍存在的风险

1. **Metal 路径**：本机无 Metal，真实 Mac 的 `ADMainView` + `CAMetalLayer`（layer-backed）路径只编译未实跑；若真机出现
   Metal 渲染异常，可临时强制走 OpenGL 回退排查（回退代码已实测）。Metal 初始化失败已能在启动时回退/弹错。
2. **ScreenCaptureKit 系统声音**：权限拒绝错误路径、取消路径与 framer 配置已实测，SCK 真实音频回调尚未在真机点“允许”后
   验证；若日志出现 `unexpected system audio format …` 或 `screencapturekit …` 错误，按日志调整/反馈。
3. **CoreAudio 上行播放**：AUHAL 输出单元已编译，本轮把环形缓冲重写为无锁 SPSC 且未连手机实测；若
   `AudioUnitSetProperty` 等返回非 0，错误文本含 OSStatus 码；真机首测建议先调低音量并检查是否有爆音/断音。
4. **权限缓存与未授予的 TCC**：本机没有管理员密码，未实测授权后的采集；ad-hoc 签名包每次重编译签名变化，macOS 可能把
   新构建当新应用重新询问权限；拒绝后需到系统设置 → 隐私与安全性 → 麦克风 / 屏幕与系统音频录制里手动打开 AudioDrop
   开关并重启程序。
5. **macOS 12–14、26/27 未实跑**：只在本机 macOS 15.8.1 验证过；更低版本依赖低部署目标、仅系统库与运行时可用性守卫，
   更高版本依赖旧 SDK 兼容模式与系统仍提供 OpenGL/Metal（OpenGL 已弃用，未来可能移除；有 Metal 的真机走 Metal）。
   首次在这些系统上运行请按 4.3 逐项确认。
6. **Apple Silicon 与 Rosetta**：当前 `dist/AudioDrop-macos-x64.dmg` 是 Intel 包，M 系列 Mac 需 Rosetta 2 或自行构建
   `arm64` 包；Apple 已宣布 macOS 26 是最后支持 Intel Mac 的版本、Rosetta 2 支持到 macOS 27，长期使用建议在 arm64 Mac 上
   用同一脚本构建原生包。本轮未在 Apple Silicon 上构建/实测。
7. **0.3.0 Cloud / Direct 页未做真实界面端到端互连**：本机 TCC 受限且无管理员密码，本次只验证了页面/弹窗渲染与滚动、
   13 个 `cloud_*` / `direct_*` 键的读写与默认行为、`cloud_relay=1` 启动不泄露 token、默认局域网 42730–42732 监听不变；
   未点按 Cloud 页「导入 / 连接」对接真实 Go 中继 TLS 服务，也未点按 Direct 页「开始监听 / 连接」对接第二台设备。
   协议/帧/混音/客户端核心由 `relay_frame_test`（411 项）、`relay_loopback_test`（70 项，真实 127.0.0.1 TLS）与
   `direct_loopback_test`（889 项，真实 127.0.0.1 TCP）覆盖；cloud/direct 的真实对端互连需按 4.3 检查表补测。
8. **OpenSSL 静态链接体积**：0.3.0 把 OpenSSL 3.5.10 静态链入，`AudioDrop` 二进制从 0.2.1 的 6,064,304 字节增至
   13,172,896 字节，DMG 从 2,945,627 增至 5,745,701 字节（其中 2026-12-26 加入三份 licence/notice 资源使 DMG 比
   2026-12-24 的 5,724,855 字节增加 20,846 字节）；未做裁剪/upx，`otool -L` 仍只依赖系统库（19 项）。
   arm64 构建需在同一 vcpkg 环境下重新编译 openssl（未在 Apple Silicon 实测）。

## 5. 改动文件清单

新增：
- `desktop/core/src/macos/audio_manager_impl.hpp` / `.mm` — 采集（SCK + AUHAL 输入）、设备枚举、默认设备；修复匿名
  `namespace` 与 Objective-C `@interface/@implementation` 混用的编译错误；SCK 停止回调强引用会话防超时后提前释放；
  麦克风 `MaximumFramesPerSlice` 失败记警告；麦克风实时回调缓冲区在 `start()` 预分配（`kMaxSliceFrames = 8192`）、
  请求 `MaximumFramesPerSlice`、回调内不再堆分配/加锁/写日志，超限或 OSStatus 错误以原子量记录、由 `poll()` 上报；
  `start(err, cancel)` + `poll()` 虚接口，SCK 启动与麦克风 TCC 等待按 50 ms 分片可取消；SCK 流/队列
  `@synchronized(self)` + `stopping` 标志，启动前先持有 `_cap`，超时/取消/启动失败清理；framer 漂移状态在
  `configure()` 前写入。
- `desktop/core/src/macos/render_manager_impl.hpp` / `.mm` — 上行播放（AUHAL 输出 + 无锁 SPSC 原子环形缓冲 + soxr）；
  实时回调不拿锁、不分配，`MaximumFramesPerSlice` 失败仅警告，超大 slice 分块处理，欠载填零。
- `desktop/app/src/macos_shell.h` / `.mm` — Cocoa 窗口（默认 720×480 pt 内容、最小 680×430、按屏幕可见区钳制、窗口位置/
  大小记忆）、中英双语 App/Window 主菜单（`set_menu_language` 跟随应用语言重建）、layer-backed Metal 视图
  （`makeBackingLayer` → `CAMetalLayer`，layer/队列不可用时回退）、无 Metal 时的 OpenGL 3.2 Core 回退视图（垂直同步间隔 1）、
  遮挡休眠、Aqua 外观、`set_termination_handler()` + 同步终止处理、信号优雅退出、reopen 唤回隐藏/最小化窗口、
  `flock` 单实例锁（`instance.lock` + PID，进程生命周期持有）与 LaunchServices 单实例交接（`handoff_to_running_instance()`）、
  `show_error_alert()` 错误弹窗、CoreText 字体路径 + TTC face 下标解析（`resolve_ui_font()`）、事件泵、路径/打开链接等系统服务。
- `desktop/app/AppIcon.icns` — 应用图标（105,980 字节，10 个尺寸表示，含 `ic10` 1024×1024 与 `ic12` 64×64；靛蓝圆角方块 +
  三条白色波形竖条，与 Windows/Android 标志一致）
- `desktop/app/Info.plist.in` — bundle 信息、图标键、最低系统 12.0 与权限用途说明（麦克风 / 屏幕与系统音频录制 /
  系统音频采集 / 本地网络）
- `desktop/macos/bundle/LICENSE.txt`（11,324 B，Apache-2.0，同 Windows bundle）、`NOTICE.txt`（2,940 B，仓库 `NOTICE`）、
  `THIRD-PARTY-NOTICES.txt`（42,254 B，macOS 专用：Opus BSD-3、SoXR LGPL-2.1 全文 + macOS 重链接说明、OpenSSL 3.5.10
  Apache-2.0 全文、其余静态库列表）——由 `tmp/build_macos_licenses.py` 从 vcpkg `x64-osx/share/*/copyright`、`tmp/lgpl-2.1.txt`、
  `github-repo/NOTICE` 与 Windows `LICENSE.txt` 生成；2026-12-26 起由 CMake 拷入 `Contents/Resources/` 并随 DMG 发布
- `desktop/build-macos.sh` — Mac 一键构建脚本（部署目标 12.0、测试二进制缺失即拒绝打包、打包前校验三份 licence/notice
  资源与 `desktop/macos/bundle/` 逐字节一致、签名前规范化 bundle 权限、ad-hoc 签名、打包后自检 `plutil`/`minos`/无 Homebrew
  动态库、打包前 `touch` 暂存 `AudioDrop.app` 刷新图标缓存、输出 `dist/AudioDrop-macos-<arch>.dmg`；共享目录自动同步到本机工作目录）
- `docs/16-macos-port.md` — 本文

修改（保持 Windows 路径不变）：
- `desktop/core/src/pcm_v2.hpp` / `.cpp` — 新增平台无关的 `pcm_v2::native_format` 与 `framer::configure(native_format…)`；
  `WAVEFORMATEX` 重载与 `<windows.h>`/`<mmreg.h>` 仍只在 `_WINDOWS` 下编译；framer 实现移出 `_WINDOWS`；本轮在
  `configure()` 预分配 `_carry` / `_f32_in` / `_f32_out`（32768 帧）并预创建 soxr，`push()` 改为读下标排空 + 末尾单次压缩，
  去掉未使用的 `push_streaming()`。
- `desktop/core/src/audio_manager.hpp`、`render_manager.cpp` — `__APPLE__` 下包含 macos 实现头。
- `desktop/core/src/network_manager.cpp` / `.hpp` — `ifaddrs` 地址枚举与相关头文件扩到 `__APPLE__`；本轮过滤
  `IFF_UP|IFF_RUNNING`、排除回环/点对点/169.254/重复地址，`select_default_address()` 校验地址并用正确 RFC 1918 掩码；
  `send_udp_chunks_to_peer(..., offset, length)`，v1 PCM 负载直接取自 `frame_copy` 头部偏移，只有 Opus 才单独复制负载。
- `desktop/app/src/main.cpp` — Win32/DX11/托盘/路径/字体/文案按平台分支；新增 macOS `main()`（共享 `draw_ui()`，
  Mac 端 `g_scale = 0.84`、窗口 720×480 pt、最小 680×430 pt，`--page` 在 `load_config()` 之后解析）；启动时先
  `handoff_to_running_instance()` 再开日志/读配置，注册终止 handler；`UiFont` 路径 + face 下标加载字体与补充候选；
  对比度/焦点框/1 px 边框/下拉框宽度/按钮定位/换行修复；`AD_PC_LABEL`（Mac/PC 文案）；`settings.ini` 在 macOS 原子写入；
  切换语言时 `set_menu_language()`；初始化失败 `show_error_alert()`。
- `desktop/app/CMakeLists.txt` — `APPLE` 分支：OBJCXX、`.mm` 源、`-fobjc-arc`、框架链接（含 OpenGL，ScreenCaptureKit
  用 `find_library` 条件链接）、`GL_SILENCE_DEPRECATION`、`MACOSX_BUNDLE` 属性、`MACOSX_BUNDLE_ICON_FILE "AppIcon"` 与
  `Resources/AppIcon.icns`；2026-12-26 起 `AD_MACOS_BUNDLE_RESOURCES` 还把 `desktop/macos/bundle/{LICENSE.txt,NOTICE.txt,THIRD-PARTY-NOTICES.txt}`
  纳入 `MACOSX_PACKAGE_LOCATION "Resources"`（`COPY_OSX_CONTENT`）；`pcm_v2_test` 全平台。
- `desktop/tests/pcm_v2_test.cpp` — 改用 `native_format`，framer 测试不再只在 `_WINDOWS` 下编译；本轮新增 float32
  立体声/单声道/6 声道、96k→48k、100 ms 大块 push、16-bit 大块 carry 用例，并修正 dither 容差断言。
- `desktop/tests/relay_loopback_test.cpp` — 0.3.0 首次在 clang/libc++ 编译时，POSIX 分支补 `#include <fcntl.h>`
  （`fcntl`/`F_GETFL`/`F_SETFL`/`O_NONBLOCK`）；Windows 分支行为不变。
- `desktop/core/src/{relay_client,relay_mixer,relay_publish,direct_peer}.*`、`desktop/tests/{relay_frame,relay_loopback,direct_loopback}_test.cpp` —
  0.3.0 共享新增源码，macOS 与 Windows 共用（OpenSSL 静态链接，asio 纯 TCP Direct）；`desktop/app/src/main.cpp` 新增
  直连/云端页面与设置卡片，`build-macos.sh` 打包前运行上述四项测试。
- `desktop/macos/vcpkg.json` — macOS 依赖清单（asio/spdlog/fmt/protobuf/opus/soxr/openssl + imgui `osx-binding`+`metal-binding`+`opengl3-binding`）；
  `desktop/vcpkg.json`（Windows）**保持原样未动**，避免触发 Windows 侧依赖重装。
- `README.md` — 状态、产物表、构建任务行补充/更新 macOS 说明（DMG 产物与实测状态、0.84× 字号与最终校验值）。
