#!/usr/bin/env bash
# Builds hev-socks5-tunnel 2.21.0 from source for all Android ABIs with
# ndk-build and copies libhev-socks5-tunnel.so into app/src/main/jniLibs/<abi>/.
#
# Requirements:
#   - ANDROID_NDK_HOME pointing at the installed NDK (contains ndk-build)
#   - git, network access for the initial clone (submodules included)
#
# Environment:
#   HEV_VERSION   default 2.21.0
#   HEV_SHA       default commit for 2.21.0 (74a76b9e...); set empty to use the tag as-is
#   ANDROID_ABIS  default "armeabi-v7a arm64-v8a x86 x86_64"
#   ANDROID_API   default 26 (application makefile platform)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
HEV_REPO="${HEV_REPO:-https://github.com/heiher/hev-socks5-tunnel.git}"
HEV_VERSION="${HEV_VERSION:-2.21.0}"
HEV_SHA="${HEV_SHA-74a76b9eca60f34b72f333f8664d353a0c9adf20}"
ANDROID_ABIS="${ANDROID_ABIS:-armeabi-v7a arm64-v8a x86 x86_64}"
ANDROID_API="${ANDROID_API:-26}"
BUILD_DIR="${HEV_BUILD_DIR:-${RUNNER_TEMP:+${RUNNER_TEMP}/hev-build-src}}"
BUILD_DIR="${BUILD_DIR:-${ROOT}/build/hev-socks5-tunnel}"
OUT_DIR="${ROOT}/app/src/main/jniLibs"

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  echo "error: ANDROID_NDK_HOME must point to the installed NDK" >&2
  exit 1
fi

NDK_BUILD="${ANDROID_NDK_HOME}/ndk-build"
if [ ! -x "$NDK_BUILD" ]; then
  if [ -f "${ANDROID_NDK_HOME}/ndk-build.cmd" ]; then
    NDK_BUILD="${ANDROID_NDK_HOME}/ndk-build.cmd"
  else
    echo "error: ndk-build not found under ANDROID_NDK_HOME=${ANDROID_NDK_HOME}" >&2
    exit 1
  fi
fi

if [ ! -d "${BUILD_DIR}/.git" ]; then
  echo "==> Cloning hev-socks5-tunnel ${HEV_VERSION}"
  rm -rf "$BUILD_DIR"
  mkdir -p "$(dirname "$BUILD_DIR")"
  git clone --recursive --branch "$HEV_VERSION" "$HEV_REPO" "$BUILD_DIR"
fi

if [ -n "$HEV_SHA" ]; then
  echo "==> Checking out pinned hev-socks5-tunnel ${HEV_SHA}"
  git -C "$BUILD_DIR" fetch --tags --force origin
  git -C "$BUILD_DIR" checkout --force "$HEV_SHA"
fi
git -C "$BUILD_DIR" submodule sync --recursive
git -C "$BUILD_DIR" submodule update --init --recursive --force

echo "==> Building libhev-socks5-tunnel.so (API ${ANDROID_API}, ABIs: ${ANDROID_ABIS})"
rm -rf "${BUILD_DIR}/libs" "${BUILD_DIR}/obj"
JOBS="$(nproc 2>/dev/null || echo 4)"
# Upstream's Application.mk hardcodes android-29; generate an otherwise
# equivalent application makefile so the prebuilt library matches our
# ANDROID_API and ABI list.
cat > "${BUILD_DIR}/sharedpool-application.mk" <<EOF
APP_OPTIM := release
APP_PLATFORM := android-${ANDROID_API}
APP_ABI := ${ANDROID_ABIS}
APP_CFLAGS := -O3
APP_SUPPORT_FLEXIBLE_PAGE_SIZES := true
NDK_TOOLCHAIN_VERSION := clang
EOF

"$NDK_BUILD" -j"${JOBS}" \
  NDK_PROJECT_PATH="$BUILD_DIR" \
  APP_BUILD_SCRIPT="${BUILD_DIR}/Android.mk" \
  NDK_APPLICATION_MK="${BUILD_DIR}/sharedpool-application.mk" \
  NDK_OUT="${BUILD_DIR}/obj" \
  NDK_LIBS_OUT="${BUILD_DIR}/libs" \
  hev-socks5-tunnel

for abi in $ANDROID_ABIS; do
  src="${BUILD_DIR}/libs/${abi}/libhev-socks5-tunnel.so"
  if [ ! -f "$src" ]; then
    echo "error: missing ${src}" >&2
    exit 1
  fi
  mkdir -p "${OUT_DIR}/${abi}"
  cp -f "$src" "${OUT_DIR}/${abi}/libhev-socks5-tunnel.so"
  echo "    installed ${OUT_DIR}/${abi}/libhev-socks5-tunnel.so"
done

echo "==> hev-socks5-tunnel libraries ready"
