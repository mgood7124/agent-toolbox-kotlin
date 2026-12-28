#!/data/data/com.termux/files/usr/bin/bash
#
# Download and install the latest signed Android release.
#
# Requirements: curl, python3, apksigner, and Termux:API tools (termux-open)
# or a rooted device for fully unattended installation.
#
set -eu

REPOSITORY="mgood7124/agent-toolbox-kotlin"
PACKAGE="com.mcp"
ASSET="agent-toolbox-android-n-release.apk"
API_URL="https://api.github.com/repos/${REPOSITORY}/releases/latest"

usage() {
    cat <<'EOF'
Usage: install-latest-release.sh [--yes]

Downloads the latest stable GitHub release, verifies its published SHA-256
checksum, and compares its signing certificate with the installed app before
choosing an installation path.

  --yes   Do not ask before uninstalling an app signed with a different key.
          This can delete the app's local data. It does not bypass Android's
          package-installer confirmation on an unrooted device.
  -h      Show this help.

A matching signing certificate allows an in-place update (preserving app data).
A different certificate requires uninstalling the existing app first. On
unrooted devices, Android displays its normal uninstall/install confirmation UI.
EOF
}

AUTO_CONFIRM=0
case "${1:-}" in
    "") ;;
    --yes) AUTO_CONFIRM=1 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
esac

die() {
    printf 'Error: %s\n' "$*" >&2
    exit 1
}

for command in curl python3; do
    command -v "$command" >/dev/null 2>&1 || die "Required command not found: $command"
done

