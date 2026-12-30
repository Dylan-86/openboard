#!/bin/sh
# Builds libtinyasr_jni.so for Android into the directory $1. Needs Rust (https://rustup.rs) and NDK r23 or later in
# $ANDROID_NDK, by default the newest one of the SDK.
set -eu
out=$(mkdir -p "$1" && cd "$1" && pwd)
cd "$(dirname "$0")/native"
PATH="$PATH:$HOME/.cargo/bin"
ndk=${ANDROID_NDK:-$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)}
bin=$(echo "$ndk"/toolchains/llvm/prebuilt/*/bin)

build() { # ABI, Rust target, clang target, extra flags
    linker=CARGO_TARGET_$(echo "$2" | tr a-z- A-Z_)_LINKER
    rustup target add "$2" 2>/dev/null
    # 16 KB pages: required by some devices from Android 15 on
    env "$linker=$bin/${3}21-clang" RUSTFLAGS="-Clink-arg=-Wl,-z,max-page-size=16384 ${4-}" \
        cargo build --release --lib --locked --target "$2"
    mkdir -p "$out/$1"
    cp "target/$2/release/libtinyasr_jni.so" "$out/$1/"
}
build arm64-v8a aarch64-linux-android aarch64-linux-android
build armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi -Ctarget-feature=+neon
build x86_64 x86_64-linux-android x86_64-linux-android
