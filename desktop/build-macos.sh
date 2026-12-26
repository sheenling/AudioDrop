#!/usr/bin/env bash
# AudioDrop — macOS build script (run on a Mac with Xcode Command Line Tools).
#
#   ./build-macos.sh
#
# Produces dist/AudioDrop-macos-<arch>.dmg — drag-to-Applications installer containing the
# ad-hoc signed AudioDrop.app.
#
# Steps:
#   1. Ensures vcpkg is available ($VCPKG_ROOT, .toolchain/vcpkg, ~/vcpkg, or clones it to ~/vcpkg).
#   2. Installs the manifest dependencies for the host triplet (arm64-osx / x64-osx), built for
#      macOS 12.0 so the app keeps its LSMinimumSystemVersion promise.
#   3. Configures + builds the CMake project (app bundle + pcm_v2_test + relay tests), runs the unit tests.
#   4. Ad-hoc signs the bundle (Contents/Resources carries the icon plus LICENSE.txt, NOTICE.txt
#      and THIRD-PARTY-NOTICES.txt from desktop/macos/bundle/), then packages a DMG
#      (AudioDrop.app + Applications symlink).
#
# VMware / network shared folders (no symlink support, clang may misread sources): the source
# tree is synced to a local work dir ($AUDIODROP_WORK_DIR, default ~/audiodrop-build) and built
# there; only the finished artifacts are copied back into dist/.
#
# Requirements: macOS 12+, Xcode Command Line Tools (`xcode-select --install`), git, curl.
# cmake/ninja come from PATH, Homebrew, ~/macbuild-tools, or vcpkg's own downloaded toolset.
set -euo pipefail

DESKTOP_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$DESKTOP_DIR/.." && pwd)"

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "build-macos.sh must be run on macOS (this machine is $(uname -s))." >&2
  echo "Windows can build the Windows agent (see docs/build.md); the macOS app is built on a Mac." >&2
  exit 1
fi

ARCH="$(uname -m)"
case "$ARCH" in
  arm64) TRIPLET="arm64-osx" ;;
  x86_64) ARCH="x64"; TRIPLET="x64-osx" ;;
  *) echo "unsupported architecture: $ARCH" >&2; exit 1 ;;
esac

DEPLOYMENT_TARGET="${MACOSX_DEPLOYMENT_TARGET:-12.0}"
export MACOSX_DEPLOYMENT_TARGET="$DEPLOYMENT_TARGET"

# Reuse the local helper toolchain if present (cmake/ninja/pkg-config). When both cmake and ninja
# are on PATH, tell vcpkg to use them instead of downloading its own tools (works offline).
if [[ -d "$HOME/macbuild-tools/bin" ]]; then
  export PATH="$HOME/macbuild-tools/bin:$PATH"
fi
export VCPKG_DISABLE_METRICS=1
if command -v cmake >/dev/null 2>&1 && command -v ninja >/dev/null 2>&1; then
  export VCPKG_FORCE_SYSTEM_BINARIES=1
fi

# ---- 0. local work dir when the repo lives on a shared folder --------------------------------
USE_LOCAL_WORK=0
PROBE="$DESKTOP_DIR/.ad-symlink-probe.$$"
if ln -s "$DESKTOP_DIR" "$PROBE" 2>/dev/null; then
  rm -f "$PROBE"
else
  rm -f "$PROBE" 2>/dev/null || true
  USE_LOCAL_WORK=1
fi

