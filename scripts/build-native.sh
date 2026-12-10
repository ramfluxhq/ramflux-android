#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (c) 2026 Sylvode LLC
set -euo pipefail
# Product SDK and cbindgen header must be from the same checkout/build.
core="${RAMFLUX_CORE_DIR:?Set RAMFLUX_CORE_DIR to the product checkout with C ABI v2}"
ndk="${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to Android NDK r28 or newer}"
repo="$(cd "$(dirname "$0")/.." && pwd)"
out="${1:-$repo/core/sdk/build/generated/native}"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:?Set a persistent Cargo target directory}"
# One rustc on the hosted runner. The packaged profile stays ffi-release:
# opt-level 3, thin LTO, codegen-units=1. Local builds keep two jobs.
# A restored incremental cache makes that thin-LTO link run past the job limit.
# Incremental is only a compiler cache.
if [[ -n "${GITHUB_ACTIONS:-}" ]]; then
  export CARGO_BUILD_JOBS=1
  export CARGO_INCREMENTAL=0
  if [[ -d "$CARGO_TARGET_DIR" ]]; then
    find "$CARGO_TARGET_DIR" -depth -type d -name incremental -exec rm -rf {} +
  fi
else
  export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-2}"
fi
export ANDROID_NDK_HOME="$ndk"
case "${2:-build}" in
  check) action=check ;;
  build) action=build ;;
  *) echo 'Expected build or check' >&2; exit 1 ;;
esac
profile="${RAMFLUX_NATIVE_PROFILE:-release}"
case "$profile" in
  release|dev) ;;
  *) echo 'RAMFLUX_NATIVE_PROFILE must be release or dev' >&2; exit 1 ;;
