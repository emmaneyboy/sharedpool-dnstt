# Build & signing

All compilation and testing runs in GitHub Actions; no local toolchain is required. The workflows follow the same proven layout as the earlier `multdnsttmini` project (single-source-of-truth env block, explicit SDK/NDK install, isolated Gradle wrapper generation, gomobile binding verification, keystore materialisation from secrets).

## Toolchain

| Component | Version |
|---|---|
| JDK | 17 (Temurin) |
| Gradle | 8.10.2 (no wrapper is committed; CI generates it in an isolated directory) |
| Android Gradle Plugin | 8.7.3 |
| Kotlin + Compose compiler plugin | 2.0.21 |
| Compose BOM | 2024.10.01 |
| compileSdk / targetSdk | 35 |
| minSdk | 26 |
| NDK | 28.2.13676358 |
| CMake | 3.22.1 |
| Go | `stable` (CI) |
| hev-socks5-tunnel | 2.21.0 (`74a76b9eca60f34b72f333f8664d353a0c9adf20`) |
| gomobile / gobind | installed at `@latest` and kept in sync with `golang.org/x/mobile/bind@latest` |

## Build pipeline (performed by CI)

Workflow env (shared by `ci.yml` and `release.yml`):

```yaml
GO_VERSION: 'stable'
GOMOBILE_TARGETS: 'android/arm,android/arm64,android/386,android/amd64'
ANDROID_ABIS: 'arm64-v8a armeabi-v7a x86 x86_64'
ANDROID_API: '26'
HEV_VERSION: '2.21.0'
NDK_VERSION: '28.2.13676358'
GRADLE_VERSION: '8.10.2'
```

1. **Go job** (`go-core/`): `go mod tidy`, `go mod download`, `go vet ./...`, `go test -race -count=1 -timeout=10m ./...`.
   - `go-core/go.mod` intentionally has no committed `go.sum`; `go mod tidy` generates it in CI. Commit the generated `go.sum` after the first successful run for reproducibility/checksums.
2. **HEV native libraries**: `bash scripts/build-hev.sh`
   - clones `hev-socks5-tunnel` tag `2.21.0` (with submodules) into a temp dir, checks out the pinned SHA, and copies the tree to `<temp>/hev-build/jni`;
   - runs `<ndk>/ndk-build` from `<temp>/hev-build` with `NDK_PROJECT_PATH=. APP_BUILD_SCRIPT=./jni/Android.mk APP_PLATFORM=android-${ANDROID_API} APP_ABI="$ANDROID_ABIS" APP_CFLAGS="-O3 -DANDROID"` (the same invocation used successfully by the previous project);
   - copies `libs/<abi>/libhev-socks5-tunnel.so` into `app/src/main/jniLibs/<abi>/`; HEV's `Android.mk` already links with `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`; the workflow verifies each file with `test -s` and `file`.
3. **Go AAR**: `bash scripts/build-go-core.sh`
   - `go mod tidy`; optional `go test ./...` when `RUN_GO_TESTS=1` (set in the release workflow);
   - `go get golang.org/x/mobile/bind@latest`, installs `gomobile` and `gobind` at `@latest` into `$GOBIN`, runs `gomobile init || true`;
   - `gomobile bind -v -target="$GOMOBILE_TARGETS" -androidapi "$ANDROID_API" -ldflags="-s -w" -trimpath -javapkg=com.sharedpool.dnstt -o app/libs/go-core.aar ./mobile`.
   - Generated Java package: `com.sharedpool.dnstt.mobile` (`Core`, `Protector`). Only the `./mobile` package is bound, so the exported `Protector` interface is declared in `mobile` and adapted to `pool.Protector` internally. Go `int` maps to Java `long`, so `Protector.Protect(fd int) bool` is `boolean protect(long fd)` in Kotlin.
   - The workflow then unzips `classes.jar` and asserts `com/sharedpool/dnstt/mobile/Core.class`, `com/sharedpool/dnstt/mobile/Protector.class` and `jni/<abi>/libgojni.so` for every ABI.
4. **Gradle wrapper**: generated in an empty temp project (`gradle wrapper --gradle-version "$GRADLE_VERSION" --distribution-type bin`) and copied into the workspace, so wrapper generation never configures the real build or resolves project plugins.
5. **Gradle**: `./gradlew assembleDebug testDebugUnitTest --no-daemon --stacktrace` (release: `./gradlew assembleRelease ... -PversionName=... -PversionCode=...`).
   - CMake builds `libbadvpn-udpgw-jni.so` from `app/src/main/cpp/udpgw_bridge.c` for all four ABIs.
   - Gradle consumes `app/libs/go-core.aar` and the HEV `.so` files in `app/src/main/jniLibs/`.

Required Android environment for steps 2–5:

```bash
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/28.2.13676358
export PATH="$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools"
sdkmanager --install "platforms;android-35" "build-tools;35.0.0" "cmake;3.22.1" "ndk;28.2.13676358"
```

## CI workflow (`.github/workflows/ci.yml`)

