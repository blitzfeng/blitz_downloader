#!/bin/bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
case "${1:-}" in
  ""|reuse|prepare|watch) ;;
  *) echo "用法: native.sh [watch|reuse|prepare]" >&2; exit 2 ;;
esac
install_native() {
  local dest="$root/.nas-native"
  echo "850f7f41659da635851935497c0f848475cd1682451c9940dde9833cddfb7dbe  $1" | shasum -a 256 -c -
  echo "e3a994d82e644b03a792a930f574002658412f62407f5fee083f2555c5f23118  $2" | shasum -a 256 -c -
  mkdir -p "$dest/jniLibs/arm64-v8a" "$dest/assets"
  cp "$1" "$dest/jniLibs/arm64-v8a/libeasytier_android_jni.so"
  cp "$2" "$dest/assets/EasyTier-LGPL.txt"
}
if [ "${1:-}" = reuse ]; then
  src="$root/build/et-check/EasyTier-2.7.2"
  install_native "$src/target/aarch64-linux-android/release/libeasytier_android_jni.so" "$src/LICENSE"
  exit
fi
mkdir -p "$root/build/et-check"
cd "$root/build/et-check"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
if [ ! -e et.tgz ]; then
  curl -fsSL https://codeload.github.com/EasyTier/EasyTier/tar.gz/refs/tags/v2.7.2 -o et.tgz
fi
echo '0c8140d17cee4ffdba84b944219fd892f8883b460b01f5d40cd11811691efdc4  et.tgz' | shasum -a256 -c -
src="$PWD/EasyTier-2.7.2"
if [ "${1:-}" = watch ]; then
  # 东看看单独构建，保留下载器和验证包的标准库。
  mkdir -p watch
  tar -xzf et.tgz -C watch
  src="$PWD/watch/EasyTier-2.7.2"
  export CARGO_TARGET_DIR="$PWD/watch/target"
elif [ ! -d "$src" ]; then tar -xzf et.tgz; fi
if [ -d cargo/bin ]; then export RUSTUP_HOME="$PWD/rustup" CARGO_HOME="$PWD/cargo" RUSTUP_TOOLCHAIN=stable PATH="$PWD/cargo/bin:$PWD:$PATH"
fi
export NDK="$ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/darwin-x86_64"
export PROTOC_INCLUDE="$PWD/include"
export BINDGEN_EXTRA_CLANG_ARGS_aarch64_linux_android="--sysroot=$NDK/sysroot -nostdinc -isystem $NDK/lib/clang/18/include -isystem $NDK/sysroot/usr/include/aarch64-linux-android -isystem $NDK/sysroot/usr/include --target=aarch64-linux-android24"
export CC_aarch64_linux_android="$NDK/bin/aarch64-linux-android24-clang" AR_aarch64_linux_android="$NDK/bin/llvm-ar" CXX_aarch64_linux_android="$NDK/bin/aarch64-linux-android24-clang++"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_aarch64_linux_android" CARGO_PROFILE_RELEASE_LTO=false CARGO_PROFILE_RELEASE_OPT_LEVEL=1 CARGO_PROFILE_RELEASE_CODEGEN_UNITS=16 CARGO_PROFILE_RELEASE_DEBUG=0 CARGO_PROFILE_RELEASE_STRIP=symbols CARGO_NET_GIT_FETCH_WITH_CLI=true CARGO_HTTP_MULTIPLEXING=false
# 发布的库保留源码相对位置，去掉本地用户名和工作区绝对路径。
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 --remap-path-prefix=$PWD=/easytier-build"
export CFLAGS_aarch64_linux_android="-ffile-prefix-map=$PWD=/easytier-build"
cd "$src"
jni=easytier-contrib/easytier-android-jni
cp "$root/tools/nas-probe/network.rs" "$jni/src/blitz.rs"
grep -q '^mod blitz;' "$jni/src/lib.rs" || echo 'mod blitz;' >> "$jni/src/lib.rs"
sed -i.bak 's/LevelFilter::Debug/LevelFilter::Off/' "$jni/src/logger.rs"
if [ "${1:-}" = prepare ]; then exit; fi
if [ "${1:-}" = watch ]; then
  patch -p1 < "$root/tools/nas-probe/watch-loopback.patch"
  cp "$root/tools/nas-probe/watch_loopback.rs" easytier/src/watch_loopback.rs
  cp "$root/tools/nas-probe/watch_jni.rs" "$jni/src/watch_jni.rs"
  echo 'mod watch_jni;' >> "$jni/src/lib.rs"
  cargo build --locked --release -p easytier-android-jni --target aarch64-linux-android
  lib="$CARGO_TARGET_DIR/aarch64-linux-android/release/libeasytier_android_jni.so"
  echo "7554cf71ce5fc3c0f35fee603bd880f7bd5e9c049977ade279c0ce3b739ba895  $lib" | shasum -a 256 -c -
  dest="$root/.nas-watch-native/jniLibs/arm64-v8a"
  mkdir -p "$dest"
  cp "$lib" "$dest/"
  exit
fi
cargo build --locked --release -p easytier-android-jni --target aarch64-linux-android
install_native target/aarch64-linux-android/release/libeasytier_android_jni.so LICENSE
