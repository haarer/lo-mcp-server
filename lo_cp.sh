#!/usr/bin/env bash
# Echo the colon-joined UNO API jar classpath for this host's LibreOffice.
# Arch ships one merged libreoffice.jar; Debian/Ubuntu ship split jars
# (unoil, ridl, jurt, juh, java_uno) somewhere under the LO tree. Resolve
# whatever exists; error loudly if the UNO API cannot be found.
set -euo pipefail
BASE="${LIBREOFFICE_DIR:-/usr/lib/libreoffice}"
DIR="$BASE/program/classes"

# 1) merged jar (Arch and some distros)
if [[ -f "$DIR/libreoffice.jar" ]]; then
  echo "$DIR/libreoffice.jar"
  exit 0
fi

# 2) split jars — Debian/Ubuntu install the UNO runtime (unoil, ridl, jurt, juh,
#    java_uno) under one of these roots. Search the program/classes dir first,
#    then the jar roots, by base name.
ROOTS=("$BASE" /usr/share/java /usr/share/java/libreoffice)
if [[ -n "${LO_EXTRA_SEARCH:-}" ]]; then ROOTS+=($LO_EXTRA_SEARCH); fi
find_jar() {  # $1 = exact base name
  local name="$1" hit r
  if [[ -f "$DIR/$name.jar" ]]; then echo "$DIR/$name.jar"; return 0; fi
  for r in "${ROOTS[@]}"; do
    [[ -d "$r" ]] || continue
    hit=$(find "$r" -name "$name.jar" -type f 2>/dev/null | head -1)
    [[ -n "$hit" ]] && { echo "$hit"; return 0; }
  done
  return 1
}

out=()
missing=()
for n in unoil ridl jurt juh java_uno; do
  if p=$(find_jar "$n"); then out+=("$p"); else missing+=("$n"); fi
done

if [[ ${#out[@]} -eq 0 ]]; then
  {
    echo "Could not find LibreOffice UNO API jars under $BASE."
    echo "Install the Java integration, e.g. (Debian/Ubuntu): apt-get install -y libreoffice libreoffice-java-common"
    [[ ${#missing[@]} -gt 0 ]] && echo "missing: ${missing[*]}"
  } >&2
  exit 3
fi
[[ ${#missing[@]} -gt 0 ]] && echo "lo_cp: warning, missing UNO jars: ${missing[*]}" >&2
IFS=:; echo "${out[*]}"
