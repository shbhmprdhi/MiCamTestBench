#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
jar=gradle/wrapper/gradle-wrapper.jar
echo "81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f  $jar" | sha256sum -c -
exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -classpath "$jar" org.gradle.wrapper.GradleWrapperMain "$@"
