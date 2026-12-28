# Publishing a version

## Only once

1. Create the keys outside the repository: `tools/create-keys.sh <folder>`. The public key goes to
   `config/update-public-key.txt`, which is part of the repository.
2. Keep a copy of the folder somewhere safe. **Without it, installed apps can never be updated.**
3. Send the private keys to the GitHub secrets:
   `tools/set-github-secrets.sh <folder> <owner/repository>`.

The repository has to be public, otherwise the app cannot download the update.

## Every version

1. Raise `versionCode` and `versionName` in `app/smartphone/build.gradle.kts`.
2. Push the change, then the tag: `git tag v1.0.1` and `git push origin v1.0.1`.

GitHub builds, signs and publishes the APK together with `update.json` and `update.json.sig`.

## In the app

When it opens, the app reads `update.json` from the latest release, checks the signature with the
public key and shows the update bar. The APK is only handed to Android when its size and SHA-256
match, and Android requires the same signature as the installed app. Local builds do not look for
updates.
