# Build from source

## Desktop agent (Windows, x64)

Prerequisites:

- **Visual Studio 2022** (Community or Build Tools) with the **C++ workload** —
  provides MSVC, `cmake.exe`, `ninja.exe` and `vcvars64.bat`.
- **vcpkg** — clone it somewhere and set the `VCPKG_ROOT` environment variable.
  The manifest `desktop/vcpkg.json` pulls the libraries (asio, spdlog, fmt,
  protobuf, wil, opus, soxr, imgui, openssl) automatically on the first configure.

From a **x64 Native Tools Command Prompt** (so `cmake`/`ninja`/`cl` are on
PATH), in the repo root:

> Run the commands from the repository root: the two `VCPKG_*` paths below are
> relative to it. The repository ships source only — there are no build outputs,
> no prebuilt binaries and no dependency caches; the first configure downloads
> the C++ libraries through the `desktop/vcpkg.json` manifest.

```bat
cmake -S desktop\app -B desktop\app\out\build\release -G Ninja ^
  -DCMAKE_BUILD_TYPE=Release ^
  -DCMAKE_TOOLCHAIN_FILE=%VCPKG_ROOT%\scripts\buildsystems\vcpkg.cmake ^
  -DVCPKG_TARGET_TRIPLET=x64-windows-static-md ^
  -DVCPKG_INSTALLED_DIR=desktop\vcpkg_installed ^
  -DVCPKG_MANIFEST_DIR=desktop
cmake --build desktop\app\out\build\release
```

