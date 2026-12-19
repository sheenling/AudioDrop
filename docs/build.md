# Build from source

## Desktop agent (Windows, x64)

Prerequisites:

- **Visual Studio 2022** (Community or Build Tools) with the **C++ workload** —
  provides MSVC, `cmake.exe`, `ninja.exe` and `vcvars64.bat`.
- **vcpkg** — clone it somewhere and set the `VCPKG_ROOT` environment variable.
  The manifest `desktop/vcpkg.json` pulls the libraries (asio, spdlog, fmt,
  protobuf, wil, opus, soxr, imgui) automatically on the first configure.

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

## Windows installer (NSIS)

Prerequisites: [NSIS 3.x](https://nsis.sourceforge.io/).

1. Assemble a bundle folder with `audiodrop.exe` (see above) and the bundle
   payload from `desktop/installer/bundle/`: `README.txt`, `LICENSE.txt` and
   `THIRD-PARTY-NOTICES.txt`.
2. Build it (the script must stay UTF-8 with BOM):

```bat
makensis.exe /DBUNDLEDIR=<bundle folder> desktop\installer\AudioDrop.nsi
```

Output: `dist\AudioDrop-x64.exe` (create the `dist` folder first).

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
`AudioDrop-<version>-<abi>-release.apk` (for 0.2.0:
`AudioDrop-0.2.0-arm64-v8a-release.apk` / `AudioDrop-0.2.0-armeabi-v7a-release.apk`);
the release renames them to `AudioDrop-arm64.apk` / `AudioDrop-arm32.apk`.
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
cmake --build desktop\app\out\build\release --target pcm_v2_test
desktop\app\out\build\release\pcm_v2_test.exe
```

`pcm_v2_test` is optional and not installed; it covers the PCM v2 header and
framing, dither, adaptive drift, Opus round-trip and the uplink jitter buffer.
The Android JVM tests cover the frame codec, jitter buffer, DSP helpers and
Ktor datagram addressing.

## Repo layout

| Path | What it is |
|---|---|
| `README.md`, `docs/` | quick start plus `usage.md`, `design.md` and this file |
| `LICENSE`, `NOTICE` | Apache-2.0 licence and third-party credits |
| `desktop/app/` | the ImGui UI and app entry (`src/main.cpp`, resources) |
| `desktop/core/` | audio-share's capture/transport engine (WASAPI, sockets) plus the PCM v2 framer, Opus wrapper and uplink jitter buffer |
| `desktop/tests/` | optional C++ unit tests (`pcm_v2_test` target, not installed) |
| `desktop/vcpkg.json` | vcpkg manifest pinning the desktop libraries (asio, spdlog, fmt, protobuf, wil, opus, soxr, imgui) |
| `desktop/LICENSE.audio-share` | upstream audio-share licence (Apache-2.0) |
| `desktop/installer/` | NSIS installer script + bundle payload (`README.txt`, `LICENSE.txt`, `THIRD-PARTY-NOTICES.txt`) |
| `android/app/src/main/java/` | Compose UI, playback/uplink services, injection (`inject/`), floating ball |
| `android/app/src/main/cpp/` | Opus JNI wrapper source + optional CMake recipe |
| `android/app/src/main/assets/` | `third_party_licenses.txt` (shown in Settings → About) |
| `android/app/src/test/` | JVM unit tests (`:app:testDebugUnitTest`) |
| `protos/` | protobuf wire definition (`client.proto`, `AudioFormat`, used by both apps) |
