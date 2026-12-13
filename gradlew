#!/bin/sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
java=java
if [ -n "${JAVA_HOME:-}" ]; then java="$JAVA_HOME/bin/java"; fi
case "${1:-}" in
    play|practice|match|tournament) exec "$java" "$root/scripts/Play.java" "$root" "$@" ;;
esac
if [ "$#" -eq 1 ] && [ "$1" = practice-example ]; then
    "$java" -classpath "$root/gradle/wrapper/gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain -q -p "$root" installDist
    exec "$root/build/install/ptf-practice-example/bin/ptf-practice-example"
fi
exec "$java" -classpath "$root/gradle/wrapper/gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain "$@"
