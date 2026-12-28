# Build Helper Scripts


## install-latest-release.sh — Download and install the latest Android release

Run this on the Android device (for example, from Termux):

```bash
bash scripts/install-latest-release.sh
```

The script downloads `agent-toolbox-android-n-release.apk` from the latest stable **GitHub Release** using the GitHub Releases API and verifies its `SHA256SUMS.txt` checksum when present.

- **App not installed:** skips all signing-certificate inspection and uninstall checks, then opens Android’s package installer (or installs directly with root).
- **App already installed, same signer:** updates in place and preserves app data.
- **App already installed, different or unknown signer:** warns that uninstalling deletes local app data, asks for confirmation, then installs the release.
- **Unrooted device:** launches Android’s normal uninstall and package-installer screens and waits for uninstall confirmation when necessary.
- **Rooted device:** uses `pm uninstall` / `pm install` directly.

Use `--yes` to skip the script’s mismatch/uninstall confirmation prompt. Android’s own installer confirmation still applies on unrooted devices.

Requirements: `curl` and `python3`. When an app is already installed, the script prefers `apksigner`; if unavailable, it falls back to v1/JAR certificate inspection with `keytool` or `openssl`. If no method can establish both signing identities, it assumes a mismatch. On unrooted Termux, `termux-open` is used to open the installer.

**Signing-key behavior:** the workflow retrieves `agent-toolbox-release.keystore` from the latest GitHub Release and validates that the `androiddebugkey` private-key entry is accessible. It reuses that key when valid. It generates a new random key only if the asset is absent, cannot be downloaded, or fails validation. The keystore is attached to each release so the next run can carry the same signing identity forward. This intentionally makes the signing key publicly accessible; it is not intended to provide publisher-identity protection. If a replacement key is needed, existing installations signed by the previous key will require uninstall/reinstall and lose local app data.

## watch-latest-release-run.sh — Find and monitor the newest release workflow run

From the repository checkout:

```bash
bash scripts/watch-latest-release-run.sh
bash scripts/watch-latest-release-run.sh --interval 5
bash scripts/watch-latest-release-run.sh --once
bash scripts/watch-latest-release-run.sh --repo mgood7124/agent-toolbox-kotlin
```

The script uses `gh run list --workflow release.yml` to discover the newest run, prints its URL and status, and polls until it completes. If a newer release run starts while monitoring, it automatically switches to that run. It exits 0 for a successful run and 1 for a failed, cancelled, or otherwise unsuccessful run. `--once` prints the current newest run without waiting.

Requirements: authenticated GitHub CLI (`gh`) with access to the repository, plus `jq`. The repository is inferred from the current checkout unless `--repo OWNER/REPO` is supplied.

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
