#!/usr/bin/env bash
# AudioDrop Relay build script.
#
# Cross-compiles the static server binaries and produces the offline packages:
#   dist/AudioDrop-server-linux-amd64.zip
#   dist/AudioDrop-server-linux-arm64.zip
#
# Environment:
#   ARCHES="amd64 arm64"   target architectures (default both)
#   REGEN_PROTO=1          regenerate internal/pb/relay.pb.go from ../protos/relay.proto
#                          (needs protoc and protoc-gen-go; see PROTOC, PROTOC_GEN_GO)
#   PROTOC=protoc          protoc binary used with REGEN_PROTO=1
#   PROTOC_GEN_GO=protoc-gen-go
#   SKIP_AGENT=1           never build audiodrop-agent even on a Linux host
#   GO=go                  go binary
#
# audiodrop-agent links libopus via cgo, so it is only built when the build host
# is Linux, the target arch equals the host arch, pkg-config exists and
# "pkg-config --exists opus" succeeds. Otherwise the agent is left out of the
# zip with a message (the server is pure Go and always builds everywhere).
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")"

GO="${GO:-go}"
if ! command -v "$GO" >/dev/null 2>&1; then
  # Convenience fallback for the offline Windows toolchain used on the
  # AudioDrop build machine (only active when go is not on PATH).
  if [ -x /z/.toolchain/go/bin/go.exe ]; then
    export GOROOT="/z/.toolchain/go"
    export PATH="$GOROOT/bin:$PATH"
  elif [ -x /c/Go/bin/go.exe ]; then
    export GOROOT="/c/Go"
    export PATH="$GOROOT/bin:$PATH"
  fi
fi

if ! command -v "$GO" >/dev/null 2>&1; then
  echo "error: go toolchain not found (install Go 1.27.5 or set GO=...)" >&2
  exit 1
fi

VERSION="$(sed -n 's/^[[:space:]]*Version = "\(.*\)".*/\1/p' internal/version/version.go | head -n 1)"
if [ -z "$VERSION" ]; then
  echo "error: could not read Version from internal/version/version.go" >&2
  exit 1
fi
echo "AudioDrop Relay build $VERSION ($("$GO" version))"

if [ "${REGEN_PROTO:-0}" = "1" ]; then
  PROTOC="${PROTOC:-protoc}"
  PROTOC_GEN_GO="${PROTOC_GEN_GO:-protoc-gen-go}"
  if ! command -v "$PROTOC" >/dev/null 2>&1; then
    echo "error: REGEN_PROTO=1 but protoc ($PROTOC) not found" >&2
    exit 1
  fi
  if ! command -v "$PROTOC_GEN_GO" >/dev/null 2>&1; then
    echo "error: REGEN_PROTO=1 but $PROTOC_GEN_GO not found" >&2
    exit 1
  fi
  echo "Regenerating internal/pb/relay.pb.go (protoc: $("$PROTOC" --version 2>/dev/null || echo "$PROTOC"))"
  "$PROTOC" -I ../protos \
    --plugin="protoc-gen-go=$(command -v "$PROTOC_GEN_GO")" \
    --go_out=internal/pb --go_opt=paths=source_relative \
    relay.proto
fi

if [ ! -f vendor/modules.txt ]; then
  echo "vendor/ missing; running 'go mod vendor' (needs network or a warm module cache)"
  "$GO" mod vendor
fi

DIST="dist"
BUILD="build"
rm -rf "$BUILD"
mkdir -p "$DIST" "$BUILD"

ARCHES="${ARCHES:-amd64 arm64}"
HOST_OS="$("$GO" env GOHOSTOS)"
HOST_ARCH="$("$GO" env GOHOSTARCH)"

for arch in $ARCHES; do
  echo
  echo "=== linux/$arch ==="
  stage="$BUILD/stage-linux-$arch"
  mkdir -p "$stage/bin" "$stage/scripts" "$stage/systemd"

  # Server: pure Go, static, no cgo.
  (
    export CGO_ENABLED=0 GOOS=linux GOARCH="$arch"
    "$GO" build -mod=vendor -trimpath -ldflags="-s -w" -o "$stage/bin/audiodrop-server" ./cmd/audiodrop-server
  )
  echo "built bin/audiodrop-server ($(wc -c < "$stage/bin/audiodrop-server" | tr -d ' ') bytes)"

  # Scripts, units, docs.
  cp deploy/install.sh deploy/uninstall.sh "$stage/scripts/"
  chmod 755 "$stage/scripts/install.sh" "$stage/scripts/uninstall.sh"
  cp deploy/audiodrop-server.service "$stage/systemd/"
  cp deploy/README.txt deploy/THIRD-PARTY-NOTICES.txt "$stage/"

  # Agent: cgo + libopus, same-arch Linux hosts only.
  agent_built=0
  if [ "$HOST_OS" = "linux" ] && [ "$HOST_ARCH" = "$arch" ] && [ "${SKIP_AGENT:-0}" != "1" ] \
     && command -v pkg-config >/dev/null 2>&1 && pkg-config --exists opus 2>/dev/null; then
    (
      export CGO_ENABLED=1 GOOS=linux GOARCH="$arch"
      "$GO" build -mod=vendor -trimpath -ldflags="-s -w" -o "$stage/bin/audiodrop-agent" ./cmd/audiodrop-agent
    )
    agent_built=1
    cp deploy/audiodrop-agent.service "$stage/systemd/"
    echo "built bin/audiodrop-agent ($(wc -c < "$stage/bin/audiodrop-agent" | tr -d ' ') bytes)"
  fi
  if [ "$agent_built" -eq 0 ]; then
    echo "skipping audiodrop-agent for linux/$arch (needs a Linux $arch host with cgo, pkg-config and libopus: pkg-config --exists opus)"
  fi

  out="$DIST/AudioDrop-server-linux-$arch.zip"
  "$GO" run -mod=vendor ./tools/pack -root "$stage" -out "$out"
done

echo
echo "Build complete. Packages in $(pwd)/$DIST:"
ls -l "$DIST"/AudioDrop-server-linux-*.zip
