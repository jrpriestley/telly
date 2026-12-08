#!/usr/bin/env bash
# Builds the telly TV app and puts it on homehub, where each TV finds it at its next
# start and offers to install it. Bump versionCode in telly/build.gradle.kts first.
set -euo pipefail
cd "$(dirname "$0")"
JAVA_HOME=$(ls -d ~/opt/jdk-17*) ./gradlew -q :telly:testReleaseUnitTest :telly:assembleRelease
code=$(sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p' telly/build.gradle.kts)
name=$(sed -n 's/^ *versionName = "\(.*\)"$/\1/p' telly/build.gradle.kts)
dir=/var/lib/telly/app
sudo install -d "$dir"
sudo install -m 644 telly/build.nosync/outputs/apk/release/telly-release.apk "$dir/telly.apk.new"
sudo mv "$dir/telly.apk.new" "$dir/telly.apk"
printf '{"code": %s, "name": "%s"}\n' "$code" "$name" | sudo tee "$dir/version.json" >/dev/null
echo "published telly $name ($code)"
