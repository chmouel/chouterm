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
and launches it. With several phones connected it picks the local WiFi
one (mDNS-discovered or a directly connected LAN address); a phone
reachable only through Tailscale or another route is used when it is
the only one connected. Set `PHONE=<serial>` to choose explicitly.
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
Uploads require SFTP, `id -u` and a user-owned `/tmp/chouterm-<uid>`
with no permissions for other users. ChouTerm creates the directory if
needed and keeps upload folders separate for each remote user.

## GitHub releases

Run `make release` or `./hack/release` on a clean, up-to-date `main` to
publish a signed APK and its SHA-256 checksum. `make nightly` forces a
prerelease. Both commands use the GitHub CLI. The scheduled job checks
for app and build changes at 03:17 UTC each day.

Tests and lint run in the CI workflow (`.github/workflows/ci.yml`) on
pushes and pull requests to `main`, where `make check` covers the phone
selection tests, Rust and JVM tests, Android lint and both local builds.
Before dispatching the release workflow, `hack/release` requires the CI
run for the current `main` changes to pass; nightlies included. Changes
ignored by the CI workflow, such as Markdown and documentation, reuse
the most recent passing `main` run. In an interactive terminal it waits
for a run that covers newer code changes, then watches active runs with
`gh run watch`. Noninteractive invocations fail while required CI is
missing or running.

Before dispatching a stable release, `hack/release` plans the version and
runs `hack/verify-reproducible VERSION CODE` locally. The check builds the
committed revision twice in separate directories and compares the unsigned
APKs. It keeps both builds on failure for inspection. Nightlies skip this
check.

The first build of a UTC day uses the date. A release tagged `v20261228`
could be followed by `v20261228.2-nightly` and then `v20261228.3`.
Both channels share one counter. Android version codes append the
two-digit build number to the date, starting at 01. GitHub tags point
to the source commit. The workflow supplies the version to Gradle.

`make release-apk` builds an unsigned APK. To test signing locally, fetch
the tags and run `./hack/release --dry-run`. This runs the checks and
uses the signing key in `pass` to write the APK and checksum under
`build/release/`. It leaves GitHub and the phone untouched.

Use `hack/verify-reproducible VERSION CODE --working-tree` to check local
edits. Stable releases run the check against committed source before the
workflow starts.

CI uses the verified Java and Zig downloads in `hack/prepare-release-tools`.
The F-Droid recipe uses the installed JDK 21, verified Zig, Rust from
`rust-toolchain.toml`, libclang 18, and the pinned Android build tools and NDK.
Dependency preparation is
`hack/build-native prepare`; the native compilation can then run with
`CARGO_NET_OFFLINE=true`.

After publishing a stable GitHub release, CI submits its recipe to
F-Droid. It verifies the APK's package, version and release certificate,
then opens or updates a merge request in fdroiddata. Until ChouTerm is
included, the merge request uses the New App title and links to
[the packaging request](https://gitlab.com/fdroid/rfp/-/issues/5202).
F-Droid reads the summary and description from Fastlane. Existing
build recipes and maintainer settings are preserved. Nightlies skip this
step. A submission failure leaves the GitHub release available.

Retry independently with `hack/release --fdroid-only VERSION`. This needs
the published tag locally, `gh`, `fdroidserver`, Python's PyYAML and Android
build tools 37.0.0. Set `GITLAB_TOKEN` with API access to your fdroiddata
fork, or authenticate using `glab`. The fork defaults to
`chmouel/fdroiddata`; override it locally with `FDROID_FORK`.
`FDROID_BIN` selects the fdroid executable. The retry does not build,
re-sign or republish the APK, and does not require a clean working tree.

To prepare metadata without submitting, use `hack/prepare-fdroid VERSION`.
The recipe uses `Binaries` and our release certificate: F-Droid must
reproduce the GitHub APK to publish it. A submitted merge request is not
a successful F-Droid build or publication. The recipe installs rustup and
Android SDK 37.1 and uses F-Droid's Gradle launcher because the builder
removes the project's Gradle wrapper before compilation. It builds a copy
of the scanned source without `.git` to match GitHub's source archive.
Before F-Droid copies the signature, `zipalign.py` reproduces the ZIP
padding that Build Tools 37 adds when signing the GitHub APK.

Signing and F-Droid submission use GitHub's `release` environment.
Signing reads `CHOUTERM_KEYSTORE_BASE64`, `CHOUTERM_KEYSTORE_PASSWORD` and
`CHOUTERM_KEY_ALIAS`. Submission reads `CHOUTERM_GITLAB_TOKEN`, which needs
API access to `chmouel/fdroiddata`. The signing script checks the package,
version, native libraries and signing certificate before upload.

CI also builds and signs the release AAB and uploads it to the Play
internal testing track after every published release (nightly and
stable). The `play` job in the release workflow signs the bundle with
the Play upload key from `CHOUTERM_KEYSTORE_BASE64`, verifies the
certificate and pushes it with `fastlane internal` using the service
account in `CHOUTERM_PLAY_SERVICE_ACCOUNT_JSON`; both secrets live in
the `release` environment. Nightlies and stables go to the internal
track only; promote from the console when a build should leave the
testers' hands.

The Android listing lives in [fastlane/metadata/android/en-US](fastlane/metadata/android/en-US).
The listing and README screenshots live in
`fastlane/metadata/android/en-US/images/phoneScreenshots/`.
Use demo sessions for captures and check the full image for private data.
Capture a screen with `android screen capture --device=<serial> -o <path>`.
The GitHub social preview is [docs/social-preview.png](docs/social-preview.png).
