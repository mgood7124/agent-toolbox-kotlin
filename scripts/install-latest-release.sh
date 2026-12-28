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
Usage: install-latest-release.sh [--yes] [--no-install] [--output DIR]

Downloads the latest stable GitHub release, verifies its published SHA-256
checksum, checks Android/API and CPU compatibility, then optionally launches
the package installer.

  --yes          Do not ask before uninstalling an app signed with a different key.
                 This can delete the app's local data; it does not bypass the
                 Android package-installer confirmation.
  --no-install   Download and verify only; do not launch the installer.
  --output DIR   Also copy the APK into DIR (default: current directory).
  -h             Show this help.

The verified APK is always cached under ~/.cache/agent-toolbox/.
EOF
}

AUTO_CONFIRM=0
NO_INSTALL=0
OUTPUT_DIR="$PWD"
while [ "$#" -gt 0 ]; do
    case "$1" in
        --yes) AUTO_CONFIRM=1 ;;
        --no-install) NO_INSTALL=1 ;;
        --output)
            [ "$#" -ge 2 ] || { printf "Error: --output requires a directory\n" >&2; exit 2; }
            OUTPUT_DIR="$2"
            shift
            ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
    shift
done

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

# Extract release metadata without requiring jq. Prefer GitHub's per-asset
# digest (sha256:...), then fall back to the published SHA256SUMS.txt file.
python3 - "$TMP_DIR/release.json" "$ASSET" "$TMP_DIR/metadata" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as stream:
    release = json.load(stream)
assets = {item.get("name"): item for item in release.get("assets", [])}
apk = assets.get(sys.argv[2])
if not apk or not apk.get("browser_download_url"):
    raise SystemExit("The latest release does not contain " + sys.argv[2])
digest = (apk.get("digest") or "").lower()
if digest.startswith("sha256:"):
    digest = digest[7:]
else:
    digest = ""
with open(sys.argv[3], "w", encoding="utf-8") as out:
    out.write(release.get("tag_name", "unknown") + "\n")
    out.write(apk["browser_download_url"] + "\n")
    out.write((assets.get("SHA256SUMS.txt", {}).get("browser_download_url") or "") + "\n")
    out.write(digest + "\n")
PY
RELEASE_TAG="$(sed -n '1p' "$TMP_DIR/metadata")"
APK_URL="$(sed -n '2p' "$TMP_DIR/metadata")"
SUMS_URL="$(sed -n '3p' "$TMP_DIR/metadata")"
EXPECTED_SHA256="$(sed -n '4p' "$TMP_DIR/metadata")"

# Resolve the expected checksum before downloading the APK. Older releases may
# not expose the API asset digest, so inspect their checksum manifest instead.
DOWNLOAD_DIR="${HOME:-${PREFIX:-.}}/.cache/agent-toolbox"
mkdir -p "$DOWNLOAD_DIR"
APK="$DOWNLOAD_DIR/$ASSET"

if [ -z "$EXPECTED_SHA256" ] && [ -n "$SUMS_URL" ]; then
    curl -fsSL --retry 3 "$SUMS_URL" -o "$TMP_DIR/SHA256SUMS.txt"
    EXPECTED_SHA256="$(python3 - "$TMP_DIR/SHA256SUMS.txt" "$ASSET" <<'PY'
import pathlib, re, sys
name = sys.argv[2]
for line in pathlib.Path(sys.argv[1]).read_text(encoding="utf-8").splitlines():
    fields = line.strip().split()
    if len(fields) < 2:
        continue
    filename = fields[-1].lstrip("*")
    if pathlib.PurePosixPath(filename).name == name and re.fullmatch(r"[0-9a-fA-F]{64}", fields[0]):
        print(fields[0].lower())
        break
PY
)"
fi

if [ -n "$EXPECTED_SHA256" ]; then
    printf 'Expected SHA-256: %s\n' "$EXPECTED_SHA256"
    if [ -f "$APK" ]; then
        CACHED_SHA256="$(python3 - "$APK" <<'PY'
import hashlib, pathlib, sys
h = hashlib.sha256()
with pathlib.Path(sys.argv[1]).open("rb") as stream:
    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
        h.update(chunk)
