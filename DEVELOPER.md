# Building ChouTerm

Use Linux x86-64 with JDK 17, Android SDK 37.1, NDK 27.1.12297006,
Zig 0.17.x, libclang and stable Rust. Set `ANDROID_HOME` or put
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

Phone checks still open include hardware keys, biometric cancellation,
agent status changes, moving tabs, closing the last pane, OSC 133 copy
and selection fallback, search, links, zoom and sharing files. Measure
frame times, memory and battery with multiple sessions, including 90
minutes with the screen off on Wi-Fi.

## Release files

`make release-apk` and `make bundle` build release artifacts.
Release signing and automated publishing are not configured.
Verify signing, version codes and update behavior before distribution.

The Android listing lives in [fastlane/metadata/android/en-US](fastlane/metadata/android/en-US).
The README uses the same three screenshot files. Use demo sessions for
captures and check the full image for private data. The GitHub social
preview is [docs/social-preview.png](docs/social-preview.png).
