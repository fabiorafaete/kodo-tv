#!/usr/bin/env bash
# Creates, once, the two private keys of the project, outside the repository:
#   update.pem     signs the update notice; the app carries the public half
#   release.p12    signs the APK; without it nobody can update an installed app
# Usage: tools/create-keys.sh <folder>
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")/.." && pwd)"
out="${1:?Tell me the folder, outside the repository}"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
case "$out/" in "$root"/*) echo "Choose a folder outside the repository" >&2; exit 1;; esac
for file in update.pem release.p12; do
  [ ! -e "$out/$file" ] || { echo "$out/$file already exists; not replacing it" >&2; exit 1; }
done

openssl ecparam -name prime256v1 -genkey -noout | openssl pkcs8 -topk8 -nocrypt -out "$out/update.pem"
openssl pkey -in "$out/update.pem" -pubout -outform DER | openssl base64 -A > "$root/config/update-public-key.txt"

password="$(openssl rand -hex 24)"
printf '%s' "$password" > "$out/release-password.txt"
KODO_PASSWORD="$password" "${JAVA_HOME:+$JAVA_HOME/bin/}keytool" -genkeypair -storetype PKCS12 \
  -keystore "$out/release.p12" -storepass:env KODO_PASSWORD -alias kodo-tv \
  -keyalg RSA -keysize 4096 -validity 20000 -dname "CN=Kodo TV"
openssl base64 -A -in "$out/release.p12" > "$out/release.p12.base64"
echo "Done. Keep a copy of $out somewhere safe."