if [[ "$USE_LOCAL_WORK" -eq 1 ]]; then
  WORK_ROOT="${AUDIODROP_WORK_DIR:-$HOME/audiodrop-build}"
  SRC_ROOT="$WORK_ROOT/src"
  echo ">> shared folder detected (no symlink support): syncing sources to $SRC_ROOT"
  mkdir -p "$SRC_ROOT/desktop/app" "$SRC_ROOT/desktop/core" "$SRC_ROOT/desktop/tests" \
           "$SRC_ROOT/desktop/macos" "$SRC_ROOT/protos" "$WORK_ROOT/manifest"
  rsync -a --delete --exclude out "$DESKTOP_DIR/app/" "$SRC_ROOT/desktop/app/"
  rsync -a --delete "$DESKTOP_DIR/core/" "$SRC_ROOT/desktop/core/"
  rsync -a --delete "$DESKTOP_DIR/tests/" "$SRC_ROOT/desktop/tests/"
  rsync -a --delete --exclude vcpkg_installed "$DESKTOP_DIR/macos/" "$SRC_ROOT/desktop/macos/"
  rsync -a --delete "$ROOT_DIR/protos/" "$SRC_ROOT/protos/"
  cp -f "$DESKTOP_DIR/macos/vcpkg.json" "$WORK_ROOT/manifest/vcpkg.json"
  # rsync -a preserves the shared folder's older mtimes; touch the synced files so ninja/make
  # never treats an object built from a previously patched local copy as up to date.
  find "$SRC_ROOT/desktop" "$SRC_ROOT/protos" -type f -exec touch {} +
  APP_SRC_DIR="$SRC_ROOT/desktop/app"
  MANIFEST_DIR="$WORK_ROOT/manifest"
  VCPKG_INSTALLED="$WORK_ROOT/vcpkg_installed"
  BUILD_DIR="$WORK_ROOT/build"
  STAGE_ROOT="$WORK_ROOT/out"
else
  APP_SRC_DIR="$DESKTOP_DIR/app"
  MANIFEST_DIR="$DESKTOP_DIR/macos"
  VCPKG_INSTALLED="$DESKTOP_DIR/macos/vcpkg_installed"
  BUILD_DIR="$DESKTOP_DIR/app/out/build/macos-$ARCH"
  STAGE_ROOT="$BUILD_DIR"
fi
mkdir -p "$STAGE_ROOT"

# ---- 1. vcpkg ---------------------------------------------------------------
if [[ -z "${VCPKG_ROOT:-}" ]]; then
  if [[ -x "$ROOT_DIR/.toolchain/vcpkg/vcpkg" ]]; then
    VCPKG_ROOT="$ROOT_DIR/.toolchain/vcpkg"
  elif [[ -x "$HOME/vcpkg/vcpkg" ]]; then
    VCPKG_ROOT="$HOME/vcpkg"
  else
    echo ">> bootstrapping vcpkg into $HOME/vcpkg (one-time, needs network)"
    # Full history (blob-less) so the manifest's builtin-baseline commit exists in the clone.
    git clone --filter=blob:none https://github.com/microsoft/vcpkg "$HOME/vcpkg"
    "$HOME/vcpkg/bootstrap-vcpkg.sh" -disableMetrics
    VCPKG_ROOT="$HOME/vcpkg"
  fi
fi
export VCPKG_ROOT
if [[ ! -x "$VCPKG_ROOT/vcpkg" ]]; then
  echo ">> bootstrapping vcpkg in $VCPKG_ROOT"
  "$VCPKG_ROOT/bootstrap-vcpkg.sh" -disableMetrics
fi
echo ">> vcpkg: $VCPKG_ROOT"

# ---- 2. dependencies (manifest mode) -----------------------------------------
# macOS keeps its own manifest in desktop/macos/vcpkg.json (no wil; imgui gets osx-binding +
# metal-binding + opengl3-binding). desktop/vcpkg.json stays Windows-only so the Windows build
# is never disturbed. MACOSX_DEPLOYMENT_TARGET=12.0 makes vcpkg compile the static libraries
# with -mmacosx-version-min=12.0 instead of the build machine's OS version.
echo ">> installing manifest dependencies for $TRIPLET, deployment target $DEPLOYMENT_TARGET"
echo "   (first run compiles protobuf/abseil/opus/soxr/imgui/openssl; takes a while)"
# --vcpkg-root matches the root CMake toolchain passes later, so the CMake configure step sees
# the same package ABI hashes and does not rebuild everything a second time.
"$VCPKG_ROOT/vcpkg" install \
  --triplet="$TRIPLET" \
  --vcpkg-root="$VCPKG_ROOT" \
  --x-manifest-root="$MANIFEST_DIR" \
  --x-install-root="$VCPKG_INSTALLED"

