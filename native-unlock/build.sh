#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
abi=aarch64-linux-android
out=../app/src/main/jniLibs/arm64-v8a
mkdir -p "$out"
export CC_aarch64_linux_android=clang AR_aarch64_linux_android=llvm-ar
cargo build --locked --target "$abi" --release
linker="$(rustc --print sysroot)/lib/rustlib/$(rustc -vV | sed -n 's/^host: //p')/bin/rust-lld"
# Link against Bionic's public API. Only the DT_NEEDED name is packaged.
"$linker" -flavor gnu -shared -soname libc.so -m aarch64elf --format=binary /dev/null -o target/libc.so
"$linker" -flavor gnu -shared -soname libstoic_unlock.so --no-as-needed target/libc.so --gc-sections --strip-all -z max-page-size=16384 -z relro -z now --version-script=exports.map -u Java_dev_stoic_journal_NativeUnlock_derive "target/$abi/release/libstoic_unlock.a" -o "$out/libstoic_unlock.so"
readelf -Ws "$out/libstoic_unlock.so" | grep -E 'UND|Java_'
