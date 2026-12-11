#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
NDK_BIN="${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$NDK_BIN/armv7a-linux-androideabi26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$NDK_BIN/x86_64-linux-android26-clang"
build_dir="$(mktemp -d)"
trap 'rm -rf -- "$build_dir"' EXIT
page_flag='-Clink-arg=-Wl,-z,max-page-size=16384'
if [[ -n "${CARGO_ENCODED_RUSTFLAGS:-}" ]]; then
 export CARGO_ENCODED_RUSTFLAGS="${CARGO_ENCODED_RUSTFLAGS}"$'\x1f'"${page_flag}"
else
 export CARGO_ENCODED_RUSTFLAGS="$page_flag"
fi
for item in 'aarch64-linux-android arm64-v8a' 'armv7-linux-androideabi armeabi-v7a' 'x86_64-linux-android x86_64'; do
 read -r target abi <<< "$item"
 cargo build --locked --release --target "$target" --target-dir "$build_dir"
 library="$build_dir/$target/release/libvolna_core.so"
 "$NDK_BIN/llvm-objdump" -p "$library" | awk '/^[[:space:]]*LOAD / {found=1; split($NF, a, "\*"); if (a[3] < 14) bad=1} END {exit !found || bad}'
done
for item in 'aarch64-linux-android arm64-v8a' 'armv7-linux-androideabi armeabi-v7a' 'x86_64-linux-android x86_64'; do
 read -r target abi <<< "$item"
 mkdir -p "../app/src/main/jniLibs/$abi"
 cp "$build_dir/$target/release/libvolna_core.so" "../app/src/main/jniLibs/$abi/"
done