# ---- 3. locate cmake / ninja -------------------------------------------------
CMAKE_BIN="${CMAKE_BIN:-}"
if [[ -z "$CMAKE_BIN" ]]; then
  for c in "$(command -v cmake 2>/dev/null || true)" /opt/homebrew/bin/cmake /usr/local/bin/cmake \
           "$HOME/macbuild-tools/bin/cmake"; do
    if [[ -n "$c" && -x "$c" ]]; then CMAKE_BIN="$c"; break; fi
  done
fi
if [[ -z "$CMAKE_BIN" && -d "$VCPKG_ROOT/downloads/tools" ]]; then
  # vcpkg downloads its own cmake under downloads/tools; reuse it if present.
  while IFS= read -r c; do
    if [[ -x "$c" ]]; then CMAKE_BIN="$c"; break; fi
  done < <(find "$VCPKG_ROOT/downloads/tools" -type f -name cmake 2>/dev/null | grep -E '/bin/cmake$' || true)
fi
if [[ -z "$CMAKE_BIN" ]]; then
  echo "cmake not found: install it ('brew install cmake') and re-run." >&2
  exit 1
fi
echo ">> cmake: $CMAKE_BIN"

NINJA_BIN="${NINJA_BIN:-}"
if [[ -z "$NINJA_BIN" ]]; then
  for c in "$(command -v ninja 2>/dev/null || true)" /opt/homebrew/bin/ninja /usr/local/bin/ninja \
           "$HOME/macbuild-tools/bin/ninja"; do
    if [[ -n "$c" && -x "$c" ]]; then NINJA_BIN="$c"; break; fi
  done
fi
GEN_ARGS=()
if [[ -n "$NINJA_BIN" ]]; then
  GEN_ARGS=(-G Ninja -DCMAKE_MAKE_PROGRAM="$NINJA_BIN")
  echo ">> ninja: $NINJA_BIN"
fi

echo ">> configuring ($BUILD_DIR)"
"$CMAKE_BIN" -S "$APP_SRC_DIR" -B "$BUILD_DIR" ${GEN_ARGS[@]+"${GEN_ARGS[@]}"} \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$VCPKG_ROOT/scripts/buildsystems/vcpkg.cmake" \
  -DVCPKG_TARGET_TRIPLET="$TRIPLET" \
  -DVCPKG_INSTALLED_DIR="$VCPKG_INSTALLED" \
  -DVCPKG_MANIFEST_DIR="$MANIFEST_DIR" \
  -DVCPKG_MANIFEST_MODE=ON \
  -DCMAKE_OSX_DEPLOYMENT_TARGET="$DEPLOYMENT_TARGET"

JOBS="$(sysctl -n hw.ncpu 2>/dev/null || echo 4)"
echo ">> building ($JOBS jobs)"
"$CMAKE_BIN" --build "$BUILD_DIR" --config Release --parallel "$JOBS"

for t in pcm_v2_test relay_frame_test relay_loopback_test direct_loopback_test; do
  TEST_BIN="$BUILD_DIR/$t"
  if [[ ! -x "$TEST_BIN" && -x "$BUILD_DIR/Release/$t" ]]; then
    TEST_BIN="$BUILD_DIR/Release/$t"
  fi
  if [[ ! -x "$TEST_BIN" ]]; then
    echo "$t binary not found under $BUILD_DIR; refusing to package untested code." >&2
    exit 1
  fi
  echo ">> running unit tests ($TEST_BIN)"
  "$TEST_BIN"
done

APP="$BUILD_DIR/AudioDrop.app"
if [[ ! -d "$APP" ]]; then
  APP="$(find "$BUILD_DIR" -maxdepth 4 -type d -name 'AudioDrop.app' | head -n 1)"
fi
if [[ -z "$APP" || ! -d "$APP" ]]; then
  echo "AudioDrop.app not found under $BUILD_DIR" >&2
  exit 1
fi

