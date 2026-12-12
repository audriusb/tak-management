#!/bin/bash
# Build the TAK Onboard TAK Server plugin jar.
#
# Plain javac instead of Gradle: the plugin has no dependencies of its own,
# everything it uses (TAK plugin API, protobuf, slf4j, Jackson) is provided by
# TAK's plugin manager at runtime. libs/ holds those jars, copied from the TAK
# 5.8 server (BOOT-INF/lib of /opt/tak/takserver-pm.jar), compile-time only.
#
# Output: build/takonboard-server.jar -> /opt/tak/lib on the server.
set -euo pipefail
cd "$(dirname "$0")"

JAVA_HOME="${JAVA_HOME:-$HOME/jdk-21}"
CP=$(ls libs/*.jar | tr '\n' ':')

rm -rf build
mkdir -p build/classes
# --release 17: TAK 5.8 runs on Java 17.
"$JAVA_HOME/bin/javac" --release 17 -Xlint:all -Xlint:-processing \
  -cp "$CP" -d build/classes $(find src/main/java -name '*.java')
"$JAVA_HOME/bin/jar" --create --file build/takonboard-server.jar \
  -C build/classes .
ls -la build/takonboard-server.jar
