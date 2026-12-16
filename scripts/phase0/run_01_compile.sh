#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT_DIR"

echo "[Phase 0.1] Checking Java version (Java 25 required)..."
JAVA_VER="$(java -version 2>&1 | head -n 1)"
echo "  $JAVA_VER"
if ! java -version 2>&1 | grep -qE '"25(\.|")'; then
  echo "[WARN] Active 'java' on PATH is not JDK 25. Ensure JAVA_HOME points to JDK 25 or Gradle toolchain can locate JDK 25."
fi

echo "[Phase 0.1] Building Fabric 26.3 mod (Loom 1.17.21 + Gradle 9.6.0)..."
./gradlew build --no-daemon

JAR_PATH="$(ls -1 build/libs/sigma-optimisation-*.jar | grep -v -- '-sources\.jar$' | head -n 1 || true)"
echo "[Phase 0.1] PASS: Built artifact -> ${JAR_PATH}"
echo ""
echo "Next manual launch checks:"
echo "  1) Client launch (macOS/desktop): ./gradlew runClient --no-daemon"
echo "     In-game Phase 0 commands (enabled via -Dsigma.phase0=true):"
echo "       /so_smoke audio sawtooth"
echo "       /so_smoke audio mutation"
echo "       /so_smoke shader post   (then test /so_smoke shader hud and /so_smoke shader off)"
echo "       /so_smoke mac"
echo "  2) Server launch: ./gradlew runServer --no-daemon"
echo "     Verify SVC plugin logs '[SigmaOptimisation] Voice channel pipeline ready' and test:"
echo "       /sigma smoke svc status"
echo "       /sigma smoke svc tone"
