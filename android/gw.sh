#!/usr/bin/env bash
# Project-local Gradle launcher: sets JAVA_HOME / ANDROID_HOME for this process only.
# Usage: ./gw.sh :engine:test   |   ./gw.sh :app:assembleDebug
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd -W 2>/dev/null || pwd)"
TC="C:/Users/jimmy/field_visit_tracker/.toolchain"
export JAVA_HOME="$TC/jdk"
export ANDROID_HOME="$TC/sdk"
export ANDROID_SDK_ROOT="$TC/sdk"
export GRADLE_USER_HOME="$TC/gradle-home"
export PATH="$TC/jdk/bin:$PATH"
cd "$HERE"
exec "$TC/gradle/bin/gradle" --no-daemon --console=plain -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8" "$@"
