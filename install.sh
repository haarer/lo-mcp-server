#!/usr/bin/env bash
# lo-mcp-server install — build (unless --no-build) and deploy the .oxt into the
# LibreOffice SYSTEM (shared) extension context, so it auto-boots (Jobs OnStartApp)
# for every profile, headless or GUI. Root requires --shared (the shared cache is
# what a --headless UserInstallation profile loads); run with no live soffice.
set -euo pipefail
cd "$(dirname "$0")"

OXT="build/libs/lo-mcp-server-0.1.0.oxt"

if [[ "${1:-}" != "--no-build" ]]; then
  echo "building…"
  ./build.sh
fi

[[ -f "$OXT" ]] || { echo "missing $OXT (run ./build.sh)"; exit 1; }

# unopkg needs a settled extension manager: bail only on a LIVE soffice.
# Zombies (reaped-but-listed after pkill -9) hold nothing open, so ignore them.
live=0
for p in $(pgrep -x soffice.bin 2>/dev/null); do
  st=$(ps -o stat= -p "$p" 2>/dev/null | tr -d ' ')
  [[ -n "$st" && "${st:0:1}" != Z ]] && live=$((live+1))
done
if (( live > 0 )); then
  echo "WARNING: $live live soffice.bin running; unopkg may stage a bad copy. Close it and re-run." >&2
  exit 1
fi

echo "deploying $OXT (shared)…"
unopkg add --shared -f "$OXT"

echo
echo "Installed. Extension ids:"
unopkg list --shared | sed 's/^/  /'

echo
echo "Start LibreOffice headless (auto-boots the MCP server on port 18765):"
echo "  soffice --headless --norestore --nofirststartwizard -env:UserInstallation=file:///tmp/lo-mcp-profile"
echo
echo "The MCP server writes/reads its bearer token under:"
echo "  \$XDG_CONFIG_HOME/com.lo.mcpserver/.token   (default ~/.config/com.lo.mcpserver/.token)"
echo "Status page (in the running instance's browser): http://127.0.0.1:18765/admin"
echo "MCP endpoint: http://127.0.0.1:18765/mcp  (Authorization: Bearer <token>)"
