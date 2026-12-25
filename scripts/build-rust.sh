#!/usr/bin/env bash
# 构建 v1.7.0 Rust 核心（arm64-v8a）并同步到 app/src/main/jniLibs
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export RUSTUP_HOME="${RUSTUP_HOME:-$HOME/.rustup}"
export CARGO_HOME="${CARGO_HOME:-$HOME/.cargo}"
export PATH="$CARGO_HOME/bin:$PATH"
cd "$ROOT/rustcore"
cargo build --release --target aarch64-linux-android
mkdir -p "$ROOT/app/src/main/jniLibs/arm64-v8a"
cp target/aarch64-linux-android/release/libhonorlive_core.so \
   "$ROOT/app/src/main/jniLibs/arm64-v8a/libhonorlive_core.so"
echo "OK: $ROOT/app/src/main/jniLibs/arm64-v8a/libhonorlive_core.so"
