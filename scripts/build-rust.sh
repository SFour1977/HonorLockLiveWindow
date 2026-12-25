#!/usr/bin/env bash
# 构建 Rust 核心（arm64-v8a）并同步到 app/src/main/jniLibs
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export RUSTUP_HOME="${RUSTUP_HOME:-$HOME/.rustup}"
export CARGO_HOME="${CARGO_HOME:-$HOME/.cargo}"
export PATH="$CARGO_HOME/bin:$PATH"

# 定位 Android NDK：优先 ANDROID_NDK_HOME / ANDROID_NDK_ROOT，其次 ANDROID_HOME/ndk/*
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK_DIR" ]; then
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    if [ -n "$sdk" ] && [ -d "$sdk/ndk" ]; then
      NDK_DIR="$(ls -d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
      [ -n "$NDK_DIR" ] && break
    fi
  done
fi
if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
  echo "未找到 Android NDK，请设置 ANDROID_NDK_HOME（例如 \$ANDROID_HOME/ndk/27.2.12479018）" >&2
  exit 1
fi

HOST_TAG="linux-x86_64"
[ "$(uname -s)" = "Darwin" ] && HOST_TAG="darwin-x86_64"
CLANG="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG/bin/aarch64-linux-android34-clang"
if [ ! -x "$CLANG" ]; then
  echo "找不到 NDK 链接器：$CLANG" >&2
  exit 1
fi
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"

cd "$ROOT/rustcore"
cargo build --release --target aarch64-linux-android
mkdir -p "$ROOT/app/src/main/jniLibs/arm64-v8a"
cp target/aarch64-linux-android/release/libhonorlive_core.so \
   "$ROOT/app/src/main/jniLibs/arm64-v8a/libhonorlive_core.so"
echo "OK: $ROOT/app/src/main/jniLibs/arm64-v8a/libhonorlive_core.so"