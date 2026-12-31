# Building ChouTerm

Use Linux x86-64 with JDK 17, Android SDK 37.1, NDK 27.1.12297006,
Zig 0.17.1, libclang and Rust 1.100.1. Set `ANDROID_HOME` or put
`sdk.dir` in `local.properties`. Add the Android targets once.

```sh
rustup target add aarch64-linux-android x86_64-linux-android
make check
```

Gradle runs `hack/build-native` to fetch and verify Ghostty, build
libghostty-vt and link the Rust library. The first build needs network
access. `make clean` keeps the native compiler and download caches.

## Running the app

`make run` installs the optimized ARM64 build on the connected phone
and launches it. Set `PHONE=<serial>` to choose between devices.
`make install` skips launch. `make logcat` follows the app's logs.

`make run-bg` starts the debug app on an emulator. Set `AVD` and
`SERIAL` to override the defaults. Use `make run-emulator` for scrcpy.

All builds use `com.chmouel.chouterm`. Debug and optimized builds share
the local debug key. If an update fails signature verification, check
the signing key. Uninstalling erases saved hosts and keys.

## Testing

`make check` runs the phone selection tests, Rust and JVM tests, Android
lint and both local builds. Use `make test` for tests alone.

Each terminal owns its Ghostty state across view recreation. Check the
last row and text selection with the keyboard open and after rotation.
Switch panes during composition and file transfers. Input must stay
with its original pane. Use an isolated Herdr session and test files.
Uploads require SFTP, `id -u` and a user-owned `/tmp/s` without group
or public write access. ChouTerm creates the directory if needed.

## GitHub releases

Run `make release` or `./hack/release` on a clean, up-to-date `main` to
publish a signed APK and its SHA-256 checksum. `make nightly` forces a
prerelease. Both commands use the GitHub CLI. The scheduled job checks
for app and build changes at 03:17 UTC each day.

The first build of a UTC day uses the date. A release tagged `v20261228`
could be followed by `v20261228.2-nightly` and then `v20261228.3`.
Both channels share one counter. Android version codes append the
two-digit build number to the date, starting at 01. GitHub tags point
to the source commit. The workflow supplies the version to Gradle.

`make release-apk` builds an unsigned APK. To test signing locally, fetch
the tags and run `./hack/release --dry-run`. This runs the checks and
uses the signing key in `pass` to write the APK and checksum under
`build/release/`. It leaves GitHub and the phone untouched.

Stable GitHub releases must pass `hack/verify-reproducible VERSION CODE` before
signing. It builds the same committed revision in two separate directories,
compares unsigned APK bytes and saves the verified APK under
`build/reproducible/`. Failures retain both builds for inspection. Use
`--working-tree` to check local edits; release CI always checks committed
source. Nightlies do not run this gate.

CI and the F-Droid recipe use the verified Java and Zig downloads in
`hack/prepare-release-tools`, Rust from `rust-toolchain.toml`, libclang 18
and the pinned Android build tools and NDK. Dependency preparation is
`hack/build-native prepare`; the native compilation can then run with
`CARGO_NET_OFFLINE=true`.

For a published stable tag, run `hack/prepare-fdroid VERSION`. It writes
`build/fdroid/metadata/com.chmouel.chouterm.yml` without submitting it.
Copy that file into an fdroiddata checkout, run `fdroid rewritemeta`,
`fdroid lint` and `fdroid build --server` for `com.chmouel.chouterm`, and
verify the upstream APK before proposing inclusion. The builder needs
rustup and Android SDK 37.1 available. The recipe uses `Binaries` and only
our release certificate: F-Droid must reproduce the GitHub APK to publish
it. Local reproducibility does not establish F-Droid build compatibility.
Updates remain manual until a version has passed the F-Droid build.

Only the publishing job uses the `release` environment on GitHub.
It reads `CHOUTERM_KEYSTORE_BASE64`, `CHOUTERM_KEYSTORE_PASSWORD` and
`CHOUTERM_KEY_ALIAS`. The signing script checks the package, version,
native libraries and signing certificate before upload.

The Android listing lives in [fastlane/metadata/android/en-US](fastlane/metadata/android/en-US).
The listing and README screenshots live in
`fastlane/metadata/android/en-US/images/phoneScreenshots/`.
Use demo sessions for captures and check the full image for private data.
Capture a screen with `android screen capture --device=<serial> -o <path>`.
The GitHub social preview is [docs/social-preview.png](docs/social-preview.png).
