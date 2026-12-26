#!/bin/bash
# Run once: makes the release signing key and stores it, with its password, in Proton Pass only.
set -euo pipefail
# Your own settings, not in the repository: PASS_CLI, PDSYNC_VAULT and PDSYNC_ITEM.
local_settings="$(dirname "$0")/signing.local"
if [ -f "$local_settings" ]; then . "$local_settings"; fi
pass="${PASS_CLI:-pass-cli}"
vault="${PDSYNC_VAULT:-Personal}"
title="${PDSYNC_ITEM:-PDSync release signing}"
# Recorded by Proton Pass when an access token is used instead of a login.
export PROTON_PASS_AGENT_REASON="${PROTON_PASS_AGENT_REASON:-PDSync release signing key}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home}"

umask 077
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# Never a second key under the same name: an installed app only takes updates signed with the first one.
"$pass" item list "$vault" --output json > "$tmp/items"
if grep -qF "\"$title\"" "$tmp/items"; then
    echo "'$title' already exists in vault $vault; nothing changed." >&2
    exit 1
fi

openssl rand -base64 32 | tr -d '\n' > "$tmp/password"
"$JAVA_HOME/bin/keytool" -genkeypair -keystore "$tmp/release.p12" -storetype PKCS12 \
    -storepass:file "$tmp/password" -alias pdsync -keyalg RSA -keysize 4096 -validity 9125 -dname "CN=PDSync"
base64 < "$tmp/release.p12" | tr -d '\n' > "$tmp/keystore"

python3 -I -c '
import json, sys
title, directory = sys.argv[1:]
fields = [{"field_name": name, "field_type": "hidden", "value": open(f"{directory}/{name}").read()}
          for name in ("keystore", "password")]
json.dump({"title": title, "note": "Signs the release APK of PDSync (key alias: pdsync).",
           "sections": [{"section_name": "Signing", "fields": fields}], "extra_fields": []}, sys.stdout)
' "$title" "$tmp" | "$pass" item create custom --vault-name "$vault" --from-template - > /dev/null

# A truncated field would only show at the next release, when the original is gone.
for name in keystore password; do
    "$pass" item view --vault-name "$vault" --item-title "$title" --field "$name" | tr -d '\n' | cmp - "$tmp/$name"
done
echo "Signing key stored in Proton Pass: vault $vault, item '$title'"
