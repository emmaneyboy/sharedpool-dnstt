#!/usr/bin/env bash
# Builds the gomobile AAR (app/libs/go-core.aar) from go-core/mobile.
#
# Requirements:
#   - Go 1.22.x on PATH
#   - ANDROID_HOME and ANDROID_NDK_HOME set (NDK r26b / 26.1.10909125)
#   - gomobile + gobind on PATH matching go.mod's golang.org/x/mobile revision
#
# Set SKIP_GOMOD_TIDY=1 to skip `go mod tidy` if go.sum is already committed.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CORE_DIR="${ROOT}/go-core"
OUT_DIR="${ROOT}/app/libs"
OUT_AAR="${OUT_DIR}/go-core.aar"
MOBILE_MODULE="${MOBILE_MODULE:-golang.org/x/mobile}"
MOBILE_VERSION="${MOBILE_VERSION:-v0.0.0-20240806205939-81131f6468ab}"

if [ -z "${ANDROID_HOME:-}" ] && [ -n "${ANDROID_SDK_ROOT:-}" ]; then
  export ANDROID_HOME="${ANDROID_SDK_ROOT}"
fi
if [ -z "${ANDROID_HOME:-}" ]; then
  echo "error: ANDROID_HOME is not set" >&2
  exit 1
fi
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  echo "error: ANDROID_NDK_HOME is not set (expected NDK r26b)" >&2
  exit 1
fi

GOBIN_DIR="${GOBIN:-$(go env GOPATH)/bin}"
export PATH="${GOBIN_DIR}:${PATH}"

ensure_tool() {
  local name="$1"
  if ! command -v "$name" >/dev/null 2>&1; then
    echo "==> Installing ${name} (${MOBILE_MODULE}@${MOBILE_VERSION})"
    (cd "$CORE_DIR" && go install "${MOBILE_MODULE}/cmd/${name}@${MOBILE_VERSION}")
  fi
  echo "    using $(command -v "$name")"
}

ensure_tool gomobile
ensure_tool gobind

cd "$CORE_DIR"
if [ "${SKIP_GOMOD_TIDY:-0}" != "1" ]; then
  echo "==> go mod tidy"
  go mod tidy
fi
echo "==> go mod download"
go mod download

# Note: `gomobile init` is intentionally not invoked. In the pinned x/mobile
# revision it has no -ndk flag and force-installs gobind@latest, which could
# drift from go.mod. `gomobile bind` locates the NDK via ANDROID_NDK_HOME /
# ANDROID_HOME by itself.
if [ ! -d "$ANDROID_NDK_HOME" ]; then
  echo "error: ANDROID_NDK_HOME=${ANDROID_NDK_HOME} is not a directory" >&2
  exit 1
fi
echo "==> NDK: ${ANDROID_NDK_HOME}"

mkdir -p "$OUT_DIR"
rm -f "$OUT_AAR"

echo "==> gomobile bind -> ${OUT_AAR}"
# Android API 26 matches the app's minSdk. -trimpath + -s -w keep the AAR
# smaller and avoid embedding local build paths.
gomobile bind \
  -v \
  -trimpath \
  -javapkg=com.sharedpool.dnstt \
  -target=android/arm64,android/arm,android/amd64,android/386 \
  -androidapi 26 \
  -ldflags="-s -w" \
  -o "$OUT_AAR" \
  ./mobile

if [ ! -f "$OUT_AAR" ]; then
  echo "error: gomobile did not produce ${OUT_AAR}" >&2
  exit 1
fi
ls -lh "$OUT_AAR"
echo "==> go-core AAR ready"
