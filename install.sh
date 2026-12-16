#!/usr/bin/env bash
# lo-mcp-server install — build (unless --no-build) and deploy the .oxt into the
# LibreOffice extension context.
#
#   ./install.sh              build + install SYSTEM-WIDE (shared; all profiles)
#   ./install.sh --user       build + install into the CURRENT USER's profile only
#   ./install.sh --no-build   skip the build (combine with either scope)
#
# Shared scope (default) registers the extension in the system context so every
# profile — including a fresh --headless UserInstallation one — auto-loads it;
# as root this is the scope a headless profile reads (unopkg requires --shared).
# User scope installs into ~/.config/libreoffice/*/user/uno_packages — to
# install for a specific desktop user, run this script as that user.
# Either scope auto-boots the server on LibreOffice start (Jobs OnStartApp).
# Run with no live soffice.
set -euo pipefail
cd "$(dirname "$0")"

OXT="build/libs/lo-mcp-server-0.1.0.oxt"

usage() {
  sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'
}

SCOPE=shared
BUILD=1
for a in "$@"; do
  case "$a" in
    --user)     SCOPE=user ;;
    --shared)   SCOPE=shared ;;
    --no-build) BUILD=0 ;;
    -h|--help)  usage; exit 0 ;;
    *) echo "unknown option: $a" >&2; echo; usage >&2; exit 2 ;;
  esac
done

if (( BUILD )); then
  echo "building…"
  ./build.sh
fi

[[ -f "$OXT" ]] || { echo "missing $OXT (run ./build.sh)"; exit 1; }

# User scope installs into the invoking user's LibreOffice profile; unopkg
# refuses a root user-scope add, so it must be run as the target desktop user.
if [[ "$SCOPE" == user ]] && (( EUID == 0 )); then
  echo "ERROR: --user installs into the current user's profile, but unopkg" >&2
  echo "       refuses user scope as root. Run as the desktop user instead:" >&2
  echo "         sudo -iu <user> -- $0 --user" >&2
  echo "       (or use the default --shared scope to install system-wide)." >&2
  exit 1
fi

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

if [[ "$SCOPE" == user ]]; then
  echo "deploying $OXT (user scope, home=$HOME)…"
  unopkg add -f "$OXT"
  list_cmd=(unopkg list)
else
  echo "deploying $OXT (shared)…"
  unopkg add --shared -f "$OXT"
  list_cmd=(unopkg list --shared)
fi

echo
echo "Installed (${SCOPE} scope). Extension ids:"
"${list_cmd[@]}" | sed 's/^/  /'

echo
echo "Start LibreOffice (auto-boots the MCP server on port 18765):"
echo "  soffice --headless --norestore --nofirststartwizard   # or just open LibreOffice"
echo
echo "The MCP server writes/reads its bearer token under:"
echo "  \$XDG_CONFIG_HOME/com.lo.mcpserver/.token   (default ~/.config/com.lo.mcpserver/.token)"
echo "Status page (in the running instance's browser): http://127.0.0.1:18765/admin"
echo "MCP endpoint: http://127.0.0.1:18765/mcp  (Authorization: Bearer <token>)"