Output: `desktop\app\out\build\release\audiodrop.exe` (static libs, `/MD` —
machines without it need the
[VC++ 2015-2022 redistributable](https://aka.ms/vs/17/release/vc_redist.x64.exe)).

Tip: if the repo sits under a path with non-ASCII characters and links fail on
mojibake paths, map the repo to a drive letter first
(`subst X: <repo path>`) and build from there.

Or run the helper script from the repo root, which locates Visual Studio, maps
the tree to `Z:` and runs the same configure/build:

```powershell
powershell -ExecutionPolicy Bypass -File desktop\build.ps1
```

## Desktop agent (macOS, Intel x64 or Apple Silicon arm64)

Prerequisites: **macOS 12.0+** (system-audio capture needs 13.0+), **Xcode
Command Line Tools** (`xcode-select --install`), git and curl. `cmake`, `ninja`
and `pkg-config` are taken from PATH, Homebrew or `~/macbuild-tools/bin` when
present; otherwise vcpkg fetches its own toolchain (the first run needs
network).

From the repo root:

```bash
chmod +x desktop/build-macos.sh
./desktop/build-macos.sh
```

The script:

1. Finds vcpkg (`$VCPKG_ROOT`, `.toolchain/vcpkg`, `~/vcpkg`) or clones and
   bootstraps it into `~/vcpkg`.
2. Installs the macOS-only manifest `desktop/macos/vcpkg.json` (asio, spdlog,
   fmt, protobuf, opus, soxr, openssl, imgui with `osx-binding`, `metal-binding` and
   `opengl3-binding`) for the host triplet (`x64-osx` on Intel, `arm64-osx` on
   Apple Silicon) with `MACOSX_DEPLOYMENT_TARGET=12.0`, so both the static
   libraries and the app target macOS 12.0. `desktop/vcpkg.json` stays
   Windows-only. The first run compiles protobuf/abseil/opus/soxr/imgui/openssl
   and takes several minutes.
3. Configures `desktop/app` with CMake (Ninja when available), builds
   `AudioDrop.app` plus `pcm_v2_test`, `relay_frame_test`, `relay_loopback_test`
   and `direct_loopback_test`, and runs all four. ScreenCaptureKit is linked
   conditionally with `find_library`, so a macOS 12 SDK still builds the
   microphone-only capture path. If any test binary is missing (under
   `$BUILD_DIR` or `$BUILD_DIR/Release`), the script stops instead of packaging
   untested code; a test failure also aborts before signing/packaging. The
   bundle's `Contents/Resources/` receives `AppIcon.icns` plus `LICENSE.txt`,
   `NOTICE.txt` and the macOS-specific `THIRD-PARTY-NOTICES.txt` from
   `desktop/macos/bundle/` (CMake `MACOSX_PACKAGE_LOCATION "Resources"`);
   the script refuses to sign/package if any of the three is missing or differs
   from the source file.
4. Normalizes the bundle permissions (directories 755, files 644,
   `Contents/MacOS/*` 755), ad-hoc signs it (`codesign --force --deep --sign -`)
   and checks the result: `plutil -lint` on `Contents/Info.plist`,
   `LC_BUILD_VERSION minos` equal to 12.0, and no Homebrew dylib paths in
   `otool -L`. It then packages `dist/AudioDrop-macos-<x64|arm64>.dmg` containing
   `AudioDrop.app` and an `Applications` symlink. Before creating the image the
   staged `AudioDrop.app` directory is touched so Finder/IconServices refreshes
   the icon when a new DMG mounts at the same `/Volumes/AudioDrop` path;
   `hdiutil verify` checks the image, and its SHA-256 is printed at the end.

The bundle id is `io.github.sheenling.AudioDrop`; `Info.plist.in` sets
`CFBundleIconFile=AppIcon`, `LSMinimumSystemVersion=12.0` and the microphone /
screen & system audio / audio capture / local network usage strings. The app
icon is `desktop/app/AppIcon.icns` (the only icon source in the repo; CMake
copies it into `Contents/Resources/`): the same mark as the Windows `app.ico`
and the Android launcher icon, an indigo (`#3E63DD`) rounded square with three
white waveform bars. The Mac UI renders at a 0.84× type scale (13.02 pt body,
19.32 pt headings) in a 720×480 pt default window (minimum 680×430 pt). The UI
uses Cocoa + Metal (`imgui_impl_osx` + `imgui_impl_metal`);
when `MTLCreateSystemDefaultDevice()` returns nil (for example a VMware guest)
or the Metal layer/queue is unusable, it falls back to `NSOpenGLView` (OpenGL
3.2 Core, hardware or Apple Software Renderer) with `imgui_impl_opengl3`. One
binary targets macOS 12.0 and above, but only macOS 15.8.1 has been run-tested;
macOS 12–14 and 26+ are untested (only system libraries, runtime `@available`
guards; OpenGL is deprecated, so use a Metal-capable Mac on 26+; see
[16-macos-port.md](16-macos-port.md) §2.4).
The DMG is ad-hoc signed and not notarized; a downloaded copy is quarantined
and on macOS 15+ right-click → Open no longer bypasses Gatekeeper — use
System Settings → Privacy & Security → Open Anyway, or
`xattr -dr com.apple.quarantine /Applications/AudioDrop.app`.

Settings and logs live in `~/Library/Application Support/AudioDrop/`. On a
shared folder without symlink support (VMware `vmhgfs`) the script syncs the
sources to `$AUDIODROP_WORK_DIR` (default `~/audiodrop-build`) and builds
there, copying only the finished DMG back to `dist/`.

Output: `dist/AudioDrop-macos-x64.dmg` on an Intel Mac or
`dist/AudioDrop-macos-arm64.dmg` on an Apple Silicon Mac. Only the x64 DMG is
built by the current release flow (0.3.0 built 2026-12-24 and repacked
2026-12-26 on macOS 15.8.1 x86_64: 5,745,701 B, bundle 7 files including
`Contents/Resources/{LICENSE.txt,NOTICE.txt,THIRD-PARTY-NOTICES.txt}`,
`AudioDrop` 13,172,896 B with OpenSSL 3.5.10 static, all four tests passing);
build `arm64` on an arm64 Mac with the same script (the x64 package runs on
Apple Silicon through Rosetta 2; Apple has said macOS 26 is the last Intel Mac
release and Rosetta 2 runs through macOS 27, so an arm64 build is the long-term
option for Apple Silicon).

## Windows installer (NSIS)

Prerequisites: [NSIS 3.x](https://nsis.sourceforge.io/).

1. Assemble a bundle folder with `audiodrop.exe` (see above) and the bundle
   payload from `desktop/installer/bundle/`: `README.txt`, `LICENSE.txt` and
   `THIRD-PARTY-NOTICES.txt`.
2. Build it (the script must stay UTF-8 with BOM):

```bat
makensis.exe /DBUNDLEDIR=<bundle folder> desktop\installer\AudioDrop.nsi
```

Output: `dist\AudioDrop-windows-x64.exe` (create the `dist` folder first).

## Android app

Prerequisites: **Android Studio** or the command-line tools with SDK 35, **JDK
17** and (only to rebuild the optional Opus JNI library) the Android NDK.

The project pins its own toolchain in
`gradle/wrapper/gradle-wrapper.properties` and `gradle/libs.versions.toml`:
Gradle 8.9, Android Gradle Plugin 8.7.3, Kotlin
2.0.21, Compose BOM 2024.10.01, Ktor 3.0.1, Media3 1.5.0, protobuf plugin
0.9.4, compileSdk/targetSdk 35, minSdk 24. Repositories are Google, Maven
Central and JitPack — JitPack is scoped to `com.github.*` only, because Kadb
depends on `com.github.Flyfish233:spake2-java`.

```bash
cd android && ./gradlew :app:assembleDebug     # no keystore needed
./gradlew :app:assembleRelease                 # release
```

On Windows use `gradlew.bat` (or `.\gradlew.bat`) instead of `./gradlew`.
Gradle also refuses a project path with non-ASCII characters: map the repo to a
drive letter first (`subst X: <repo path>`, see the desktop tip above) or add
`android.overridePathCheck=true` to `android/gradle.properties`. The SDK is
found through `ANDROID_HOME` or a git-ignored `android/local.properties`
(`sdk.dir=<path>`).

For signed release builds create `android/keystore.properties` (git-ignored):

```properties
storeFile=<path to your .jks>
storePassword=...
keyAlias=...
keyPassword=...
```

Without it, `assembleRelease` produces an unsigned APK; debug builds work out
of the box. Output: one APK per phone ABI in
`android/app/build/outputs/apk/release/`, named
`AudioDrop-<version>-<abi>-release.apk` (for 0.3.0:
`AudioDrop-0.3.0-arm64-v8a-release.apk` / `AudioDrop-0.3.0-armeabi-v7a-release.apk`);
the release renames them to `AudioDrop-android-arm64.apk` / `AudioDrop-android-arm32.apk`.
`splits.abi` ships arm64-v8a and armeabi-v7a; add `x86_64` to the split list
for an emulator build.

### Opus JNI library (`libaudiodrop_opus.so`)

The source tree does **not** commit prebuilt binaries, so a fresh checkout has
no `jniLibs/<abi>/libaudiodrop_opus.so`. The app still builds and runs — it
falls back to PCM v2 and reports Opus unavailable. To get Opus support, build
the library with the NDK and place it in `android/app/src/main/jniLibs/<abi>/`:

- Sources: `android/app/src/main/cpp/opus_jni.cpp` and Opus 1.6.1
  (`-static-libstdc++ -Wl,-z,max-page-size=16384`, API 24).
- `android/app/src/main/cpp/CMakeLists.txt` is the reference recipe; the Gradle
  build itself does not invoke it (`jniLibs/` is packaged as-is).
- The JNI signatures in `opus_jni.cpp` must match `OpusCodec.kt`, including the
  4-argument `nativeEncode(handle, pcm, frameSamples, out)`.

## Tests

Both suites are plain host tests (no emulator or device needed):

```bash
cd android && ./gradlew :app:testDebugUnitTest
```

```bat
cmake --build desktop\app\out\build\release --target pcm_v2_test relay_frame_test relay_loopback_test direct_loopback_test
desktop\app\out\build\release\pcm_v2_test.exe
desktop\app\out\build\release\relay_frame_test.exe
desktop\app\out\build\release\relay_loopback_test.exe
desktop\app\out\build\release\direct_loopback_test.exe
```

`relay_frame_test` covers the cloud relay frame/invite/base64 helpers;
`relay_loopback_test` runs a real loopback TLS session against a test server
implementing the same wire contract (wrong CA / wrong host must fail);
`direct_loopback_test` drives real host/guest Direct LAN sockets over
127.0.0.1 (pairing code, busy guest, bidirectional publish/MEDIA, UNPUBLISH,
heartbeat, timeout) plus raw-socket protocol-error cases.
The Go relay module has its own suite:

```bash
cd relay && go test -mod=vendor ./...
```

On macOS, `desktop/build-macos.sh` builds and runs `pcm_v2_test`,
`relay_frame_test`, `relay_loopback_test` and `direct_loopback_test`
automatically (`desktop/app/out/build/macos-<arch>/<test>` for a local
checkout, or `$AUDIODROP_WORK_DIR/build/<test>` on a shared folder).

`pcm_v2_test` is optional and not installed; it covers the PCM v2 header and
framing, dither, adaptive drift, Opus round-trip and the uplink jitter buffer.
The Android JVM tests cover the frame codec, jitter buffer, DSP helpers,
Ktor datagram addressing, the cloud relay helpers (invite/SAN/certs, protocol
policy, mixer), the shared peer helpers, and the Direct LAN protocol policy
plus real host/guest DirectClient loopback sockets.

## Repo layout

| Path | What it is |
|---|---|
| `README.md`, `docs/` | quick start plus `usage.md`, `design.md`, `build.md` and `16-macos-port.md` (macOS port notes) |
| `LICENSE`, `NOTICE` | Apache-2.0 licence and third-party credits |
| `desktop/app/` | the ImGui UI and app entry (`src/main.cpp`, resources) plus `macos_shell.mm` / `Info.plist.in` for the Cocoa/Metal/OpenGL shell |
| `desktop/core/` | audio-share's capture/transport engine (WASAPI on Windows; ScreenCaptureKit + AUHAL under `src/macos/` on macOS) plus the PCM v2 framer, Opus wrapper and uplink jitter buffer |
| `desktop/tests/` | optional C++ unit tests (`pcm_v2_test`, `relay_frame_test`, `relay_loopback_test`, `direct_loopback_test`; not installed; built on Windows and macOS) |
| `desktop/vcpkg.json` | Windows vcpkg manifest pinning the desktop libraries (asio, spdlog, fmt, protobuf, wil, opus, soxr, imgui, openssl) |
| `desktop/macos/vcpkg.json` | macOS vcpkg manifest (same libraries without `wil`; imgui adds `osx-binding`, `metal-binding`, `opengl3-binding`) |
| `desktop/macos/bundle/` | macOS bundle licence/notice texts copied into `AudioDrop.app/Contents/Resources/`: `LICENSE.txt` (Apache-2.0), `NOTICE.txt` (project notice; matches repo `NOTICE`) and `THIRD-PARTY-NOTICES.txt` (Opus BSD-3, SoXR LGPL-2.1 + source/relinking statement, OpenSSL Apache-2.0 text, other static libraries) |
| `desktop/build.ps1` | Windows helper: locates Visual Studio, maps the tree to `Z:` and runs CMake + Ninja |
| `desktop/build-macos.sh` | macOS one-command build: vcpkg deps, CMake + Ninja build, `pcm_v2_test` + `relay_frame_test` + `relay_loopback_test` + `direct_loopback_test`, licence/notice resource check, ad-hoc signing, `dist/AudioDrop-macos-<arch>.dmg` |
| `desktop/LICENSE.audio-share` | upstream audio-share licence (Apache-2.0) |
| `desktop/installer/` | NSIS installer script + bundle payload (`README.txt`, `LICENSE.txt`, `THIRD-PARTY-NOTICES.txt`) |
| `tools/` | protocol smoke clients and helper scripts (`smoke_client_v2.py`, `smoke_client.py`, `uplink_client_v2.py`, …) |
| `android/app/src/main/java/` | Compose UI, playback/uplink services, injection (`inject/`), floating ball |
| `android/app/src/main/cpp/` | Opus JNI wrapper source + optional CMake recipe |
| `android/app/src/main/assets/` | `third_party_licenses.txt` (shown in Settings → About) |
| `android/app/src/test/` | JVM unit tests (`:app:testDebugUnitTest`) |
| `relay/` | optional cloud relay Go module: `audiodrop-server`, offline Linux package scripts (systemd, install/uninstall), `audiodrop-agent`; see `relay/README.md` |
| `protos/` | protobuf wire definitions: `client.proto` (LAN `AudioFormat`, used by both apps) and `relay.proto` (cloud relay control frames) |
