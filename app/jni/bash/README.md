# Bash for Android - arm64

This directory contains a prebuilt, statically linked ARM64 Android Bash binary.

## Files

- `bash` — Bash 5.2.37, statically linked for ARM64, 1.7 MB (stripped).

## Building from source

Build with NDK r27d, Clang 18.0.4, and API 34:

```bash
CC=clang.exe --target=aarch64-linux-android34
CFLAGS="-O2 -fPIE" LDFLAGS="-static -fPIE"
./configure --host=aarch64-linux-android --enable-static-link
make -j4
```

## Usage

Push the binary to a device:

```bash
adb push app/jni/bash/bash /data/local/tmp/
adb shell chmod +x /data/local/tmp/bash
adb shell /data/local/tmp/bash
```

Alternatively, reference it from CMakeLists.txt as a native tool:

```cmake
set(BASH_PATH "${CMAKE_SOURCE_DIR}/../jni/bash/bash")
```
