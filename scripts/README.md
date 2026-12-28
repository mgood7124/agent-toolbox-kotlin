# Build Helper Scripts


## install-latest-release.sh — Download, verify, and install the latest Android release

Run this on the Android device (for example, from Termux):

```bash
bash scripts/install-latest-release.sh
```

The script selects the latest stable GitHub release's `agent-toolbox-android-n-release.apk`, downloads it, and checks it against the release's `SHA256SUMS.txt`. It then uses Android SDK Build Tools' `apksigner` to compare the SHA-256 signing-certificate digest of the downloaded APK with the installed `com.mcp` APK **before** attempting an update.

- **Same signer:** updates in place, preserving application data.
- **Different signer:** Android does not permit an in-place update. The script warns that uninstalling deletes local app data and asks for confirmation, then installs the new APK.
- **Unrooted device:** launches Android's normal uninstall and package-installer screens and waits for uninstall confirmation when necessary.
- **Rooted device:** uses `pm uninstall` / `pm install` directly.

Use `--yes` to skip the mismatch/uninstall confirmation prompt (Android's own installer confirmation still applies on unrooted devices). Do not use it unless you accept losing the installed app's local data when the signing certificate differs.

Requirements: `curl` and `python3`. The script prefers `apksigner`; if it is unavailable or cannot read the APK signature, it falls back to extracting v1/JAR certificate blocks and inspecting them with `keytool` or `openssl` when available. If no method can establish both signing identities, it **assumes a mismatch** and uses the uninstall/reinstall path rather than risking an update with an unknown signer. On unrooted Termux, `termux-open` (provided by Termux) is used to open the installer.

**Signing-key caveat:** the current release workflow generates a fresh random signing key for each release. Therefore, successive releases normally have different signing certificates and require uninstall/reinstall, losing app data. The comparison is intentional: it prevents Android's opaque signature-mismatch failure and avoids uninstalling when an update can preserve data. A stable private release key would be required for seamless future upgrades.


## setup-release-signing-key.sh — Provision or repair the persistent Android signing key

Run once from a trusted machine with JDK `keytool`, Python 3, and GitHub CLI authenticated with permission to manage repository Actions secrets:

```bash
gh auth login
bash scripts/setup-release-signing-key.sh
```

The script keeps a protected local keystore under `~/.config/agent-toolbox/` and uploads its base64 data and random passwords to these repository Actions secrets:

- `ANDROID_RELEASE_KEYSTORE_BASE64`
- `ANDROID_RELEASE_KEYSTORE_PASSWORD`
- `ANDROID_RELEASE_KEY_PASSWORD`

The release workflow restores and validates that same keystore before building, so signing identity remains stable across runner instances and releases. The private key is never committed to Git or attached to releases.

If the local keystore is missing, corrupt, or its password files are missing/invalid, the script generates a replacement and updates the GitHub secrets. Use `--force` to deliberately rotate a valid key; doing so changes the signing identity, so already-installed builds will need uninstall/reinstall and their app data will be lost.

GitHub Actions cannot read back or rewrite its own repository secrets using the standard `GITHUB_TOKEN`. Therefore, if the GitHub secrets themselves are deleted or corrupted, rerun this provisioning script from a trusted machine to generate and upload a replacement. The release workflow fails closed instead of silently generating a different key on every CI run.

## setup-aapt2-arm.sh — Enable native AAPT2 on AArch64 hosts

Google Maven provides AAPT2 only as an x86_64 Linux binary. On AArch64 hosts (such as Android devices running PRoot Debian or a mixed Termux environment), resource compilation can fail with an error like:

```
AAPT2 aapt2-8.11.1-...-linux Daemon #0: Daemon startup failed
```

This script downloads the native AArch64 AAPT2 package and its dependencies from the Termux repository, assembles them under a separate prefix, creates a wrapper that uses the Bionic linker, and writes the override to `gradle.properties`:

```bash
bash scripts/setup-aapt2-arm.sh
bash scripts/setup-aapt2-arm.sh --prefix "$HOME/.aapt2-arm"
```

The default installation prefix is `/opt/aapt2-arm`.

Requirements: `curl`, `ar` (binutils), `tar` (xz), and access to `/system/bin/linker64` (Android environment).

This script is not needed on x86_64 hosts or in CI. Remove the `android.aapt2FromMavenOverride` line from `gradle.properties` to restore the default behavior.

## kotlin_sanity_check.py — Kotlin static checks

The script performs three validation layers (see its header comments for details):

1. Compare bracket balancing against the HEAD baseline.
2. Check comment and literal termination (nesting-aware; hard gate, exit code 1).
3. Audit known code smells using a regex pattern library; add new patterns when issues are found.

Layer 2 is particularly important: Kotlin block comments can be nested. If a KDoc comment contains a string such as `presets/*.json`, the `/*` sequence must be balanced with another `*/`. Otherwise, the remainder of the file is parsed as a comment. The compiler may report an unclosed comment along with misleading unresolved references or missing braces. Reported line numbers can point elsewhere, making the problem easy to mistake for a file-write race.

The closure check scans all 132 Kotlin files in about 0.7 seconds. The complete `--all --ci` check takes about 16 seconds (93% of that time is spent comparing bracket baselines with individual `git show` calls), still far less than a roughly three-minute compilation. ktlint and detekt do not catch these lexical errors.

```bash
python3 scripts/kotlin_sanity_check.py              # Check only modified Git working-tree files
python3 scripts/kotlin_sanity_check.py --all         # Check the entire repository
python3 scripts/kotlin_sanity_check.py --audit       # Audit code smells only
python3 scripts/kotlin_sanity_check.py --all --ci    # Same hard gate as CI; exit code 1 on failure
python3 scripts/kotlin_sanity_check.py a.kt b.kt     # Check explicitly named files
```

This check is part of CI in the Kotlin sanity check step of `.github/workflows/build.yml`, before tests and compilation. Run it locally before committing to catch lexical errors early.

## architecture_check.py — Module dependency direction

Section 2.2 of `AGENTS.md` defines the dependency direction for the seven Gradle modules. This script turns that documented convention into an executable hard gate: it parses `project(":X")` declarations in each module's `build.gradle.kts`, compares them with an allowlist, and fails with exit code 1 if a dependency is not allowed.

It also checks that the pure JVM module (`tool-compiler`) does not contain `import android.` statements. This is required for running its tests without the Android SDK.

```bash
python3 scripts/architecture_check.py
python3 scripts/architecture_check.py --verbose
```

The allowlist is defined in the script's `ALLOWED` constant and is based on section 2.2 of `AGENTS.md`. **When changing dependency direction, update AGENTS.md first and then update this script. A mismatch between the two is a defect.**

The check runs in CI after Kotlin sanity checks and before `assembleDebug`.

## restore_oa_msg_from_flow.py — Rebuild a session message log from token-flow records

This is a secondary recovery source for cases where `oa_msg_<sid>.json` has been reduced to only its session-header line (an empty-write incident).

Each line in the token-flow log `oa_flow_<sid>_<seq>.jsonl` contains a complete request body embedded in `reqText`. Its `input` field includes system/user/assistant messages and function_call/output entries. This script merges the inputs from all flow records and reconstructs the `oa_msg` event lines in the order of the most complete record, with contiguous sequence numbers from 0 to n-1.

```bash
python3 scripts/restore_oa_msg_from_flow.py <session_dir>            # Dry run; print statistics only
python3 scripts/restore_oa_msg_from_flow.py <session_dir> --write    # Write the result; back up the original as .broken.bak
```

Limitations: flow records cover only periods for which the logs still exist (old segments are removed when a segment exceeds 100 MB). Earlier history and assistant message bodies from before this tool was written to disk (when `respText` contained only the first frame) cannot be reconstructed.
