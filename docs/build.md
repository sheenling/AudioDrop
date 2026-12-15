# Build from source

## Desktop agent (Windows, x64)

Prerequisites:

- **Visual Studio 2022** (Community or Build Tools) with the **C++ workload** —
  provides MSVC, `cmake.exe`, `ninja.exe` and `vcvars64.bat`.
- **vcpkg** — clone it somewhere and set the `VCPKG_ROOT` environment variable.
  The manifest `desktop/vcpkg.json` pulls the libraries (asio, spdlog, fmt,
  protobuf, wil, imgui) automatically on the first configure.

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

1. Assemble a bundle folder with `audiodrop.exe` (see above) and
   `desktop/installer/bundle/README.txt`.
2. Build it:

```bat
makensis.exe /DBUNDLEDIR=<bundle folder> desktop\installer\AudioDrop.nsi
```

Output: `dist\AudioDrop-x64.exe` (create the `dist` folder first).

## Android app

Prerequisites: **Android Studio** or the command-line tools with SDK 35 and
**JDK 17**.

```bash
cd android && ./gradlew :app:assembleDebug     # no keystore needed
./gradlew :app:assembleRelease                 # release
```

On Windows use `gradlew.bat` (or `.\gradlew.bat`) instead of `./gradlew`.
Gradle also refuses a project path with non-ASCII characters: map the repo to a
drive letter first (`subst X: <repo path>`, see the desktop tip above) or add
`android.overridePathCheck=true` to `android/gradle.properties`.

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
`AudioDrop-0.1.1-<abi>-release.apk`; the release renames them to
`AudioDrop-arm64.apk` / `AudioDrop-arm32.apk`. `splits.abi`; add `x86_64` to
the split list for an emulator build.

## Repo layout

| Path | What it is |
|---|---|
| `desktop/app/` | the ImGui UI and app entry (`src/main.cpp`, resources) |
| `desktop/core/` | audio-share's capture/transport engine (WASAPI, sockets) |
| `desktop/installer/` | NSIS installer script + the bundled README payload |
| `android/app/src/main/java/` | Compose UI, playback/uplink services, injection (`inject/`), floating ball |
| `protos/` | protobuf wire definitions (`client.proto`, used by both apps) |
