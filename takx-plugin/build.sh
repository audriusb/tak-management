#!/usr/bin/env bash
# Build the TAK Onboard TAKX plugin jar.
#
#   ./build.sh            compile + package build/takonboard-takx-<ver>.jar
#   ./build.sh native     also rebuild the native tunnel libraries first
#   ./build.sh install    package and copy the jar into $TAKX_HOME/plugins
#
# Compiles against an installed TAKX (its jars are provided at runtime, so
# nothing of TAKX is packaged), like the TAKX SDK sample plugin does.
# Packaged into the jar:
#   - classes + icon
#   - lib/jna-*.jar            (Java <-> native bridge; not part of TAKX)
#   - native/<os-arch>/...     tunnel library per platform, from native/out
set -euo pipefail
cd "$(dirname "$0")"

TAKX_HOME=${TAKX_HOME:-/opt/TAKX}
JAVA_HOME=${JAVA_HOME:-$HOME/jdk-21}
VERSION=$(grep -oP 'VERSION = "\K[^"]+' src/main/java/com/takonboard/takx/TakOnboardAppPlugin.java)

[ "${1:-}" = native ] && native/build.sh

M=$TAKX_HOME/modules
CP=$(printf '%s:' \
    "$TAKX_HOME"/load/platform-*.jar \
    "$M"/gov/tak/kernel/main/takkernel-shared-*.jar \
    "$M"/gov/tak/kernel/main/takkernel-all-*.jar \
    "$M"/jcommoncommo/main/jcommoncommo-[0-9]*.jar \
    "$M"/org/slf4j/slf4j-api/main/slf4j-api-*.jar \
    "$M"/org/json/main/json-*.jar \
    "$M"/jakarta/inject/jakarta/inject-api/main/*.jar \
    "$M"/jakarta/annotation/jakarta/annotation-api/main/*.jar \
    "$M"/jakarta/enterprise/jakarta/enterprise/cdi-api/main/*.jar \
    libs/bundled/jna-[0-9]*.jar)

rm -rf build/classes build/jar
mkdir -p build/classes build/jar/lib build/jar/native
"$JAVA_HOME"/bin/javac --release 17 -encoding UTF-8 -Xlint:-options \
    -cp "$CP" -d build/classes $(find src/main/java -name '*.java')

cp -r build/classes/. build/jar/
cp -r src/main/resources/. build/jar/
cp libs/bundled/jna-[0-9]*.jar build/jar/lib/
for d in native/out/*/; do
    [ -d "$d" ] || continue
    p=$(basename "$d")
    mkdir -p "build/jar/native/$p"
    cp "$d"/*.so "$d"/*.dll "$d"/*.dylib "build/jar/native/$p/" 2>/dev/null || true
done

JAR=build/takonboard-takx-$VERSION.jar
rm -f "$JAR"
"$JAVA_HOME"/bin/jar --create --file "$JAR" -C build/jar .
ls -la "$JAR"
echo "native: $(ls build/jar/native | tr '\n' ' ')"

if [ "${1:-}" = install ]; then
    rm -f "$TAKX_HOME"/plugins/takonboard-takx-*.jar
    cp "$JAR" "$TAKX_HOME"/plugins/
    echo "installed into $TAKX_HOME/plugins"
fi
