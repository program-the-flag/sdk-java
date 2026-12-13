#!/bin/sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
java=java
if [ -n "${JAVA_HOME:-}" ]; then java="$JAVA_HOME/bin/java"; fi
if [ "$#" -ge 1 ] && [ "$1" = play ]; then
    exec "$java" "$root/scripts/Play.java" "$root" "$@"
fi
if [ "$#" -eq 1 ] && [ "$1" = practice-match ]; then
    "$java" -classpath "$root/gradle/wrapper/gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain -q -p "$root" installDist
    exec "$root/build/install/ptf-practice-match/bin/ptf-practice-match"
fi
exec "$java" -classpath "$root/gradle/wrapper/gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain "$@"
