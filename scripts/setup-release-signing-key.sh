#!/usr/bin/env bash
#
# Provision the persistent Android release signing key in GitHub Actions secrets.
# Run from any machine with JDK keytool, Python 3, and authenticated gh CLI.
#
set -euo pipefail

REPOSITORY="mgood7124/agent-toolbox-kotlin"
KEY_ALIAS="androiddebugkey"
CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/agent-toolbox"
KEYSTORE="$CONFIG_DIR/release.keystore"
FORCE=0

usage() {
    cat <<'EOF'
Usage: bash scripts/setup-release-signing-key.sh [--force]

Creates or repairs the persistent Android signing keystore and stores it in
GitHub Actions secrets for mgood7124/agent-toolbox-kotlin.

Secrets written:
  ANDROID_RELEASE_KEYSTORE_BASE64
  ANDROID_RELEASE_KEYSTORE_PASSWORD
  ANDROID_RELEASE_KEY_PASSWORD

The private keystore is kept outside the repository with mode 600.
If the local keystore is missing or invalid, a new key is generated and the
GitHub secrets are rotated. --force deliberately rotates a valid key too;
existing installed APKs signed by the old key will then require reinstall.
EOF
}
case "${1:-}" in
    "") ;;
    --force) FORCE=1 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
esac

for cmd in keytool python3 gh; do
    command -v "$cmd" >/dev/null 2>&1 || { echo "Missing required command: $cmd" >&2; exit 1; }
done
gh auth status >/dev/null 2>&1 || { echo "Authenticate first with: gh auth login" >&2; exit 1; }

mkdir -p "$CONFIG_DIR"
chmod 700 "$CONFIG_DIR"
umask 077
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

STORE_PASS=""
KEY_PASS=""
VALID=0
if [ "$FORCE" -eq 0 ] && [ -s "$KEYSTORE" ]; then
    # Reuse only when both the keystore and expected alias can be opened.
    if [ -f "$CONFIG_DIR/keystore-password" ] && [ -f "$CONFIG_DIR/key-password" ]; then
        STORE_PASS="$(cat "$CONFIG_DIR/keystore-password")"
        KEY_PASS="$(cat "$CONFIG_DIR/key-password")"
        if keytool -list -keystore "$KEYSTORE" -storepass "$STORE_PASS" -alias "$KEY_ALIAS" >/dev/null 2>&1; then
            VALID=1
            echo "Existing local signing keystore is valid; preserving its identity."
        fi
    fi
fi

if [ "$VALID" -ne 1 ]; then
    echo "No usable local signing key found; generating a replacement."
    rm -f "$KEYSTORE"
    STORE_PASS="$(python3 -c 'import secrets; print(secrets.token_urlsafe(36))')"
    KEY_PASS="$(python3 -c 'import secrets; print(secrets.token_urlsafe(36))')"
    keytool -genkeypair -noprompt \
        -keystore "$KEYSTORE" -storetype JKS \
        -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
        -alias "$KEY_ALIAS" -keyalg RSA -keysize 4096 -validity 10000 \
        -dname "CN=Agent Toolbox Android Release,O=mgood7124,C=AU"
    chmod 600 "$KEYSTORE"
    printf '%s' "$STORE_PASS" > "$CONFIG_DIR/keystore-password"
    printf '%s' "$KEY_PASS" > "$CONFIG_DIR/key-password"
    chmod 600 "$CONFIG_DIR/keystore-password" "$CONFIG_DIR/key-password"
fi

python3 - "$KEYSTORE" "$TMP/keystore.b64" <<'PY'
import base64, pathlib, sys
pathlib.Path(sys.argv[2]).write_text(
    base64.b64encode(pathlib.Path(sys.argv[1]).read_bytes()).decode("ascii"),
    encoding="ascii")
PY

echo "Uploading signing material to GitHub Actions secrets..."
gh secret set ANDROID_RELEASE_KEYSTORE_BASE64 --repo "$REPOSITORY" < "$TMP/keystore.b64"
printf '%s' "$STORE_PASS" | gh secret set ANDROID_RELEASE_KEYSTORE_PASSWORD --repo "$REPOSITORY"
printf '%s' "$KEY_PASS" | gh secret set ANDROID_RELEASE_KEY_PASSWORD --repo "$REPOSITORY"

echo "Persistent signing key provisioned successfully."
echo "Local protected copy: $KEYSTORE"
echo "Keep the local keystore and password files backed up securely."
echo "Do not commit or share them. Re-run this script to regenerate if they are lost or corrupt."
