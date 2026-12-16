#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT_DIR"

OS_NAME="$(uname -s)"
ARCH_NAME="$(uname -m)"
echo "[Phase 0.2] Host OS=${OS_NAME} Arch=${ARCH_NAME}"
if [[ "$OS_NAME" != "Darwin" ]]; then
  echo "[FAIL] scripts/phase0/run_02_macos.sh must run on Apple Silicon macOS (Darwin)." >&2
  exit 1
fi
if [[ "$ARCH_NAME" != "arm64" ]]; then
  echo "[WARN] Expected Apple Silicon arm64, found ${ARCH_NAME}."
fi

if ! java -version 2>&1 | grep -qE '"25(\.|")'; then
  echo "[FAIL] Java 25 is required on PATH or JAVA_HOME for FFM DisplayServices smoke test." >&2
  exit 1
fi

echo "[Phase 0.2] Running standalone Java 25 FFM native smoke test..."
java --enable-native-access=ALL-UNNAMED tools/phase0/macos/MacNativeSmokeTest.java "$@"

echo ""
echo "[Phase 0.2] Next in-game MacBook verification (with Sodium + Iris installed in run/mods):"
echo "  1) Launch client: ./gradlew runClient --no-daemon"
echo "  2) Confirm zero OS permission popups and zero 'Script Editor' prompts."
echo "  3) Run /so_smoke mac and confirm brightness dips/restores and volume dips downward only."
echo "  4) Enable a Sodium + Iris shaderpack, run /so_smoke shader post, then /so_smoke shader off."
echo "  5) Press F9 ('Reset Display & Audio Calibration') to verify immediate panic restore."
