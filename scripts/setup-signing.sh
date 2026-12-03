#!/usr/bin/env bash
# One-time setup of the dedicated release signing key for this repository.
#
# Run this ONCE on any machine with JDK (keytool) and the GitHub CLI installed and
# authenticated (`gh auth login`). It:
#   1. generates a dedicated release keystore (or reuses the one next to this script),
#   2. uploads it to the repo as the KEYSTORE_BASE64 secret plus the KEYSTORE_PASSWORD,
#      KEY_ALIAS and KEY_PASSWORD secrets,
#   3. reads the certificate SHA-256 and sets the SIGNING_CERT_SHA256 variable,
#   4. triggers the Release APK workflow so the first signed release is published.
#
# After it succeeds, every build from CI is signed with the same key and the app
# updates itself over earlier installs (Settings > Updates in the app).
#
# KEEP carscaner-release.jks SAFE AND OUTSIDE THE REPO. If you lose it, every future
# key change costs every user one uninstall. Nothing here is ever committed.

set -euo pipefail

REPO="${REPO:-mcschummi1/car-scaner-ai-helper}"
ALIAS="${KEY_ALIAS:-carscaner}"
KEYSTORE="${KEYSTORE:-carscaner-release.jks}"
DIR="$(cd "$(dirname "$0")" && pwd)"
KEYSTORE_PATH="$DIR/$KEYSTORE"

command -v keytool >/dev/null || { echo "keytool not found - install a JDK (e.g. https://adoptium.net)"; exit 1; }
command -v gh >/dev/null || { echo "gh not found - install the GitHub CLI and run 'gh auth login'"; exit 1; }

if [ ! -f "$KEYSTORE_PATH" ]; then
  echo "==> Generating $KEYSTORE_PATH (keep this file safe forever)"
  keytool -genkeypair -v \
    -keystore "$KEYSTORE_PATH" \
    -alias "$ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Car Scanner AI Helper, OU=Dev, O=mcschummi1, C=US"
else
  echo "==> Reusing existing $KEYSTORE_PATH"
fi

read -rsp "Keystore password (input hidden): " STORE_PASS; echo
read -rsp "Key password (Enter to reuse the keystore password): " KEY_PASS; echo
KEY_PASS="${KEY_PASS:-$STORE_PASS}"

echo "==> Uploading secrets to $REPO"
gh secret set KEYSTORE_BASE64 -R "$REPO" < <(base64 -w0 "$KEYSTORE_PATH" 2>/dev/null || base64 "$KEYSTORE_PATH")
gh secret set KEYSTORE_PASSWORD -R "$REPO" --body "$STORE_PASS"
gh secret set KEY_ALIAS -R "$REPO" --body "$ALIAS"
gh secret set KEY_PASSWORD -R "$REPO" --body "$KEY_PASS"

echo "==> Reading the certificate SHA-256"
CERT_SHA256="$(keytool -list -v -keystore "$KEYSTORE_PATH" -alias "$ALIAS" -storepass "$STORE_PASS" \
  | grep -m1 'SHA256:' \
  | sed 's/.*SHA256: *//; s/[: ]//g' \
  | tr '[:upper:]' '[:lower:]')"
[ ${#CERT_SHA256} -eq 64 ] || { echo "Could not read the certificate SHA-256 - set the SIGNING_CERT_SHA256 variable manually from the workflow log"; exit 1; }
gh variable set SIGNING_CERT_SHA256 -R "$REPO" --body "$CERT_SHA256"
echo "    $CERT_SHA256"

echo "==> Triggering the first signed release"
gh workflow run release.yml -R "$REPO" || echo "Run 'Release APK' manually from the Actions tab."
echo
echo "Done. Watch https://github.com/$REPO/actions - when the run is green the signed APK"
echo "is on the Releases page, and the in-app updater (Settings > Updates) works from then on."
echo
echo "BACK UP $KEYSTORE_PATH and both passwords now (password manager + a second copy)."
