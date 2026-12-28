# ChouTerm

ChouTerm is a native Android terminal for plain SSH and Herdr Core over SSH.
Keep the terminal in front. Show only actions the active connection supports.

## Working in phases

Read [docs/PHASES.md](docs/PHASES.md) before implementation. It holds the
roadmap, acceptance checks and current handoff. Check the working tree first
and preserve unrelated changes. Treat `../liseur` and `../whipit` as read-only
references. ChouTerm must build without either checkout.

Work on one phase at a time unless asked otherwise. When work changes the
phase status, update the handoff in the same change, even if blocked. Record
what works, checks run and their results, remaining risks and the next
concrete step. Leave unverified checks open. Run `reviou` on each phase,
resolve blockers and record the verdict in the handoff. Once a phase passes, point to
the next phase and stop there unless the task spans phases.

Until all phases are complete, skip migration planning and implementation.
Use the current data format directly. Ask before clearing data or changing
saved credentials on a phone.

## Build and validation

- Use the Gradle wrapper with JDK 17. Keep Android dependencies in
  `gradle/libs.versions.toml`. With AGP 9, use built-in Kotlin.
- Native builds use Linux x86_64, Android SDK 37.1, NDK 27.1.12297006,
  Zig 0.17.x, libclang and Rust stable. Install both targets with
  `rustup target add aarch64-linux-android x86_64-linux-android`.
  Gradle calls `hack/build-native` to fetch and verify the pinned Ghostty
  source and dependencies. `make clean` preserves the shared native compiler
  cache and verified downloads in `build/native/`.
- Keep UI state in Kotlin with ViewModel and StateFlow. Keep logic testable
  on the JVM or with Cargo. Exercise native packaging and JNI on Android.
- Run the smallest check that exercises the change. `make check` runs the
  phone workflow tests, JVM tests, lint and both local builds. Use
  `make optimized` to check R8. Documentation alone needs no Gradle build.
- Report checks that failed to start or couldn't run. Keep manual
  reproducers under `hack/reproducer/`.

## Emulators and phones

Use the [Android CLI skill](.agents/skills/android-cli/SKILL.md) for SDK,
emulator and device work. Read its interaction guide before using
`android layout` or `android screen`. Canvas content needs visual checks.

- For authorized phone tests, `make run` builds, installs and launches the
  R8-shrunk ARM64 APK. Select a phone with `PHONE=<serial>` if several are
  connected. Use `make install` to update without launching and `make logcat`
  to follow the running app.
- All variants use `com.chmouel.chouterm`. Debug and optimized share the
  local debug key. If signing keys differ, stop and report the conflict.
  Never uninstall to force an update. Ask before clearing data or editing
  saved hosts and credentials.
- Use `make run-bg` for debug on the emulator or `make run-emulator` with
  scrcpy. Override `AVD` and `SERIAL` as needed. Use a disposable emulator
  for destructive tests.
- Use synthetic sessions for captures. Save screenshots and recordings in
  `~/tmp/sharei/chouterm/shots/`. Keep secrets and private output out of
  captures, logs, test fixtures and handoffs.

## Terminal invariants

- Each session owns its Ghostty state across Android view recreation.
  Parse bytes off the UI thread. Return generated replies to that session.
  Draw only the visible terminal.
- Bind input, IME composition and uploads to their original terminal.
  Discard stale input. Never replay pending input or ambiguous workspace
  edits after a disconnect.
- Confirm new host fingerprints and block automatic reconnect on key
  changes. Encrypt credentials with Android Keystore-backed keys.
- A lost SSH shell needs a new shell. Herdr can reattach to a surviving
  terminal. Recover the focused terminal first and keep mobile focus local.

## Repository safety

Keep signing material outside Git. Debug and optimized builds work without
release secrets. Get explicit approval for Git writes, deployments, secret
changes, publishing and release workflow dispatches. Use dry runs to test
release tooling. Never add attribution trailers.
