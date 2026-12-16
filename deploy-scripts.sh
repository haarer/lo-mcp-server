#!/usr/bin/env bash
# lo-mcp-server deploy-scripts — scripts-only hot deploy. Copies ./scripts/**.groovy
# into the ALREADY-DEPLOYED .oxt scripts dir (the shared extension cache) so the
# server's 2s hot-reload poller re-scans and swaps the tool set live — no repackage,
# no restart, MCP sessions survive (cameo's proven pattern, R7/R8).
#
# Requires the extension to be installed (./install.sh) and LibreOffice running.
set -euo pipefail
cd "$(dirname "$0")"

# Locate the deployed scripts dir (the shared cache keeps a permanent .tmp_ dir).
# Preference: 1) explicit arg, 2) the path the running server logged ("scripts=…"),
# 3) glob the shared uno_packages cache for our oxt.
DEST="${1:-}"

if [[ -z "$DEST" ]]; then
  # Newest BootJob/ready log line that names a scripts dir under our oxt cache.
  LOG="${LO_MCP_LOG:-$HOME/.config/com.lo.mcpserver/lo-mcp.log}"
  if [[ -f "$LOG" ]]; then
    DEST=$(grep -oE 'scripts=[^ ]+/lo-mcp-server-0\.1\.0\.oxt/scripts' "$LOG" | tail -1 | cut -d= -f2 || true)
  fi
fi

if [[ -z "$DEST" || ! -d "$DEST" ]]; then
  # Fall back to globbing the shared cache; newest first so repeated installs
  # (each leaves a .tmp_ dir) can't make us edit a stale copy.
  DEST=$(find /usr/lib/libreoffice/share/uno_packages/cache/uno_packages \
        -maxdepth 3 -type d -path '*/lo-mcp-server-0.1.0.oxt/scripts' -printf '%T@ %p\n' 2>/dev/null \
        | sort -nr | head -1 | cut -d' ' -f2- || true)
fi

[[ -n "$DEST" && -d "$DEST" ]] || {
  echo "Could not find a deployed scripts dir." >&2
  echo "Install first (./install.sh) and start soffice, or pass the dir explicitly:" >&2
  echo "  $0 /usr/lib/libreoffice/share/uno_packages/cache/uno_packages/<x>.tmp_/lo-mcp-server-0.1.0.oxt/scripts" >&2
  exit 1
}

echo "deploying scripts → $DEST"
# Mirror the repo scripts/ tree (family subdirs) into the deployed cache, clearing
# first so a removed/renamed script cannot linger as a live tool.
find "$DEST" -mindepth 1 -maxdepth 1 -type d -exec rm -rf {} + 2>/dev/null || true
(cd scripts && find . -name '*.groovy' -print) | while read -r f; do
  mkdir -p "$DEST/$(dirname "$f")"
  cp "scripts/$f" "$DEST/$f"
done
echo "done — the running server hot-reloads within ~2s (watch for 'Reloaded scripts: N tools')."
