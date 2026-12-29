# Build & signing

All compilation and testing is designed to run in GitHub Actions; no local toolchain is required. The same steps can be reproduced locally if desired.

## Toolchain

| Component | Version |
|---|---|
| JDK | 17 (Temurin) |
| Gradle | 8.9 (no wrapper jar is committed; CI uses `gradle/actions/setup-gradle`) |
| Android Gradle Plugin | 8.7.3 |
| Kotlin + Compose compiler plugin | 2.0.21 |
| Compose BOM | 2024.10.01 |
| compileSdk / targetSdk | 35 |
| minSdk | 26 |
| NDK | r26b (`26.1.10909125`) |
| CMake | 3.22.1 |
| Go | 1.22.7 |
| hev-socks5-tunnel | 2.21.0 (`74a76b9eca60f34b72f333f8664d353a0c9adf20`) |
| gomobile / gobind | `golang.org/x/mobile@v0.0.0-20240806205939-81131f6468ab` (matches `go-core/go.mod`) |

## Build pipeline (performed by CI)

1. **Go core tests** (`go-core/`): `go mod tidy`, `go mod download`, `go vet ./...`, `go test -race -count=1 -timeout=10m ./...`.
   - `go-core/go.mod` intentionally has no committed `go.sum`; `go mod tidy` generates it in CI. Commit the generated `go.sum` after the first successful run to benefit from reproducibility/checksums.
2. **HEV native libraries**: `bash scripts/build-hev.sh`
   - clones `hev-socks5-tunnel` tag `2.21.0` (with submodules) into `build/hev-socks5-tunnel`;
   - runs `ndk-build` for `hev-socks5-tunnel` with four ABIs and flexible page sizes, targeting `android-26` to match the app's minSdk;
   - copies `libhev-socks5-tunnel.so` into `app/src/main/jniLibs/<abi>/`.
3. **Go AAR**: `bash scripts/build-go-core.sh`
   - installs `gomobile` and `gobind` at the pinned revision if missing;
   - `go mod tidy` (skip with `SKIP_GOMOD_TIDY=1`), `go mod download`;
   - `gomobile bind -javapkg=com.sharedpool.dnstt -target=android/arm64,android/arm,android/amd64,android/386 -androidapi 26 -ldflags="-s -w" -o app/libs/go-core.aar ./mobile` (the pinned x/mobile revision locates the NDK from `ANDROID_NDK_HOME`/`ANDROID_HOME`; `gomobile init` is not used because it has no `-ndk` flag in that revision and would install `gobind@latest`).
   - Generated Java package: `com.sharedpool.dnstt.mobile` (`Core`, `Protector`). Only the `./mobile` package is bound, so the exported `Protector` interface is declared in `mobile` and adapted to `pool.Protector` internally. Go `int` maps to Java `long`, so `Protector.Protect(fd int) bool` is `boolean protect(long fd)` in Kotlin.
4. **Gradle**: `gradle --no-daemon assembleDebug testDebugUnitTest` (release: `assembleRelease`).
   - CMake builds `libbadvpn-udpgw-jni.so` from `app/src/main/cpp/udpgw_bridge.c` for all four ABIs.
   - Gradle consumes `app/libs/go-core.aar` and the HEV `.so` files in `app/src/main/jniLibs/`.

Required Android environment for steps 2–4:

```bash
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/26.1.10909125
export PATH="$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools"
sdkmanager --install "platforms;android-35" "build-tools;35.0.0" "ndk;26.1.10909125" "cmake;3.22.1"
```

## CI workflow (`.github/workflows/ci.yml`)

- Triggered on pushes to `main`, pull requests and `workflow_dispatch`.
- `go` job: vet + race tests.
- `android` job (needs `go`): builds HEV, builds the Go AAR, assembles the debug APK, runs JVM unit tests, uploads `sharedpool-dnstt-debug-apk` (APK) and `sharedpool-dnstt-go-core-aar` artifacts.

## Release signing (`.github/workflows/release.yml`)

Triggered by tags matching `v*` (or manual `workflow_dispatch`, which only builds/verifies without publishing a release). Configure these repository secrets:

| Secret | Meaning |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | base64 of the PKCS12/JKS keystore file (`base64 -w0 release.keystore`) |
| `RELEASE_KEYSTORE_PASSWORD` | keystore password |
| `RELEASE_KEY_ALIAS` | key alias |
| `RELEASE_KEY_PASSWORD` | key password |

The workflow decodes the keystore to `$RUNNER_TEMP/release.keystore` and sets `RELEASE_KEYSTORE` to that path. `app/build.gradle.kts` reads `RELEASE_KEYSTORE` (path), `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`. If `RELEASE_KEYSTORE` is unset, the release variant falls back to the debug signing config and the workflow emits a warning; such an APK is **not** production-distributable.

Release build highlights:
- `isMinifyEnabled = true`, `isShrinkResources = true`; ProGuard keeps `com.sharedpool.dnstt.mobile.**`, `hev.htproxy.TProxyService` (required by HEV's JNI registration) and `com.sharedpool.dnstt.core.UdpgwNative`.
- Artifacts are attached to the GitHub Release with generated release notes.

Local equivalent:

```bash
export RELEASE_KEYSTORE=/secure/path/release.keystore
export RELEASE_KEYSTORE_PASSWORD=...
export RELEASE_KEY_ALIAS=...
export RELEASE_KEY_PASSWORD=...
gradle --no-daemon assembleRelease
```

Never commit keystores, passwords or `keystore.properties`.

## Versioning

- App `versionCode` / `versionName` live in `app/build.gradle.kts`.
- Go core version string is returned by `Core.Version()` (`go-core/mobile/core.go`) and displayed under Settings → Diagnostics.

## Troubleshooting

- **`app/libs/go-core.aar` missing** → run `scripts/build-go-core.sh` before Gradle. The AAR is git-ignored.
- **gomobile cannot find NDK** → ensure `ANDROID_NDK_HOME` is exported; `gomobile bind` reads it directly (do not run `gomobile init`, which in the pinned revision ignores NDK flags and upgrades `gobind`).
- **HEV `.so` missing for an ABI** → check the `ndk-build` output in `build/hev-socks5-tunnel/libs/<abi>/`; ensure the git submodules under `third-part/` were cloned (`git submodule update --init --recursive`).
- **`TProxyStartService` returns false** → read `logcat` for HEV lines; verify YAML fields (MTU / addresses) and that `libhev-socks5-tunnel.so` was packaged for the device ABI.
- **Go compile error after dependency update** → run `go mod tidy` in `go-core/` and commit `go.sum`; keep `gobind`/`gomobile` at the same `golang.org/x/mobile` revision as `go.mod`.
