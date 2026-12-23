#!/usr/bin/env bash
# AudioDrop Relay offline installer for Linux (systemd).
# Does not use the network: pass the public IP / DNS name explicitly with --host.
set -euo pipefail

DEFAULT_DIR="/opt/audiodrop"
CONFIG_DIR="/etc/audiodrop"
DATA_DIR="/var/lib/audiodrop"

usage() {
  cat <<'EOF'
Usage: sudo ./scripts/install.sh --host <public-ip-or-dns> [--host <more>] [--port 443] [--dir /opt/audiodrop]

Options:
  --host HOST   Public IP address and/or DNS name clients use to reach this server.
                Put into the server certificate SANs and the first value into
                server.json public_host. Repeatable. Required on first install.
  --port PORT   Public TCP port to listen on (default: 443).
  --dir DIR     Binary install directory (default: /opt/audiodrop).
  -h, --help    Show this help.

The installer:
  * checks root, systemd and that the TCP port is free;
  * creates the system user/group "audiodrop";
  * copies audiodrop-server (and audiodrop-agent when present) to DIR/bin;
  * creates /var/lib/audiodrop (0750, audiodrop:audiodrop);
  * runs "audiodrop-server init --dir /etc/audiodrop --host ... --port ..."
    (skipped when /etc/audiodrop/ca.key already exists);
  * installs and starts audiodrop-server.service. audiodrop-agent.service is
    installed when the agent binary is in the package but is NOT enabled.
No invite codes are generated automatically and nothing is downloaded.
EOF
}

HOSTS=()
PORT=443
INSTALL_DIR="$DEFAULT_DIR"

while [ $# -gt 0 ]; do
  case "$1" in
    --host)
      [ $# -ge 2 ] || { echo "error: --host requires a value" >&2; exit 2; }
      HOSTS+=("$2"); shift 2 ;;
    --host=*)
      HOSTS+=("${1#*=}"); shift ;;
    --port)
      [ $# -ge 2 ] || { echo "error: --port requires a value" >&2; exit 2; }
      PORT="$2"; shift 2 ;;
    --port=*)
      PORT="${1#*=}"; shift ;;
    --dir)
      [ $# -ge 2 ] || { echo "error: --dir requires a value" >&2; exit 2; }
      INSTALL_DIR="$2"; shift 2 ;;
    --dir=*)
      INSTALL_DIR="${1#*=}"; shift ;;
    -h|--help)
      usage; exit 0 ;;
    *)
      echo "error: unknown argument: $1" >&2
      usage >&2
      exit 2 ;;
  esac
done

if [ "${#HOSTS[@]}" -eq 0 ]; then
  echo "error: at least one --host <public-ip-or-dns> is required" >&2
  usage >&2
  exit 2
fi
case "$PORT" in
  ''|*[!0-9]*) echo "error: --port must be a number" >&2; exit 2 ;;
esac
if [ "$PORT" -lt 1 ] || [ "$PORT" -gt 65535 ]; then
  echo "error: --port must be between 1 and 65535" >&2
  exit 2
fi
if [ "$(id -u)" -ne 0 ]; then
  echo "error: must be run as root (use sudo)" >&2
  exit 1
fi
if ! command -v systemctl >/dev/null 2>&1 || [ ! -d /run/systemd/system ]; then
  echo "error: systemd is required (systemctl not found or systemd is not running)" >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PKG_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
if [ ! -f "$PKG_ROOT/bin/audiodrop-server" ] || [ ! -f "$PKG_ROOT/systemd/audiodrop-server.service" ]; then
  echo "error: package files not found under $PKG_ROOT (run install.sh from the unpacked zip: scripts/install.sh)" >&2
  exit 1
fi

# Port check without touching the network. If our service is already active we
# treat this run as an upgrade and skip the check.
port_in_use() {
  local port="$1"
  if command -v ss >/dev/null 2>&1; then
    ss -ltnH 2>/dev/null | awk '{print $4}' | grep -Eq "[:.]${port}\$"
    return $?
  fi
  if command -v netstat >/dev/null 2>&1; then
    netstat -ltn 2>/dev/null | awk 'NR>2 {print $4}' | grep -Eq "[:.]${port}\$"
    return $?
  fi
  return 1
}

UPGRADE=0
if systemctl is-active --quiet audiodrop-server 2>/dev/null; then
  UPGRADE=1
  echo "Existing audiodrop-server service is active; performing an upgrade."
fi
if [ "$UPGRADE" -eq 0 ]; then
  if command -v ss >/dev/null 2>&1 || command -v netstat >/dev/null 2>&1; then
    if port_in_use "$PORT"; then
      echo "error: TCP port $PORT is already in use by another process; choose a free port with --port <port>" >&2
      exit 1
    fi
  else
    echo "warning: neither ss nor netstat found; cannot check whether TCP port $PORT is free" >&2
  fi
fi

# System user and group.
if ! getent group audiodrop >/dev/null 2>&1; then
  groupadd --system audiodrop 2>/dev/null || groupadd -r audiodrop
fi
if ! id -u audiodrop >/dev/null 2>&1; then
  NOLOGIN="$(command -v nologin || true)"
  [ -n "$NOLOGIN" ] || NOLOGIN="/usr/sbin/nologin"
  useradd --system --gid audiodrop --home-dir "$DATA_DIR" --shell "$NOLOGIN" --no-create-home audiodrop 2>/dev/null \
    || useradd -r -g audiodrop -d "$DATA_DIR" -s "$NOLOGIN" -M audiodrop