find_apksigner() {
    if [ -n "${APKSIGNER:-}" ] && [ -x "$APKSIGNER" ]; then
        printf '%s\n' "$APKSIGNER"
        return
    fi
    if command -v apksigner >/dev/null 2>&1; then
        command -v apksigner
        return
    fi
    for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Android/Sdk"; do
        [ -n "$sdk" ] || continue
        for candidate in "$sdk"/build-tools/*/apksigner; do
            [ -x "$candidate" ] || continue
            printf '%s\n' "$candidate"
        done
    done | sort -V | tail -n 1
}

APKSIGNER="$(find_apksigner)"
[ -n "$APKSIGNER" ] || die "apksigner is required to compare APK signing certificates. Install Android SDK Build Tools and add apksigner to PATH, or set APKSIGNER=/path/to/apksigner."

TMP_DIR="$(mktemp -d "${TMPDIR:-${PREFIX:-/data/data/com.termux/files/usr}/tmp}/agent-toolbox-release.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT HUP INT TERM

printf 'Checking the latest release of %s...\n' "$REPOSITORY"
curl -fsSL --retry 3 -H 'Accept: application/vnd.github+json' \
    -H 'X-GitHub-Api-Version: 2022-11-28' "$API_URL" -o "$TMP_DIR/release.json"

RELEASE_TAG="$(python3 - "$TMP_DIR/release.json" "$ASSET" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as stream:
    release = json.load(stream)
asset = next((item for item in release.get("assets", []) if item.get("name") == sys.argv[2]), None)
if asset is None:
    raise SystemExit("The latest release does not contain " + sys.argv[2])
print(release.get("tag_name", "unknown"))
print(asset["browser_download_url"])
sums = next((item for item in release.get("assets", []) if item.get("name") == "SHA256SUMS.txt"), None)
print(sums["browser_download_url"] if sums else "")
PY
)" || die "Could not find the release APK."

# Read the three-line metadata without relying on jq.
RELEASE_TAG="$(sed -n '1p' "$TMP_DIR/release.json" 2>/dev/null || true)"
# The metadata is emitted by Python below into a separate file.
python3 - "$TMP_DIR/release.json" "$ASSET" "$TMP_DIR/metadata" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as stream:
    release = json.load(stream)
assets = {item.get("name"): item.get("browser_download_url") for item in release.get("assets", [])}
if not assets.get(sys.argv[2]):
    raise SystemExit("The latest release does not contain " + sys.argv[2])
with open(sys.argv[3], "w", encoding="utf-8") as out:
    out.write(release.get("tag_name", "unknown") + "\n")
    out.write(assets[sys.argv[2]] + "\n")
    out.write((assets.get("SHA256SUMS.txt") or "") + "\n")
PY
RELEASE_TAG="$(sed -n '1p' "$TMP_DIR/metadata")"
APK_URL="$(sed -n '2p' "$TMP_DIR/metadata")"
SUMS_URL="$(sed -n '3p' "$TMP_DIR/metadata")"

printf 'Downloading %s (%s)...\n' "$ASSET" "$RELEASE_TAG"
curl -fL --retry 3 "$APK_URL" -o "$TMP_DIR/$ASSET"

if [ -n "$SUMS_URL" ]; then
    curl -fsSL --retry 3 "$SUMS_URL" -o "$TMP_DIR/SHA256SUMS.txt"
    python3 - "$TMP_DIR/$ASSET" "$TMP_DIR/SHA256SUMS.txt" "$ASSET" <<'PY'
import hashlib, pathlib, sys
apk = pathlib.Path(sys.argv[1])
expected_name = sys.argv[3]
expected = None
for line in pathlib.Path(sys.argv[2]).read_text(encoding="utf-8").splitlines():
    fields = line.strip().split()
    if len(fields) >= 2 and fields[-1].lstrip("*") == expected_name:
        expected = fields[0].lower()
        break
if not expected:
    raise SystemExit("No SHA-256 entry found for " + expected_name)
actual = hashlib.sha256(apk.read_bytes()).hexdigest()
if actual != expected:
    raise SystemExit("SHA-256 mismatch: downloaded APK failed integrity verification")
print("SHA-256 checksum verified.")
PY
else
    printf 'Warning: release has no SHA256SUMS.txt; skipping checksum verification.\n' >&2
fi

APK="$TMP_DIR/$ASSET"
NEW_CERT_OUTPUT="$("$APKSIGNER" verify --print-certs "$APK" 2>&1)" ||
    die "Could not verify the downloaded APK signature: $NEW_CERT_OUTPUT"
NEW_CERT="$(printf '%s\n' "$NEW_CERT_OUTPUT" | sed -nE 's/.*certificate SHA-256 digest: ([[:xdigit:]]+).*/\1/p' | tr '[:upper:]' '[:lower:]' | sort -u)"
[ -n "$NEW_CERT" ] || die "No SHA-256 signer certificate digest found in the downloaded APK."
printf 'Release signer: %s\n' "$NEW_CERT"

installed_apk_path() {
    pm path "$PACKAGE" 2>/dev/null | sed -n 's/^package://p' | head -n 1
}

INSTALLED_APK="$(installed_apk_path || true)"
ROOT_MODE=0
if [ "$(id -u)" = 0 ]; then
    ROOT_MODE=1
elif command -v su >/dev/null 2>&1 && su -c id 2>/dev/null | grep -q 'uid=0'; then
    ROOT_MODE=1
fi

open_installer() {
    if command -v termux-open >/dev/null 2>&1; then
        termux-open --view "$APK"
    elif command -v am >/dev/null 2>&1; then
        am start -a android.intent.action.VIEW \
            -t application/vnd.android.package-archive \
            -d "file://$APK"
    else
        die "Cannot launch Android's package installer. APK is at: $APK"
    fi
}

if [ -n "$INSTALLED_APK" ]; then
    [ -r "$INSTALLED_APK" ] || die "Cannot read installed APK at $INSTALLED_APK; refusing to guess its signing identity."
    OLD_CERT_OUTPUT="$("$APKSIGNER" verify --print-certs "$INSTALLED_APK" 2>&1)" ||
        die "Could not verify the installed APK signature: $OLD_CERT_OUTPUT"
    OLD_CERT="$(printf '%s\n' "$OLD_CERT_OUTPUT" | sed -nE 's/.*certificate SHA-256 digest: ([[:xdigit:]]+).*/\1/p' | tr '[:upper:]' '[:lower:]' | sort -u)"
    [ -n "$OLD_CERT" ] || die "No SHA-256 signer certificate digest found in the installed APK."

    if [ "$OLD_CERT" = "$NEW_CERT" ]; then
        printf 'Signing certificate matches the installed app. Existing app data can be preserved.\n'
        if [ "$ROOT_MODE" -eq 1 ]; then
            if [ "$(id -u)" = 0 ]; then
                pm install -r "$APK"
            else
                su -c "pm install -r '$APK'"
            fi
            printf 'Installation command completed.\n'
        else
            printf 'Opening Android Package Installer; confirm the update to preserve app data.\n'
            open_installer
        fi
        exit 0
    fi

    printf '\nWARNING: The release and installed app have DIFFERENT signing certificates.\n'
    printf 'Installed signer: %s\n' "$OLD_CERT"
    printf 'Release signer:   %s\n' "$NEW_CERT"
    printf 'Android cannot update an app across signing identities. Uninstalling deletes its local app data.\n'
    if [ "$AUTO_CONFIRM" -ne 1 ]; then
        printf 'Continue and uninstall the existing %s installation? [y/N] ' "$PACKAGE"
        IFS= read -r answer
        case "$answer" in
            y|Y|yes|YES) ;;
            *) printf 'Cancelled; the installed app was not changed.\n'; exit 0 ;;
        esac
    fi

    if [ "$ROOT_MODE" -eq 1 ]; then
        if [ "$(id -u)" = 0 ]; then
            pm uninstall "$PACKAGE"
        else
            su -c "pm uninstall '$PACKAGE'"
        fi
    else
        command -v am >/dev/null 2>&1 || die "Cannot launch the Android uninstall confirmation screen."
        am start -a android.intent.action.DELETE -d "package:$PACKAGE"
        printf 'Confirm the uninstall in Android. Waiting for the package to disappear...\n'
        attempts=0
        while [ -n "$(installed_apk_path || true)" ]; do
            attempts=$((attempts + 1))
            [ "$attempts" -lt 300 ] || die "Timed out waiting for uninstall confirmation. The APK remains at $APK"
            sleep 1
        done
    fi
else
    printf 'No existing %s installation found.\n' "$PACKAGE"
fi

if [ "$ROOT_MODE" -eq 1 ]; then
    if [ "$(id -u)" = 0 ]; then
        pm install "$APK"
    else
        su -c "pm install '$APK'"
    fi
    printf 'Installation command completed.\n'
else
    printf 'Opening Android Package Installer; confirm the installation.\n'
    open_installer
fi
