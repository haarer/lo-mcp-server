#!/usr/bin/env bash
# lo-mcp-server validation suite (M4). Runs the offline surface gate (no LO
# needed, catches silent script drops / schema drift) then the live pytest
# suite against a real headless LibreOffice.
#
#   ./test/run.sh              build + offline gate + live pytest (all)
#   ./test/run.sh offline      offline gate only
#   ./test/run.sh live         live pytest only (assumes .oxt already built)
#
# Prereqs: LibreOffice installed (soffice/unopkg), vendored Groovy/Jackson,
# a JDK. The live suite launches headless soffice itself; it needs no X server.
set -uo pipefail
cd "$(dirname "$0")/.."
ROOT="$PWD"

JDK="${JDK:-/usr/lib/jvm/java-27-openjdk}"
LO_JAR=/usr/lib/libreoffice/program/classes/libreoffice.jar
V=vendor
CP="build/classes:$V/groovy-5.0.0.jar:$V/jackson-databind-2.21.2.jar:$V/jackson-core-2.21.2.jar:$V/jackson-annotations-2.21.jar:$LO_JAR"
MODE="${1:-all}"

PY="$ROOT/test/.venv/bin/python"
[[ -x "$PY" ]] || { echo "missing test/.venv (python3 -m venv test/.venv && test/.venv/bin/pip install pytest)"; exit 2; }

offline_gate() {
  local FULLCP="$ROOT/build/classes:$ROOT/$V/groovy-5.0.0.jar:$ROOT/$V/jackson-databind-2.21.2.jar:$ROOT/$V/jackson-core-2.21.2.jar:$ROOT/$V/jackson-annotations-2.21.jar:$LO_JAR"
  echo "== offline core (OfflineTest, Java core: scanner+schema+jsonrpc, DirectMarshaller) =="
  "$JDK/bin/java" -cp "$FULLCP" groovy.ui.GroovyMain test/com/haarer/lomcp/test/OfflineTest.groovy scripts 2>/dev/null | tail -1 || return 1
  echo "== offline surface gate (full Groovy surface parses+discovers, no LO) =="
  "$JDK/bin/java" -cp "$FULLCP" groovy.ui.GroovyMain test/com/haarer/lomcp/test/SurfaceGate.groovy scripts 2>/dev/null | tail -1 || return 1
}

if [[ "$MODE" == all ]]; then
  ./build.sh >/tmp/lo-build.log 2>&1 && echo "build: ok" || { echo "build FAILED"; tail -8 /tmp/lo-build.log; exit 1; }
fi

if [[ "$MODE" == all || "$MODE" == offline ]]; then
  offline_gate || exit 1
fi

if [[ "$MODE" == all || "$MODE" == live ]]; then
  echo "== live pytest (headless LibreOffice) =="
  # one live instance + one watchdog instance; no Xvfb needed (AsyncCallback
  # pumps in --headless — see M0 findings).
  "$PY" -m pytest test -q -s
  exit $?
fi
