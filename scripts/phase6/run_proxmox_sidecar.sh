#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SIDECAR_DIR="${ROOT_DIR}/director-sidecar"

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

run_sidecar() {
  PYTHONPATH="${SIDECAR_DIR}/src" "$PYTHON_BIN" -m sigma_director.main "$@"
}

if command -v dbus-run-session >/dev/null 2>&1 && command -v gnome-keyring-daemon >/dev/null 2>&1; then
  echo "[SigmaDirector] Launching sidecar under dbus-run-session + unlocked gnome-keyring..."
  exec dbus-run-session -- /bin/bash -euo pipefail -c "
    eval \"\$(printf '\\n' | gnome-keyring-daemon --unlock --components=secrets 2>/dev/null || true)\"
    export \$(gnome-keyring-daemon --start --components=secrets 2>/dev/null || true)
    export LD_LIBRARY_PATH='${LD_LIBRARY_PATH:-}'
    PYTHONPATH='${SIDECAR_DIR}/src' '${PYTHON_BIN}' -m sigma_director.main \"\$@\"
  " -- "$@"
else
  echo "[WARN] dbus-run-session or gnome-keyring-daemon not found; launching directly." >&2
  run_sidecar "$@"
fi
