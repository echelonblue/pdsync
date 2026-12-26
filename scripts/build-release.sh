#!/bin/bash
# Builds the signed release APK. The key is fetched from Proton Pass and removed again afterwards.
set -euo pipefail
# Your own settings, not in the repository: PASS_CLI, PDSYNC_VAULT and PDSYNC_ITEM.
local_settings="$(dirname "$0")/signing.local"
if [ -f "$local_settings" ]; then . "$local_settings"; fi
pass="${PASS_CLI:-pass-cli}"
vault="${PDSYNC_VAULT:-Personal}"
title="${PDSYNC_ITEM:-PDSync release signing}"
# Recorded by Proton Pass when an access token is used instead of a login.
export PROTON_PASS_AGENT_REASON="${PROTON_PASS_AGENT_REASON:-PDSync release build}"
cd "$(dirname "$0")/.."

umask 077
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
field() { "$pass" item view --vault-name "$vault" --item-title "$title" --field "$1"; }
field keystore | base64 --decode > "$tmp/release.p12"
PDSYNC_KEY_PASSWORD="$(field password)"
export PDSYNC_KEY_PASSWORD
export PDSYNC_KEYSTORE="$tmp/release.p12"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home}"
# No daemon and no configuration cache: neither may keep the password after this script.
./gradlew --no-daemon --no-configuration-cache :sync:test :app:assembleRelease
echo "APK: app/build/outputs/apk/release/app-release.apk"
