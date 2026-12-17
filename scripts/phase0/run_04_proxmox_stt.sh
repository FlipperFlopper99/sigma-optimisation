#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SIDECAR_DIR="${ROOT_DIR}/director-sidecar"

if command -v nvidia-smi >/dev/null 2>&1; then
  if ! nvidia-smi -L >/dev/null 2>&1; then
    echo "[WARN] nvidia-smi returned non-zero (common inside Proxmox LXCs if host kernel driver differs from container NVML library). Continuing with CUDA runtime telemetry." >&2
  fi
elif [[ -e /dev/nvidia0 ]]; then
  echo "[WARN] nvidia-smi not found, but /dev/nvidia0 exists. Continuing on NVIDIA T400 host." >&2
else
  echo "[FAIL] Neither nvidia-smi nor /dev/nvidia0 found. Run this script on the Proxmox CUDA host (NVIDIA T400 4 GB)." >&2
  exit 1
fi

PYTHON_BIN="${SIDECAR_DIR}/.venv/bin/python"
if [[ ! -x "$PYTHON_BIN" ]]; then
  PYTHON_BIN="python3"
fi

NVIDIA_LIB_PATH="$(
  PYTHONPATH="${SIDECAR_DIR}/src" "$PYTHON_BIN" -c '
from sigma_director.smoke_stt import discover_nvidia_lib_dirs
print(":".join(str(p) for p in discover_nvidia_lib_dirs()))
' 2>/dev/null || true
)"

EXTRA_CUDA_LIBS=""
for candidate_dir in /usr/local/cuda-12/lib64 /usr/local/cuda/lib64; do
  if [[ -d "$candidate_dir" ]]; then
    EXTRA_CUDA_LIBS="${EXTRA_CUDA_LIBS:+${EXTRA_CUDA_LIBS}:}${candidate_dir}"
  fi
done

COMBINED_LIBS=""
for part in "$NVIDIA_LIB_PATH" "$EXTRA_CUDA_LIBS" "${LD_LIBRARY_PATH:-}"; do
  if [[ -n "$part" ]]; then
    COMBINED_LIBS="${COMBINED_LIBS:+${COMBINED_LIBS}:}${part}"
  fi
done
if [[ -n "$COMBINED_LIBS" ]]; then
  export LD_LIBRARY_PATH="$COMBINED_LIBS"
fi

HAS_CUBLAS12=0
IFS=':' read -ra LIB_DIRS <<< "${LD_LIBRARY_PATH:-}"
for d in "${LIB_DIRS[@]}"; do
  if [[ -f "${d}/libcublas.so.12" ]]; then
    HAS_CUBLAS12=1
    break
  fi
done
if [[ "$HAS_CUBLAS12" -eq 0 ]] && command -v ldconfig >/dev/null 2>&1; then
  if ldconfig -p 2>/dev/null | grep -q 'libcublas\.so\.12'; then
    HAS_CUBLAS12=1
  fi
fi
if [[ "$HAS_CUBLAS12" -eq 0 ]]; then
  echo "[WARN] libcublas.so.12 was not found in LD_LIBRARY_PATH or ldconfig." >&2
  echo "[WARN] If STT inference fails, install CUDA 12 wheels into the venv:" >&2
  echo "       ${PYTHON_BIN} -m pip install -e \"${SIDECAR_DIR}[stt,server]\"" >&2
fi

echo "[Phase 0.4] Running CUDA STT smoke benchmark using ${PYTHON_BIN}..."
PYTHONPATH="${SIDECAR_DIR}/src" "$PYTHON_BIN" -m sigma_director.smoke_stt "$@"
