#!/usr/bin/env bash
# lo-mcp-server build — plain javac/jar/zip, no Gradle plugins, no network needed
# at build time. Vendored Groovy 5.0.0 + Jackson 2.21 (vendor/) are unpacked into
# a fat jar for a self-contained, reproducible build; LO's ODK jar is compileOnly
# (provided by LibreOffice at runtime). (The build box does have internet, but we
# pin deps in vendor/ so builds don't drift against upstream.)
set -euo pipefail
cd "$(dirname "$0")"

JDK="${JDK:-/usr/lib/jvm/java-27-openjdk}"
JAVAC="$JDK/bin/javac"; JAR="$JDK/bin/jar"
# Hosts without the Arch JDK path (CI): fall back to javac/jar on PATH.
if [[ ! -x "$JAVAC" ]]; then JAVAC=javac; JAR=jar; fi
V=vendor
LO_CP="${LO_CP:-$(./lo_cp.sh)}"   # merged (Arch) or split (Debian/Ubuntu) UNO jars
CP="$LO_CP:$V/groovy-5.0.0.jar:$V/jackson-databind-2.21.2.jar:$V/jackson-core-2.21.2.jar:$V/jackson-annotations-2.21.jar"
# Version: env VERSION (CI passes the tag, e.g. v0.2.0), else pinned default.
VER="${VERSION:-0.1.0}"; VER="${VER#v}"

rm -rf build/classes build/jar build/libs
mkdir -p build/classes build/jar build/libs

echo "compile…"
find src -name '*.java' > build/sources.txt
"$JAVAC" --release 17 -cp "$CP" -d build/classes @build/sources.txt

echo "fat jar…"
cp -r build/classes/* build/jar/
for j in "$V/groovy-5.0.0.jar" "$V/jackson-databind-2.21.2.jar" "$V/jackson-core-2.21.2.jar" "$V/jackson-annotations-2.21.jar"; do
  (cd build/jar && "$JAR" xf "../../$j")   # unpack each dep
done
rm -rf build/jar/META-INF/*.SF build/jar/META-INF/*.DSA build/jar/META-INF/*.RSA 2>/dev/null || true
printf 'Manifest-Version: 1.0\nRegistrationClassName: com.haarer.lomcp.BootJob\nUNO-Type-Path: lo-mcp-core.jar\nImplementation-Version: %s\n' "$VER" > build/reg.mf
"$JAR" cfm build/libs/lo-mcp-core.jar build/reg.mf -C build/jar .

echo "oxt…"
rm -rf build/oxt && mkdir -p build/oxt/META-INF
cp build/libs/lo-mcp-core.jar build/oxt/
cp package/lo-mcp.components build/oxt/
cp package/jobs.xcu build/oxt/
cp package/Addons.xcu build/oxt/
cp package/ProtocolHandler.xcu build/oxt/
cp package/description.xml build/oxt/description.xml
sed -i "s#<version value=\"[^\"]*\"#<version value=\"$VER\"#" build/oxt/description.xml
cp package/manifest.xml build/oxt/META-INF/manifest.xml
cp -r scripts build/oxt/scripts
( cd build/oxt && zip -X -q -r ../libs/lo-mcp-server-$VER.oxt META-INF lo-mcp.components jobs.xcu Addons.xcu ProtocolHandler.xcu description.xml lo-mcp-core.jar scripts )

echo "built:"
ls -la build/libs/
