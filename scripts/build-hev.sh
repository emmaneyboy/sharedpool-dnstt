#!/usr/bin/env bash
# Builds hev-socks5-tunnel from source for all Android ABIs with ndk-build and
# copies libhev-socks5-tunnel.so into app/src/main/jniLibs/<abi>/.
#
# The invocation mirrors the proven multdnstt workflow: the repo (with
# submodules) is copied to <temp>/hev-build/jni and ndk-build is run from
# <temp>/hev-build with APP_PLATFORM / APP_ABI / APP_CFLAGS passed on the
# command line (no custom NDK_APPLICATION_MK).
#
# Requirements:
#   - ANDROID_NDK_HOME pointing at the installed NDK (contains ndk-build)
#   - git, network access for the clone (submodules included)
#
# Environment:
#   HEV_VERSION   default 2.21.0
#   HEV_SHA       default commit for 2.21.0; set empty to use the tag as-is
#   ANDROID_ABIS  default "arm64-v8a armeabi-v7a x86 x86_64"
#   ANDROID_API   default 26
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
HEV_REPO="${HEV_REPO:-https://github.com/heiher/hev-socks5-tunnel.git}"
HEV_VERSION="${HEV_VERSION:-2.21.0}"
HEV_SHA="${HEV_SHA-74a76b9eca60f34b72f333f8664d353a0c9adf20}"
ANDROID_ABIS="${ANDROID_ABIS:-arm64-v8a armeabi-v7a x86 x86_64}"
ANDROID_API="${ANDROID_API:-26}"
TMP_ROOT="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
SRC_DIR="${HEV_SRC_DIR:-${TMP_ROOT}/hev-src}"
BUILD_DIR="${HEV_BUILD_DIR:-${TMP_ROOT}/hev-build}"

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  echo "error: ANDROID_NDK_HOME must point to the installed NDK" >&2
  exit 1
fi
if [ ! -x "${ANDROID_NDK_HOME}/ndk-build" ]; then
  echo "error: ndk-build not found at ${ANDROID_NDK_HOME}/ndk-build" >&2
  exit 1
fi

echo "==> Cloning hev-socks5-tunnel ${HEV_VERSION} (${HEV_REPO})"
rm -rf "$SRC_DIR" "$BUILD_DIR"
git clone --recursive --branch "$HEV_VERSION" "$HEV_REPO" "$SRC_DIR"

if [ -n "$HEV_SHA" ]; then
  echo "==> Checking out pinned hev-socks5-tunnel ${HEV_SHA}"
  git -C "$SRC_DIR" fetch --tags --force origin
  git -C "$SRC_DIR" checkout --force "$HEV_SHA"
  git -C "$SRC_DIR" submodule sync --recursive
  git -C "$SRC_DIR" submodule update --init --recursive --force
fi

mkdir -p "$BUILD_DIR"
cp -a "$SRC_DIR" "$BUILD_DIR/jni"

echo "==> Building libhev-socks5-tunnel.so (API ${ANDROID_API}, ABIs: ${ANDROID_ABIS})"
(
  cd "$BUILD_DIR"
  "${ANDROID_NDK_HOME}/ndk-build" \
    NDK_PROJECT_PATH=. \
    APP_BUILD_SCRIPT=./jni/Android.mk \
    APP_PLATFORM="android-${ANDROID_API}" \
    APP_ABI="$ANDROID_ABIS" \
    APP_CFLAGS="-O3 -DANDROID"
)

for ABI in $ANDROID_ABIS; do
  SRC="${BUILD_DIR}/libs/${ABI}/libhev-socks5-tunnel.so"
  if [ ! -s "$SRC" ]; then
    echo "error: missing ${SRC}" >&2
    echo "--- available outputs ---" >&2
    find "${BUILD_DIR}/libs" -maxdepth 3 -type f 2>/dev/null >&2 || true
    exit 1
  fi
  DEST="${ROOT}/app/src/main/jniLibs/${ABI}/libhev-socks5-tunnel.so"
  mkdir -p "$(dirname "$DEST")"
  cp -f "$SRC" "$DEST"
  file "$DEST" || true
done

echo "==> hev-socks5-tunnel libraries ready"
