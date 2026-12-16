#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SIDECAR_DIR="${ROOT_DIR}/director-sidecar"

if ! command -v nvidia-smi >/dev/null 2>&1; then
  echo "[FAIL] nvidia-smi not found. Run this script on the Proxmox CUDA host (Quadro T1000)." >&2
  exit 1
fi

PYTHON_BIN="${SIDECAR_DIR}/.venv/bin/python"
if [[ ! -x "$PYTHON_BIN" ]]; then
  PYTHON_BIN="python3"
fi

echo "[Phase 0.4] Running CUDA STT smoke benchmark using ${PYTHON_BIN}..."
PYTHONPATH="${SIDECAR_DIR}/src" "$PYTHON_BIN" -m sigma_director.smoke_stt "$@"
