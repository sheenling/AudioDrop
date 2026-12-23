#!/usr/bin/env bash
# AudioDrop Relay uninstaller (Linux / systemd).
# Removes the systemd units and /opt/audiodrop. Keeps /etc/audiodrop
# (certificates, token key, config) and /var/lib/audiodrop (recordings) unless
# --purge is given. Safe to run multiple times.
set -euo pipefail

DEFAULT_DIR="/opt/audiodrop"
CONFIG_DIR="/etc/audiodrop"
DATA_DIR="/var/lib/audiodrop"

usage() {
  cat <<'EOF'
Usage: sudo ./scripts/uninstall.sh [--purge] [--dir /opt/audiodrop]

Options:
  --purge   Also delete /etc/audiodrop (CA, certificates, token key, config),
            /var/lib/audiodrop (recordings) and the "audiodrop" system user
            and group.
  --dir DIR Binary install directory to remove (default: /opt/audiodrop; pass the
            same value as the install.sh --dir of that install).
  -h, --help  Show this help.

Without --purge only the systemd units and the install directory (default
/opt/audiodrop) are removed.
EOF
}

PURGE=0
INSTALL_DIR="$DEFAULT_DIR"
while [ $# -gt 0 ]; do
  case "$1" in
    --purge) PURGE=1; shift ;;
    --dir)
      [ $# -ge 2 ] || { echo "error: --dir requires a value" >&2; exit 2; }
      INSTALL_DIR="$2"; shift 2 ;;
    --dir=*)
      INSTALL_DIR="${1#*=}"; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done
if [ -z "$INSTALL_DIR" ]; then
  echo "error: --dir must not be empty" >&2
  exit 2
fi

if [ "$(id -u)" -ne 0 ]; then
  echo "error: must be run as root (use sudo)" >&2
  exit 1
fi

if command -v systemctl >/dev/null 2>&1; then
  systemctl disable --now audiodrop-agent >/dev/null 2>&1 || true
  systemctl disable --now audiodrop-server >/dev/null 2>&1 || true
fi

rm -f /etc/systemd/system/audiodrop-server.service /etc/systemd/system/audiodrop-agent.service

if command -v systemctl >/dev/null 2>&1; then
  systemctl daemon-reload >/dev/null 2>&1 || true
  systemctl reset-failed audiodrop-server.service >/dev/null 2>&1 || true
  systemctl reset-failed audiodrop-agent.service >/dev/null 2>&1 || true
fi

rm -rf "$INSTALL_DIR"

echo "Removed systemd units and $INSTALL_DIR."
if [ "$PURGE" -eq 1 ]; then
  rm -rf "$CONFIG_DIR" "$DATA_DIR"
  if id -u audiodrop >/dev/null 2>&1; then
    userdel audiodrop >/dev/null 2>&1 || true
  fi
  if getent group audiodrop >/dev/null 2>&1; then
    groupdel audiodrop >/dev/null 2>&1 || true
  fi
  echo "Purged $CONFIG_DIR, $DATA_DIR and the audiodrop user/group."
else
  echo "Kept $CONFIG_DIR (certificates, token key, server.json, agent.json) and $DATA_DIR (recordings)."
  echo "Re-run with --purge to delete them as well."
fi
