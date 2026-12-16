#!/usr/bin/env bash
# M0 spike harness. Always uses a FRESH profile (avoids singleton-lock modal hang
# after pkill -9). Seed carries MacroSecurityLevel=0 + a Standard.Module1 macro.
# The Java macro (Spike) is deployed to the SHARED Scripts dir, not the profile.
set -u
SP=/workspace/lo-mcp-server/spike
LOJ=/usr/lib/libreoffice/program/classes
DISP=:99

ensure_xvfb(){ pgrep -x Xvfb >/dev/null && return; Xvfb :99 -screen 0 1024x768x24 >/tmp/spike-xvfb.log 2>&1 & sleep 2; }

build_jar(){
  rm -rf "$SP/classes"; mkdir -p "$SP/classes"
  /usr/lib/jvm/java-21-openjdk/bin/javac --release 17 -classpath "$LOJ/libreoffice.jar" -d "$SP/classes" "$SP/src/Spike.java" || return 1
  ( cd "$SP/classes" && /usr/lib/jvm/java-21-openjdk/bin/jar cf "$SP/build/spike.jar" com ) || return 1
  install -d /usr/lib/libreoffice/share/Scripts/java/Spike
  cp "$SP/build/spike.jar" /usr/lib/libreoffice/share/Scripts/java/Spike/
  cat > /usr/lib/libreoffice/share/Scripts/java/Spike/parcel-descriptor.xml <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<parcel language="Java" xmlns:parcel="scripting.dtd">
  <script language="Java">
    <locale lang="en"><displayname value="Spike.start"/><description>start</description></locale>
    <functionname value="com.haarer.spike.Spike.start"/><logicalname value="Spike.start"/>
    <languagedepprops><prop name="classpath" value="spike.jar"/></languagedepprops>
  </script>
</parcel>
XML
}

# seed a fresh profile into $1 with the given Basic Sub body ($2, plain BASIC source)
seed_profile(){
  local prof="$1"; local body="$2"
  rm -rf "$prof"; mkdir -p "$prof"
  timeout 30 soffice --headless --norestore --terminate_after_init -env:UserInstallation="file://$prof" >/dev/null 2>&1 || true   # generate base, then exit
  python3 - "$prof/user/registrymodifications.xcu" <<'PY'
import sys; p=sys.argv[1]; s=open(p,encoding='utf-8').read()
it='<item oor:path="/org.openoffice.Office.Common/Misc"><prop oor:name="MacroSecurityLevel" oor:op="fuse"><value>0</value></prop></item>'
if 'MacroSecurityLevel' not in s and '</oor:items>' in s:
    open(p,'w',encoding='utf-8').write(s.replace('</oor:items>', it+'</oor:items>'))
PY
  local bl="$prof/user/basic/Standard"; rm -rf "$bl"; install -d "$bl"
  printf '%s\n' \
   '<?xml version="1.0" encoding="UTF-8"?>' \
   '<!DOCTYPE library:library PUBLIC "-//OpenOffice.org//DTD OfficeDocument 1.0//EN" "library.dtd">' \
   '<library:library xmlns:library="http://openoffice.org/2000/library" library:name="Standard" library:readonly="false" library:passwordprotected="false">' \
   ' <library:element library:name="Module1"/>' \
   '</library:library>' > "$bl/script.xlb"
  # embed BASIC body, XML-escaping < > &
  python3 - "$bl/Module1.xba" "$body" <<'PY'
import sys,html
out, body = sys.argv[1], sys.argv[2]
open(out,'w',encoding='utf-8').write(
 '<?xml version="1.0" encoding="UTF-8"?>\n'
 '<!DOCTYPE script:module PUBLIC "-//OpenOffice.org//DTD OfficeDocument 1.0//EN" "module.dtd">\n'
 '<script:module xmlns:script="http://openoffice.org/2000/script" script:name="Module1" script:language="StarBasic">\n'
 + body + '\n</script:module>\n')
PY
  printf '%s\n' \
   '<?xml version="1.0" encoding="UTF-8"?>' \
   '<!DOCTYPE library:libraries PUBLIC "-//OpenOffice.org//DTD OfficeDocument 1.0//EN" "libraries.dtd">' \
   '<library:libraries xmlns:library="http://openoffice.org/2000/library" xmlns:xlink="http://www.w3.org/1999/xlink">' \
   ' <library:library library:name="Standard" xlink:href="$(USER)/basic/Standard/script.xlb/" xlink:type="simple" library:link="false"/>' \
   '</library:libraries>' > "$prof/user/basic/script.xlc"
}

# launch dispatching macro:///Standard.Module1.Go in a FRESH profile; wait until predicate file exists
run_macro(){
  local prof="$1"; local predicate="$2"; local secs="${3:-25}"
  rm -f "$predicate"
  ensure_xvfb
  DISPLAY=$DISP setsid soffice --norestore --nofirststartwizard -env:UserInstallation="file://$prof" \
     "macro:///Standard.Module1.Go" > "$prof/run.log" 2>&1 &
  for i in $(seq 1 "$secs"); do [ -f "$predicate" ] && { echo "predicate-hit after ${i}s"; return 0; }; sleep 1; done
  echo "predicate-MISS after ${secs}s"; return 1
}