fi

# Binaries.
install -d -m 0755 "$INSTALL_DIR" "$INSTALL_DIR/bin"
install -m 0755 "$PKG_ROOT/bin/audiodrop-server" "$INSTALL_DIR/bin/audiodrop-server"
AGENT_INSTALLED=0
if [ -f "$PKG_ROOT/bin/audiodrop-agent" ]; then
  install -m 0755 "$PKG_ROOT/bin/audiodrop-agent" "$INSTALL_DIR/bin/audiodrop-agent"
  AGENT_INSTALLED=1
fi

# Data directory must exist before the unit starts (ReadWritePaths).
install -d -o audiodrop -g audiodrop -m 0750 "$DATA_DIR"

# First-time certificate / token key / server.json initialization.
if [ -f "$CONFIG_DIR/ca.key" ]; then
  echo "Existing configuration found in $CONFIG_DIR; keeping CA, certificates and token.key."
else
  INIT_ARGS=(--dir "$CONFIG_DIR" --port "$PORT")
  for h in "${HOSTS[@]}"; do
    INIT_ARGS+=(--host "$h")
  done
  "$INSTALL_DIR/bin/audiodrop-server" init "${INIT_ARGS[@]}"
fi

# systemd units.
# Escape replacement-string metacharacters for sed's s#...#...#g delimiter so a custom
# --dir containing & # or \ cannot corrupt the substitution.
sed_escape() { printf '%s' "$1" | sed -e 's/[\\#&]/\\&/g'; }
INSTALL_DIR_ESC="$(sed_escape "$INSTALL_DIR")"
install -d -m 0755 /etc/systemd/system
sed "s#/opt/audiodrop#${INSTALL_DIR_ESC}#g" "$PKG_ROOT/systemd/audiodrop-server.service" > /etc/systemd/system/audiodrop-server.service
chmod 0644 /etc/systemd/system/audiodrop-server.service
if [ "$AGENT_INSTALLED" -eq 1 ] && [ -f "$PKG_ROOT/systemd/audiodrop-agent.service" ]; then
  sed "s#/opt/audiodrop#${INSTALL_DIR_ESC}#g" "$PKG_ROOT/systemd/audiodrop-agent.service" > /etc/systemd/system/audiodrop-agent.service
  chmod 0644 /etc/systemd/system/audiodrop-agent.service
fi

systemctl daemon-reload
systemctl enable audiodrop-server >/dev/null 2>&1 || systemctl enable audiodrop-server
systemctl restart audiodrop-server

# Wait briefly for the service to come up.
ACTIVE=0
for _ in 1 2 3 4 5 6 7 8 9 10; do
  if systemctl is-active --quiet audiodrop-server; then
    ACTIVE=1
    break
  fi
  sleep 0.5
done
if [ "$ACTIVE" -ne 1 ]; then
  echo "error: audiodrop-server did not become active; see: journalctl -u audiodrop-server -n 50" >&2
  exit 1
fi

# --port only feeds "init" on a first install. On an upgrade an existing server.json keeps its
# port; report what the server is really configured with instead of the command-line default.
PORT_SHOWN="$PORT"
if [ -f "$CONFIG_DIR/server.json" ]; then
  CONFIG_PORT="$(sed -n 's/.*"public_port"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$CONFIG_DIR/server.json" | head -n 1)"
  if [ -n "$CONFIG_PORT" ]; then
    PORT_SHOWN="$CONFIG_PORT"
    if [ "$CONFIG_PORT" != "$PORT" ]; then
      echo "warning: $CONFIG_DIR/server.json uses port $CONFIG_PORT; --port $PORT only applies to a first install (edit server.json + firewall yourself to change it)" >&2
    fi
  fi
fi
echo
echo "AudioDrop Relay server installed and running."
echo "  Service:   audiodrop-server (systemd)"
echo "  Config:    $CONFIG_DIR/server.json"
echo "  Binaries:  $INSTALL_DIR/bin/"
echo
echo "Check status:"
echo "  systemctl status audiodrop-server --no-pager"
echo "  journalctl -u audiodrop-server -n 50 --no-pager"
echo "  ss -ltn | grep :$PORT_SHOWN"
echo
echo "Open ONLY the TCP port $PORT_SHOWN in your firewall (examples, run as root):"
echo "  ufw:       ufw allow ${PORT_SHOWN}/tcp"
echo "  firewalld: firewall-cmd --permanent --add-port=${PORT_SHOWN}/tcp && firewall-cmd --reload"
echo "  nftables:  nft add rule inet filter input tcp dport ${PORT_SHOWN} accept"
echo
echo "Create an invite code for each client:"
echo "  $INSTALL_DIR/bin/audiodrop-server invite --dir $CONFIG_DIR --room home --id my-phone --pub --sub"
echo
if [ "$AGENT_INSTALLED" -eq 1 ]; then
  echo "audiodrop-agent is installed at $INSTALL_DIR/bin/audiodrop-agent but NOT enabled."
  echo "Configure $CONFIG_DIR/agent.json (see README.txt) and run:"
  echo "  systemctl enable --now audiodrop-agent"
  echo "  journalctl -u audiodrop-agent -f"
else
  echo "audiodrop-agent was not included in this package (build it on Linux with libopus)."
fi