- Name "Build debug APK"; triggered on pushes to any branch, pull requests and `workflow_dispatch`; concurrency group `debug-${{ github.ref }}`.
- `go` job: vet + race tests (fast feedback on Go compile/test failures).
- `android` job (needs `go`): `android-actions/setup-android@v3` with `packages: 'platform-tools'` and license acceptance, then explicit `sdkmanager` install of platform 35, build-tools 35.0.0, CMake 3.22.1 and NDK 28.2.13676358; builds HEV, builds the Go AAR, verifies gomobile bindings, generates the Gradle wrapper, compiles the debug APK and runs JVM unit tests, uploads `sharedpool-dnstt-debug-apk` and `sharedpool-dnstt-go-core-aar` artifacts.

## Release workflow (`.github/workflows/release.yml`)

Name "Signed tag release"; triggered by tags matching `v*` (manual `workflow_dispatch` builds and verifies without publishing a release). Configure these repository secrets (same names as the previous project):

| Secret | Meaning |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | base64 of the PKCS12/JKS keystore file (`base64 -w0 release.jks`) |
| `ANDROID_STORE_PASSWORD` | keystore password |
| `ANDROID_KEY_ALIAS` | key alias |
| `ANDROID_KEY_PASSWORD` | key password |

Steps:
1. Materialize the keystore at `$RUNNER_TEMP/release.jks` (chmod 600) and export `ANDROID_KEYSTORE_FILE`, `ANDROID_STORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` via `GITHUB_ENV`. Missing secrets fail fast (`: "${VAR:?message}"`).
2. Build HEV, build the Go AAR (with `RUN_GO_TESTS=1`), verify gomobile bindings, generate the Gradle wrapper.
3. Determine version: tag `vX.Y.Z` → `VERSION_NAME=X.Y.Z`, otherwise `0.0.0-dev.<run_number>`; `VERSION_CODE=<run_number>`. Passed as `-PversionName` / `-PversionCode` to Gradle (`app/build.gradle.kts` defaults to `1.0.0` / `1`).
4. `./gradlew assembleRelease --no-daemon --stacktrace -PversionName=... -PversionCode=...`.
5. Verify every release APK with `apksigner verify --print-certs`.
6. Copy APK(s) to `dist/sharedpool-dnstt-${VERSION_NAME}.apk`, remove signing material with `if: always()`, upload the artifact (`actions/upload-artifact@v7`), and publish a GitHub Release with `softprops/action-gh-release@v3` (name `SharedPool DNSTT Android <tag>`, generated release notes, prerelease when the tag contains `-`).

Release build highlights:
- `isMinifyEnabled = true`, `isShrinkResources = true`; ProGuard keeps `go.**`, `com.sharedpool.dnstt.**` (gomobile facade + proxies), `hev.htproxy.TProxyService` (required by HEV's JNI registration) and `com.sharedpool.dnstt.core.UdpgwNative`.
- `app/build.gradle.kts` accepts the CI variables (`ANDROID_KEYSTORE_FILE`, `ANDROID_STORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) and local aliases (`RELEASE_KEYSTORE`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`). When no keystore is set, the release variant falls back to debug signing.

Local equivalent:

```bash
export ANDROID_KEYSTORE_FILE=/secure/path/release.jks   # or RELEASE_KEYSTORE=...
export ANDROID_STORE_PASSWORD=...
export ANDROID_KEY_ALIAS=...
export ANDROID_KEY_PASSWORD=...
./gradlew assembleRelease -PversionName=1.0.0 -PversionCode=1
```

Never commit keystores, passwords or `keystore.properties`.

## Versioning

- Defaults live in `app/build.gradle.kts` (`1.0.0` / `1`); CI overrides them with `-PversionName` / `-PversionCode`.
- Go core version string is returned by `Core.Version()` (`go-core/mobile/core.go`) and displayed under Settings → Diagnostics.

## Troubleshooting

- **`app/libs/go-core.aar` missing** → run `scripts/build-go-core.sh` before Gradle. The AAR is git-ignored.
- **`go get golang.org/x/mobile/bind@latest` changed go.mod in the runner** → expected; the tooling and `x/mobile` module are kept in lockstep in CI only. Commit the updated `go.mod`/`go.sum` if you want local builds to match CI exactly.
- **gomobile cannot find NDK** → ensure `ANDROID_NDK_HOME` is exported and points at an installed NDK directory (the workflows install `ndk;${NDK_VERSION}` explicitly).
- **HEV `.so` missing for an ABI** → check the `ndk-build` output in the temp build dir; ensure the git submodules under `third-part/` and `src/core` were cloned (`git submodule update --init --recursive`).
- **`TProxyStartService` returns false** → read `logcat` for HEV lines; verify YAML fields (MTU / addresses) and that `libhev-socks5-tunnel.so` was packaged for the device ABI.
- **`gomobile bindings verified` step fails** → inspect `unzip -l app/libs/go-core.aar` and the `classes.jar` listing; a missing `Protector.class` means the interface was moved out of the bound `mobile` package.