# The licence/notice texts are bundle resources (desktop/macos/bundle/ -> Contents/Resources).
# Refuse to sign/package a build that dropped or altered them: the DMG must carry LICENSE.txt,
# NOTICE.txt and THIRD-PARTY-NOTICES.txt.
for f in LICENSE.txt NOTICE.txt THIRD-PARTY-NOTICES.txt; do
  if [[ ! -s "$APP/Contents/Resources/$f" ]]; then
    echo "missing bundle resource Contents/Resources/$f" >&2
    exit 1
  fi
  if ! cmp -s "$APP/Contents/Resources/$f" "$APP_SRC_DIR/../macos/bundle/$f"; then
    echo "bundle resource Contents/Resources/$f differs from desktop/macos/bundle/$f" >&2
    exit 1
  fi
done
echo ">> bundle resources: icon + LICENSE.txt / NOTICE.txt / THIRD-PARTY-NOTICES.txt"

# The VMware shared folder reports files as 0700; normalize the bundle so an app dragged to
# /Applications is readable by every user on the Mac (resources 0644, directories 0755).
find "$APP" -type d -exec chmod 755 {} +
find "$APP" -type f -exec chmod 644 {} +
chmod 755 "$APP/Contents/MacOS/"*

echo ">> ad-hoc signing"
codesign --force --deep --sign - --timestamp=none "$APP"
codesign --verify --verbose=2 "$APP"

# ---- post-package sanity checks -------------------------------------------------------------
plutil -lint "$APP/Contents/Info.plist"
MIN_OS="$(/usr/bin/otool -l "$APP/Contents/MacOS/AudioDrop" | awk '/LC_BUILD_VERSION/{seen=1} seen && /minos/{print $2; exit}')"
if [[ "$MIN_OS" != "$DEPLOYMENT_TARGET" ]]; then
  echo "unexpected LC_BUILD_VERSION minos '$MIN_OS' (expected $DEPLOYMENT_TARGET)" >&2
  exit 1
fi
if /usr/bin/otool -L "$APP/Contents/MacOS/AudioDrop" | grep -Eq '/(opt/homebrew|usr/local/(opt|Cellar))/'; then
  echo "non-system (Homebrew) dylib dependency found; the DMG would not be portable:" >&2
  /usr/bin/otool -L "$APP/Contents/MacOS/AudioDrop" >&2
  exit 1
fi
echo ">> checks: plutil OK, minos $MIN_OS, no Homebrew dylib dependencies"

mkdir -p "$ROOT_DIR/dist"

echo ">> packaging DMG"
DMG_STAGE="$STAGE_ROOT/dmg"
rm -rf "$DMG_STAGE"
mkdir -p "$DMG_STAGE"
ditto "$APP" "$DMG_STAGE/AudioDrop.app"
# ditto keeps the build-tree .app directory mtime; CMake only rewrites files inside it, so the
# directory mtime can predate an icon/UI change. Finder/IconServices cache app icons by that
# bundle mtime and would keep showing the previous icon after mounting the new DMG at the same
# /Volumes/AudioDrop path. Stamp the packaged bundle directory at packaging time.
touch "$DMG_STAGE/AudioDrop.app"
ln -s /Applications "$DMG_STAGE/Applications"
TMP_DMG="$STAGE_ROOT/AudioDrop-macos-$ARCH.dmg"
rm -f "$TMP_DMG"
hdiutil create -volname "AudioDrop" -srcfolder "$DMG_STAGE" -ov -format UDZO "$TMP_DMG" >/dev/null
hdiutil verify "$TMP_DMG" >/dev/null
OUT_DMG="$ROOT_DIR/dist/AudioDrop-macos-$ARCH.dmg"
# Strip xattrs (hdiutil's recent-checksum) and copy without attrs: on VMware shared folders an
# xattr becomes an AppleDouble "._AudioDrop-macos-x64.dmg" sidecar file otherwise.
xattr -c "$TMP_DMG" 2>/dev/null || true
cp -fX "$TMP_DMG" "$OUT_DMG"
rm -f "$ROOT_DIR/dist/._AudioDrop-macos-$ARCH.dmg"

echo ">> done:"
ls -lh "$OUT_DMG"
shasum -a 256 "$OUT_DMG"