print(h.hexdigest())
PY
)"
        if [ "$CACHED_SHA256" = "$EXPECTED_SHA256" ]; then
            printf 'Cached APK already matches release checksum; skipping download.\n'
            cp "$APK" "$TMP_DIR/$ASSET"
        else
            printf 'Cached APK checksum differs; downloading updated release APK.\n'
            rm -f "$APK"
        fi
    fi
else
    printf 'Warning: no usable SHA-256 entry found for %s; cannot compare cached APK.\n' "$ASSET" >&2
fi

if [ ! -f "$TMP_DIR/$ASSET" ]; then
    printf 'Downloading %s (%s)...\n' "$ASSET" "$RELEASE_TAG"
    curl -fL --retry 3 "$APK_URL" -o "$TMP_DIR/$ASSET"
fi

if [ -n "$EXPECTED_SHA256" ]; then
    ACTUAL_SHA256="$(python3 - "$TMP_DIR/$ASSET" <<'PY'
import hashlib, pathlib, sys
h = hashlib.sha256()
with pathlib.Path(sys.argv[1]).open("rb") as stream:
    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
        h.update(chunk)
print(h.hexdigest())
PY
)"
    [ "$ACTUAL_SHA256" = "$EXPECTED_SHA256" ] || die "SHA-256 mismatch: APK failed integrity verification"
    printf 'SHA-256 checksum verified.\n'
else
    printf 'Warning: release did not publish a usable SHA-256 checksum; integrity verification was skipped.\n' >&2
fi

# Keep the APK outside the temporary workspace: Android's installer may
# still be reading it after termux-open returns and this script exits.
DOWNLOAD_DIR="${HOME:-${PREFIX:-.}}/.cache/agent-toolbox"
mkdir -p "$DOWNLOAD_DIR"
APK="$DOWNLOAD_DIR/$ASSET"
cp "$TMP_DIR/$ASSET" "$APK"

# Also leave a convenient copy beside the caller's project/scripts unless the
# caller selected another output directory. This is separate from the cache.
mkdir -p "$OUTPUT_DIR"
OUTPUT_APK="$OUTPUT_DIR/$ASSET"
case "$OUTPUT_APK" in
    "$APK") ;;
    *) cp "$APK" "$OUTPUT_APK" ;;
esac
printf 'Verified APK saved to: %s\n' "$OUTPUT_APK"

# Check platform compatibility before handing the APK to Android's installer.
if command -v getprop >/dev/null 2>&1; then
    ANDROID_API="$(getprop ro.build.version.sdk 2>/dev/null || true)"
    DEVICE_ABIS="$(getprop ro.product.cpu.abilist 2>/dev/null || true)"
    [ -n "$DEVICE_ABIS" ] || DEVICE_ABIS="$(getprop ro.product.cpu.abi 2>/dev/null || true)"
    if [ -n "$ANDROID_API" ] && [ "$ANDROID_API" -lt 24 ] 2>/dev/null; then
        die "This release requires Android 7.0/API 24 or newer; device reports API $ANDROID_API."
    fi
    printf 'Android API: %s; supported ABIs: %s\n' "${ANDROID_API:-unknown}" "${DEVICE_ABIS:-unknown}"
    if [ -n "$DEVICE_ABIS" ]; then
        case ",$DEVICE_ABIS," in
            *,arm64-v8a,*) ;;
            *) die "This release contains arm64-v8a native libraries only, but this device does not report arm64-v8a support. A 32-bit-only Android system cannot install/run this release." ;;
        esac
    else
        printf 'Warning: could not determine device ABIs; skipping the ABI preflight.\n' >&2
    fi
fi

