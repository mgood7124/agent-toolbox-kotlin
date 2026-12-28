# JNI Native Runtime

This directory contains prebuilt native runtime components for Android ARM64. The app uses them through tools such as `run_bash`.

## Directory structure

```
jni/
├── bash/                # Statically linked Bash 5.2.37 for Android
│   └── bash             # ARM64 ELF binary
└── git/                 # Statically linked Git 2.55.0 for Android (HTTPS support)
    ├── git              # Git executable
    ├── git-remote-https # HTTPS transport helper (includes libcurl + OpenSSL)
    └── README.md        # Build notes
```

## Bundled tools

| Tool | Path | Purpose | Build / source |
|---|---|---|---|
| Bash 5.2.37 | `app/jni/bash/bash` | On-device shell command execution | Statically compiled with the NDK |
| Git 2.55.0 (+HTTPS) | `app/jni/git/git` + `app/jni/git/git-remote-https` | On-device Git operations (HTTPS clone/push/fetch) | NDK cross-compilation (statically linked OpenSSL + libcurl) |

## Integration

### Bash
- Path: `app/jni/bash/bash`
- The `run_bash` tool tries Termux Bash first and falls back to the bundled binary when Termux is unavailable.

### Git
- Paths: `app/jni/git/git` and `app/jni/git/git-remote-https`
- Installing Git in Termux is recommended: `apt install git` (provides the full Git ecosystem).
- Note: `git-remote-https` is a separate ELF executable. Git's remote-helper mechanism requires it to be independently executable.
- HTTPS support: OpenSSL and libcurl are statically linked, enabling clone/fetch/push directly.
