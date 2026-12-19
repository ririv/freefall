#!/usr/bin/env bash
set -euo pipefail
android="$(cd "$(dirname "$0")/.." && pwd)"
clients="$(dirname "$android")"
export CARGO_TARGET_DIR="$android/native/build/target"
manifest="$clients/Cargo.toml"
case "${1:-}" in
  host)
    : "${JAVA_HOME:?Set JAVA_HOME to JDK 17}"
    case "$(uname -s)" in
      Linux) os=linux; extension=so; flags=(-shared -ldl -lpthread -lm -lrt -lutil) ;;
      Darwin) os=darwin; extension=dylib; flags=(-dynamiclib -framework Security -framework CoreFoundation) ;;
      *) echo "Host JNI build requires Linux or macOS" >&2; exit 1 ;;
    esac
    cargo build --locked --manifest-path "$manifest" --release -p freefall-android-core
    dest="$android/app/build/nativeTest"; mkdir -p "$dest"
    cc -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/$os" \
      "$android/native/bridge.c" "$CARGO_TARGET_DIR/release/libfreefall_android_core.a" \
      "${flags[@]}" -o "$dest/libfreefall_android.$extension"
    ;;
  android)
    ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
    if [[ -z "$ndk" ]]; then
      sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
      ndk="$sdk/ndk/27.2.12479018"
    fi
    case "$(uname -s)" in
      Linux) host=linux-x86_64 ;;
      Darwin) host=darwin-x86_64 ;;
      *) echo "NDK build requires Linux or macOS" >&2; exit 1 ;;
    esac
    bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
    test -d "$bin" || { echo "Install NDK 27.2.12479018 or set ANDROID_NDK_HOME" >&2; exit 1; }
    for spec in "aarch64-linux-android arm64-v8a" "x86_64-linux-android x86_64"; do
      read -r target abi <<< "$spec"
      linker="$bin/${target}30-clang"
      key="CARGO_TARGET_$(echo "$target" | tr '[:lower:]-' '[:upper:]_')_LINKER"
      env "$key=$linker" cargo build --locked --manifest-path "$manifest" --release -p freefall-android-core --target "$target"
      dest="$android/app/build/generated/freefallJniLibs/$abi"; mkdir -p "$dest"
      "$linker" -shared -fPIC -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 \
        "$android/native/bridge.c" "$CARGO_TARGET_DIR/$target/release/libfreefall_android_core.a" \
        -llog -ldl -lm -landroid -o "$dest/libfreefall_android.so"
    done
    ;;
  *) echo "Usage: $0 host|android" >&2; exit 2 ;;
esac
