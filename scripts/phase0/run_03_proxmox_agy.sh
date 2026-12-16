#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SIDECAR_DIR="${ROOT_DIR}/director-sidecar"

if ! command -v agy >/dev/null 2>&1; then
  echo "[FAIL] 'agy' CLI not found on PATH. Run this script on the Proxmox host." >&2
  exit 1
fi

if ! command -v dbus-run-session >/dev/null 2>&1 || ! command -v gnome-keyring-daemon >/dev/null 2>&1; then
  echo "[FAIL] dbus-run-session and gnome-keyring-daemon are required for headless Linux keyring auth." >&2
  exit 1
fi

echo "[Phase 0.3] Running headless agy smoke test inside dbus-run-session + unlocked gnome-keyring..."
dbus-run-session -- /bin/bash -euo pipefail -c "
  eval \"\$(printf '\\n' | gnome-keyring-daemon --unlock --components=secrets 2>/dev/null || true)\"
  export \$(gnome-keyring-daemon --start --components=secrets 2>/dev/null || true)
  PYTHONPATH='${SIDECAR_DIR}/src' python3 -m sigma_director.smoke_agy \"\$@\"
" -- "$@"
