#!/usr/bin/env bash
# Writes update.json and its signature next to an APK.
# Usage: tools/create-update-manifest.sh <apk> <versionCode> <versionName> <private key>
set -euo pipefail
apk="$1"; code="$2"; name="$3"; key="$4"
dir="$(dirname "$apk")"
root="$(cd "$(dirname "$0")/.." && pwd)"
printf '{"versionCode":%d,"versionName":"%s","file":"%s","size":%d,"sha256":"%s"}\n' \
  "$code" "$name" "$(basename "$apk")" "$(wc -c < "$apk")" "$(sha256sum "$apk" | cut -d' ' -f1)" \
  > "$dir/update.json"
openssl dgst -sha256 -sign "$key" -out "$dir/update.json.sig" "$dir/update.json"

# The app would refuse a notice signed by a key other than the one it carries.
public="$(mktemp)"
trap 'rm -f "$public"' EXIT
openssl base64 -d -A -in "$root/config/update-public-key.txt" | openssl pkey -pubin -inform DER -out "$public"
openssl dgst -sha256 -verify "$public" -signature "$dir/update.json.sig" "$dir/update.json"
