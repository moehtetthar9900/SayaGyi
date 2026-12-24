#!/bin/bash
# Build SayaGyi's whisper.cpp JNI bridge (arm64-v8a, Android 10+ / API 29).
# Requires ../work/whisper.cpp and its build-whisper tree (static libs).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
WORK="${WORK:-$ROOT/../work}"
if [ ! -d "$WORK/whisper.cpp" ] || [ ! -d "$WORK/build-whisper" ]; then
  echo "whisper.cpp tree not found at $WORK" >&2
  echo "set WORK=/path/to/work containing whisper.cpp/ and build-whisper/ (see AGENTS.md)" >&2
  exit 1
fi
NDK="${ANDROID_NDK:-$HOME/Library/Android/sdk/ndk/27.1.12297006}"
TC="$NDK/toolchains/llvm/prebuilt/darwin-x86_64"
CXX="$TC/bin/aarch64-linux-android29-clang++"
STRIP="$TC/bin/llvm-strip"
OUT="$ROOT/app/jniLibs/arm64-v8a"
mkdir -p "$OUT"

echo "▸ libsayagyiwhisper.so"
"$CXX" -shared -fPIC -O2 -std=c++17 -fvisibility=hidden \
  -I"$WORK/whisper.cpp/include" -I"$WORK/whisper.cpp/ggml/include" \
  "$ROOT/app/jni/sayagyi_whisper.cpp" -o "$OUT/libsayagyiwhisper.so" \
  -Wl,--start-group \
  "$WORK/build-whisper/src/libwhisper.a" \
  "$WORK/build-whisper/src/libparakeet.a" \
  "$WORK/build-whisper/ggml/src/libggml.a" \
  "$WORK/build-whisper/ggml/src/libggml-cpu.a" \
  "$WORK/build-whisper/ggml/src/libggml-base.a" \
  -Wl,--end-group \
  -Wl,--exclude-libs,ALL -llog -lm -ldl 2>&1 | tail -5

"$STRIP" --strip-unneeded "$OUT/libsayagyiwhisper.so"
rm -f "$OUT/librpay2whisper.so"
ls -la "$OUT"
echo "✔ native engine built"