esac
# Retain line tables for the separate symbol artifact, then strip only packaging copies.
# C ABI v2 refuses panic=abort. Shipping is ffi-release: release optimisation with unwind.
# The packaged marker stays "release"; dev remains the non-shipping local profile.
export CARGO_PROFILE_RELEASE_STRIP=none
export CARGO_PROFILE_RELEASE_DEBUG=line-tables-only
export CARGO_PROFILE_FFI_RELEASE_STRIP=none
export CARGO_PROFILE_FFI_RELEASE_DEBUG=line-tables-only
mkdir -p "$out/jniLibs/arm64-v8a" "$out/include" "$out/symbols/arm64-v8a" "$out/assets"
out="$(cd "$out" && pwd)"
python3 - "$core" "$repo" <<'PYDESC'
import hashlib,json,sys
from pathlib import Path
sdk, repo = map(Path,sys.argv[1:])
pin=json.loads((repo/'sdk-contract/descriptor.json').read_text())
assert hashlib.sha256((sdk/'crates/ramflux-protocol/src/message/descriptor.bin').read_bytes()).hexdigest()==pin['sha256'], 'pinned descriptor mismatch'
PYDESC
# cargo-ndk forwards 16 KB alignment and the stable SDK SONAME to the Rust shared library.
# rustc 1.99 has no `-C threads`; codegen-units stays the Cargo.toml value.
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS='-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384 -C link-arg=-Wl,-soname,libramflux_sdk.so'
# The pinned SDK packages its mobile SQLCipher/OpenSSL dependency.
cmp "$core/crates/ramflux-sdk/include/ramflux_sdk_methods.json" "$repo/sdk-contract/ramflux_sdk_methods.json"
profile_args=()
if [[ "$profile" == release ]]; then profile_args+=(--profile ffi-release); fi
ndk_args=(-t arm64-v8a --platform 28)
if [[ "$action" == build ]]; then ndk_args+=(-o "$out/jniLibs"); fi
echo "native cargo jobs=${CARGO_BUILD_JOBS} incremental=${CARGO_INCREMENTAL:-1} profile=${profile} codegen-units=${CARGO_PROFILE_FFI_RELEASE_CODEGEN_UNITS:-default}"
# The ${array[@]+...} form keeps an empty profile_args (dev profile) valid under bash 3.2 with set -u.
(cd "$core" && cargo ndk "${ndk_args[@]}" "$action" --jobs "$CARGO_BUILD_JOBS" -p ramflux-sdk --lib --features card-runtime --locked ${profile_args[@]+"${profile_args[@]}"})
if [[ "$action" == check ]]; then exit 0; fi
# cargo-ndk also copies the ramflux-card cdylib, whose SONAME is libramflux_sdk.so and whose card ABI the SDK already
# exports. Packaging keeps only the SDK library (and the fixture library in the realrun build); a stale copy is removed.
rm -f "$out/jniLibs/arm64-v8a/libramflux_card.so" "$out/symbols/arm64-v8a/libramflux_card.so.dbg"
cp "$CARGO_TARGET_DIR/include/ramflux_sdk.h" "$out/include/ramflux_sdk.h"
# The standalone card header is included by ramflux_sdk.h when RAMFLUX_WITH_CARD_RUNTIME is defined (realrun card gallery).
cp "$core/crates/ramflux-card/include/ramflux_card.h" "$out/include/ramflux_card.h"
# The test-only card fixture library exists only when asked for; a previous one is removed so it cannot be packaged.
card_fixture=0
rm -rf "$out/card-fixture"
if [[ "${RAMFLUX_CARD_FIXTURE:-0}" == 1 ]]; then card_fixture=1; fi
cmake_bin="${ANDROID_HOME:?Set ANDROID_HOME}/cmake/3.22.1/bin/cmake"
"$cmake_bin" -S "$repo/core/sdk/src/main/cpp" -B "$out/cmake" -G Ninja \
  -DCMAKE_MAKE_PROGRAM="$ANDROID_HOME/cmake/3.22.1/bin/ninja" \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DCMAKE_BUILD_TYPE=RelWithDebInfo \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static \
  -DRAMFLUX_NATIVE_DIR="$out/jniLibs" -DRAMFLUX_HEADER_DIR="$out/include" -DRAMFLUX_CARD_FIXTURE="$([[ $card_fixture == 1 ]] && echo ON || echo OFF)" \
  -DCMAKE_LIBRARY_OUTPUT_DIRECTORY="$out/unstripped/arm64-v8a"
"$cmake_bin" --build "$out/cmake" --parallel 2
cp "$out/unstripped/arm64-v8a/libramflux_android.so" "$out/jniLibs/arm64-v8a/libramflux_android.so"
if [[ "$card_fixture" == 1 ]]; then
  mkdir -p "$out/card-fixture/arm64-v8a"
  cp "$out/unstripped/arm64-v8a/libramflux_card_fixture.so" "$out/card-fixture/arm64-v8a/libramflux_card_fixture.so"
fi
host_tools=("$ndk"/toolchains/llvm/prebuilt/*/bin)
[[ ${#host_tools[@]} == 1 ]] || { echo 'Expected one NDK host toolchain' >&2; exit 1; }
objdump="${host_tools[0]}/llvm-objdump"
libraries=("$out/jniLibs/arm64-v8a/"*.so)
if [[ "$card_fixture" == 1 ]]; then libraries+=("$out/card-fixture/arm64-v8a/"*.so); fi
for library in "${libraries[@]}"; do
  symbol_file="$out/symbols/arm64-v8a/$(basename "$library").dbg"
  "${host_tools[0]}/llvm-objcopy" --only-keep-debug "$library" "$symbol_file"
  "${host_tools[0]}/llvm-strip" --strip-unneeded "$library"
  "${host_tools[0]}/llvm-objcopy" --add-gnu-debuglink="$symbol_file" "$library"
  "$objdump" -p "$library" | python3 "$repo/scripts/check-elf-alignment.py"
done
printf '%s\n' "$profile" > "$out/assets/ramflux-native-profile.txt"
