#!/usr/bin/env bash
# Stores the private keys as secrets of the GitHub repository.
# Usage: tools/set-github-secrets.sh <folder of the keys> <owner/repository>
set -euo pipefail
keys="${1:?Tell me the folder of the keys}"
repo="${2:?Tell me owner/repository}"
gh secret set UPDATE_PRIVATE_KEY --repo "$repo" < "$keys/update.pem"
gh secret set RELEASE_KEYSTORE_BASE64 --repo "$repo" < "$keys/release.p12.base64"
gh secret set RELEASE_KEYSTORE_PASSWORD --repo "$repo" < "$keys/release-password.txt"