if [ "$NO_INSTALL" -eq 1 ]; then
    printf 'Download/verification complete; installation skipped (--no-install).\n'
    exit 0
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
    # SAI needs a content:// URI with DISPLAY_NAME metadata. Do not use
    # Termux's provider (which may omit DISPLAY_NAME) or file:// (blocked
    # across apps). Publish the APK in shared system Downloads, ask the
    # MediaStore scanner to index it, then launch SAI with its MediaStore URI.
    if command -v pm >/dev/null 2>&1 && command -v am >/dev/null 2>&1; then
        SAI_PACKAGE=""
        for candidate in com.aefyr.sai com.mtv.sai; do
            if pm path "$candidate" >/dev/null 2>&1; then
                SAI_PACKAGE="$candidate"
                break
            fi
        done

        if [ -n "$SAI_PACKAGE" ]; then
            # Use Android's real emulated shared-storage path, not
            # Termux's ~/storage symlink (which can leak /data/data/... into
            # paths reported to other apps).
            SHARED_DOWNLOADS="/storage/emulated/0/Download"
            CONTENT_CMD="$(command -v content 2>/dev/null || true)"
            if [ -z "$CONTENT_CMD" ] && [ -x /system/bin/content ]; then
                CONTENT_CMD="/system/bin/content"
            fi
            if [ ! -d "$SHARED_DOWNLOADS" ] || [ ! -w "$SHARED_DOWNLOADS" ]; then
                printf 'SAI detected, but %s is not writable. Grant Termux storage permission and run termux-setup-storage.\\n' "$SHARED_DOWNLOADS" >&2
                return
            fi
            if [ -z "$CONTENT_CMD" ]; then
                printf 'SAI detected, but Android MediaStore CLI (/system/bin/content) is unavailable.\\n' >&2
                return
            fi
            if [ -d "$SHARED_DOWNLOADS" ] && [ -w "$SHARED_DOWNLOADS" ] && [ -n "$CONTENT_CMD" ]; then
                SAI_APK="$SHARED_DOWNLOADS/$ASSET"
                cp "$APK" "$SAI_APK"
                APK_FILE_URI="file://$SAI_APK"
                am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "$APK_FILE_URI" >/dev/null 2>&1 || true

                MEDIA_ROW=""
                attempts=0
                while [ "$attempts" -lt 10 ]; do
                    MEDIA_ROW="$(content query --uri content://media/external/file \
                        --projection _id:_data \
                        --where "_data='$SAI_APK'" 2>/dev/null |
                        sed -nE 's/.*_id=([0-9]+).*/\1/p' | head -n 1)"
                    [ -n "$MEDIA_ROW" ] && break
                    attempts=$((attempts + 1))
                    sleep 1
                done

                if [ -n "$MEDIA_ROW" ]; then
                    MEDIA_URI="content://media/external/file/$MEDIA_ROW"
                    printf 'SAI detected (%s); opening system MediaStore URI: %s\n' "$SAI_PACKAGE" "$MEDIA_URI"
                    am start -a android.intent.action.VIEW \
                        -t application/vnd.android.package-archive \
                        -d "$MEDIA_URI" \
                        --grant-read-uri-permission \
                        -p "$SAI_PACKAGE" && return
                    printf 'Could not open SAI with the MediaStore URI. APK remains in Downloads.\n' >&2
                    return
                fi
                printf 'SAI detected, but Android MediaStore did not index the APK. APK remains in Downloads.\n' >&2
                return
            fi
            printf 'SAI detected, but shared Downloads or the Android content command is unavailable. Run termux-setup-storage and retry.\n' >&2
            return
        fi
    fi

    if command -v termux-open >/dev/null 2>&1; then
        termux-open --view --chooser "$APK"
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
        printf 'Release signer digest(s): %s\n' "$NEW_CERT"
    else
        NEW_CERT="UNKNOWN"
        printf 'Warning: unable to determine release signer; assuming a signing mismatch.\n' >&2
    fi
    if [ -r "$INSTALLED_APK" ]; then
        OLD_CERT="$(signer_digests "$INSTALLED_APK" installed || true)"
    else
        OLD_CERT=""
    fi
    if [ -n "$OLD_CERT" ]; then
        printf 'Installed signer digest(s): %s\n' "$OLD_CERT"
    else
        OLD_CERT="UNKNOWN"
        printf 'Warning: unable to determine installed signer; assuming a signing mismatch.\n' >&2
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
            printf 'Opening installer; confirm the update to preserve app data.\n'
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
    printf 'No existing %s installation found; skipping all signing-certificate checks.\n' "$PACKAGE"
fi

if [ "$ROOT_MODE" -eq 1 ]; then
    if [ "$(id -u)" = 0 ]; then
        pm install "$APK"
    else
        su -c "pm install '$APK'"
    fi
    printf 'Installation command completed.\n'
else
    printf 'Opening installer; confirm the installation.\n'
    open_installer
fi
