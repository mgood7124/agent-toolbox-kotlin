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
KEYTOOL="$(command -v keytool 2>/dev/null || true)"
OPENSSL="$(command -v openssl 2>/dev/null || true)"

# Return normalized SHA-256 certificate digests. apksigner understands APK
# signature schemes v1-v4; keytool/OpenSSL are fallbacks for v1/JAR certs.
# An empty result is UNKNOWN and is never accepted as a matching identity.
signer_digests() {
    apk_path="$1"
    label="$2"
    signer_tmp="$TMP_DIR/signers-$label"
    mkdir -p "$signer_tmp"

    if [ -n "$APKSIGNER" ]; then
        signer_output="$("$APKSIGNER" verify --print-certs "$apk_path" 2>/dev/null || true)"
        signer_values="$(printf '%s\n' "$signer_output" |
            sed -nE 's/.*certificate SHA-256 digest: ([[:xdigit:]]+).*/\1/p' |
            tr '[:upper:]' '[:lower:]' | sort -u)"
        if [ -n "$signer_values" ]; then
            printf '%s\n' "$signer_values"
            return 0
        fi
    fi

    # Extract only embedded v1 signing certificate blocks. Python's standard
    # zipfile module avoids requiring an external unzip utility.
    python3 - "$apk_path" "$signer_tmp" <<'PY'
import pathlib, re, sys, zipfile
apk, output = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
try:
    with zipfile.ZipFile(apk) as archive:
        count = 0
        for item in archive.infolist():
            name = item.filename
            if (name.upper().startswith("META-INF/") and
                re.search(r"\.(RSA|DSA|EC)$", name, re.I) and
                not name.startswith("/") and ".." not in pathlib.PurePosixPath(name).parts):
                (output / (str(count) + ".cert")).write_bytes(archive.read(item))
                count += 1
except Exception:
    pass
PY

    for cert_file in "$signer_tmp"/*.cert; do
        [ -f "$cert_file" ] || continue
        if [ -n "$KEYTOOL" ]; then
            cert_output="$("$KEYTOOL" -printcert -file "$cert_file" 2>/dev/null || true)"
            digest="$(printf '%s\n' "$cert_output" |
                sed -nE 's/^[[:space:]]*SHA256:[[:space:]]*//p' |
                head -n 1 | tr -d ':[:space:]' | tr '[:upper:]' '[:lower:]')"
            if [ -n "$digest" ]; then
                printf '%s\n' "$digest"
                continue
            fi
        fi
        if [ -n "$OPENSSL" ]; then
            "$OPENSSL" pkcs7 -inform DER -in "$cert_file" -print_certs 2>/dev/null |
                awk '/-----BEGIN CERTIFICATE-----/{p=1} p{print} /-----END CERTIFICATE-----/{exit}' > "$signer_tmp/cert.pem" || true
            if [ -s "$signer_tmp/cert.pem" ]; then
                digest="$("$OPENSSL" x509 -in "$signer_tmp/cert.pem" -noout -fingerprint -sha256 2>/dev/null |
                    sed -nE 's/.*=//p' | tr -d ':[:space:]' | tr '[:upper:]' '[:lower:]')"
                if [ -n "$digest" ]; then
                    printf '%s\n' "$digest"
                    continue
                fi
            fi
        fi
    done | sort -u
}


TMP_DIR="$(mktemp -d "${TMPDIR:-${PREFIX:-/data/data/com.termux/files/usr}/tmp}/agent-toolbox-release.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT HUP INT TERM

printf 'Checking the latest release of %s...\n' "$REPOSITORY"
curl -fsSL --retry 3 -H 'Accept: application/vnd.github+json' \
    -H 'X-GitHub-Api-Version: 2022-11-28' "$API_URL" -o "$TMP_DIR/release.json"

# Extract release metadata without requiring jq.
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

# Keep the APK outside the temporary workspace: Android's installer may
# still be reading it after termux-open returns and this script exits.
DOWNLOAD_DIR="${HOME:-${PREFIX:-.}}/.cache/agent-toolbox"
mkdir -p "$DOWNLOAD_DIR"
APK="$DOWNLOAD_DIR/$ASSET"
cp "$TMP_DIR/$ASSET" "$APK"

NEW_CERT="$(signer_digests "$APK" release || true)"
if [ -n "$NEW_CERT" ]; then
    printf 'Release signer digest(s): %s\n' "$NEW_CERT"
else
    NEW_CERT="UNKNOWN"
    printf 'Warning: unable to determine release signer; assuming a signing mismatch.\n' >&2
fi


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
    NEW_CERT="$(signer_digests "$APK" release || true)"
    if [ -n "$NEW_CERT" ]; then
        printf 'Release signer digest(s): %s\\n' "$NEW_CERT"
    else
        NEW_CERT="UNKNOWN"
        printf 'Warning: unable to determine release signer; assuming a signing mismatch.\\n' >&2
    fi
    if [ -r "$INSTALLED_APK" ]; then
        OLD_CERT="$(signer_digests "$INSTALLED_APK" installed || true)"
    else
        OLD_CERT=""
    fi
    if [ -n "$OLD_CERT" ]; then
        printf 'Installed signer digest(s): %s\\n' "$OLD_CERT"
    else
        OLD_CERT="UNKNOWN"
        printf 'Warning: unable to determine installed signer; assuming a signing mismatch.\\n' >&2
    fi

    if [ "$OLD_CERT" != "UNKNOWN" ] && [ "$NEW_CERT" != "UNKNOWN" ] && [ "$OLD_CERT" = "$NEW_CERT" ]; then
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
