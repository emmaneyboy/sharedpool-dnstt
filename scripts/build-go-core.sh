#!/usr/bin/env bash
# Builds the gomobile AAR (app/libs/go-core.aar) from go-core/mobile.
#
# Mirrors the proven multdnstt workflow:
#   go mod tidy -> (optional tests) -> go get golang.org/x/mobile/bind@latest
#   -> install gomobile/gobind @latest -> gomobile init || true -> gomobile bind
#
# Requirements:
#   - Go (stable) on PATH
#   - ANDROID_HOME and ANDROID_NDK_HOME set
#
# Environment:
#   GOMOBILE_TARGETS   default android/arm,android/arm64,android/386,android/amd64
#   ANDROID_API        default 26 (must match the app's minSdk)
#   SKIP_GOMOD_TIDY=1  skip `go mod tidy`
#   RUN_GO_TESTS=1     run `go test ./...` before binding
#   GOBIN              where gomobile/gobind are installed (default: temp/go-bin)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CORE_DIR="${ROOT}/go-core"
OUT_DIR="${ROOT}/app/libs"
OUT_AAR="${OUT_DIR}/go-core.aar"

GOMOBILE_TARGETS="${GOMOBILE_TARGETS:-android/arm,android/arm64,android/386,android/amd64}"
ANDROID_API="${ANDROID_API:-26}"

if [ -z "${ANDROID_HOME:-}" ] && [ -n "${ANDROID_SDK_ROOT:-}" ]; then
  export ANDROID_HOME="${ANDROID_SDK_ROOT}"
fi
if [ -z "${ANDROID_HOME:-}" ]; then
  echo "error: ANDROID_HOME is not set" >&2
  exit 1
fi
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "${ANDROID_NDK_HOME}" ]; then
  echo "error: ANDROID_NDK_HOME is not set or missing (${ANDROID_NDK_HOME:-unset})" >&2
  exit 1
fi
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"

cd "$CORE_DIR"

if [ "${SKIP_GOMOD_TIDY:-0}" != "1" ]; then
  echo "==> go mod tidy"
  go mod tidy
fi
if [ "${RUN_GO_TESTS:-0}" = "1" ]; then
  echo "==> go test ./..."
  go test -count=1 -timeout=10m ./...
fi

echo "==> Align golang.org/x/mobile with the tooling version"
go get golang.org/x/mobile/bind@latest

export GOBIN="${GOBIN:-${RUNNER_TEMP:-${TMPDIR:-/tmp}}/go-bin}"
mkdir -p "$GOBIN"
export PATH="${GOBIN}:${PATH}"
echo "==> Installing gomobile and gobind into ${GOBIN}"
go install golang.org/x/mobile/cmd/gomobile@latest
go install golang.org/x/mobile/cmd/gobind@latest

# `gomobile init` builds optional OpenAL components and is a no-op for our pure
# Go package; the latest release may not need it, so failures are non-fatal.
"$GOBIN/gomobile" init || true

mkdir -p "$OUT_DIR"
rm -f "$OUT_AAR"

echo "==> gomobile bind -> ${OUT_AAR} (targets=${GOMOBILE_TARGETS}, api=${ANDROID_API})"
"$GOBIN/gomobile" bind -v \
  -target="$GOMOBILE_TARGETS" \
  -androidapi "$ANDROID_API" \
  -ldflags="-s -w" \
  -trimpath \
  -javapkg=com.sharedpool.dnstt \
  -o "$OUT_AAR" \
  ./mobile

if [ ! -f "$OUT_AAR" ]; then
  echo "error: gomobile did not produce ${OUT_AAR}" >&2
  exit 1
fi
ls -lh "$OUT_AAR"
echo "==> go-core AAR ready"
