#!/usr/bin/env bash
# Portable, project-local Android build toolchain. No PATH/registry/global env changes.
# Delete .toolchain/ to remove everything.
set -euo pipefail
ROOT="C:/Users/jimmy/field_visit_tracker"
TC="$ROOT/.toolchain"
mkdir -p "$TC/dl" "$TC/sdk"
cd "$TC/dl"

fetch() { # url out
  if [ ! -s "$2" ]; then curl -fL --retry 3 -o "$2.part" "$1" && mv "$2.part" "$2"; fi
}

fetch "https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse" jdk17.zip
fetch "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip" cmdline.zip
fetch "https://services.gradle.org/distributions/gradle-8.7-bin.zip" gradle.zip

sha256sum jdk17.zip cmdline.zip gradle.zip > "$TC/dl/SHA256SUMS.txt"

[ -d "$TC/jdk" ] || { unzip -q jdk17.zip -d "$TC/jdk_tmp"; mv "$TC"/jdk_tmp/jdk-17* "$TC/jdk"; rmdir "$TC/jdk_tmp"; }
[ -d "$TC/gradle" ] || { unzip -q gradle.zip -d "$TC/gradle_tmp"; mv "$TC"/gradle_tmp/gradle-8.7 "$TC/gradle"; rmdir "$TC/gradle_tmp"; }
[ -d "$TC/sdk/cmdline-tools/latest" ] || { mkdir -p "$TC/sdk/cmdline-tools"; unzip -q cmdline.zip -d "$TC/sdk/cmdline-tools"; mv "$TC/sdk/cmdline-tools/cmdline-tools" "$TC/sdk/cmdline-tools/latest"; }

export JAVA_HOME="$TC/jdk"
export PATH="$TC/jdk/bin:$PATH"
"$TC/jdk/bin/java" -version
yes | "$TC/sdk/cmdline-tools/latest/bin/sdkmanager.bat" --sdk_root="$TC/sdk" --licenses > "$TC/dl/licenses.log" 2>&1 || true
"$TC/sdk/cmdline-tools/latest/bin/sdkmanager.bat" --sdk_root="$TC/sdk" "platform-tools" "platforms;android-34" "build-tools;34.0.0" > "$TC/dl/sdkmanager.log" 2>&1
ls "$TC/sdk"
echo TOOLCHAIN_OK
