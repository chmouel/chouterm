# ChouTerm phases

## Current handoff

**Phase 6 file sharing.** Test sharing and picking files in plain SSH
and Herdr on the optimized phone build. Tab moves and the Ctrl+D
workspace fallback still need phone checks. Next verify OSC 133.

Keep this handoff short. Replace it as work progresses. Check off each item
only after verifying it and leave a brief result under each completed phase.
Include the device and build variant for device checks.

## 1. Bootstrap the Android and native builds

- [x] Adapt Liseur's wrapper and version catalog. Build debug, optimized
  and release under one application ID, `com.chmouel.chouterm`.
- [x] Verify `make check release-apk bundle` in a clean source copy without
  release credentials, local properties or sibling checkouts. All three
  targets passed from an archive of `ae5cd42` including the native builds.
- [x] Verify in-place updates and phone selection. On the API 36
  `medium_phone` emulator, `make run-bg` launched debug. With a simulated
  phone serial routed to that emulator, `make run` launched optimized
  with the same app UID and first install time. `hack/test-phone` covers
  selection, wireless serials and failed installs. `make logcat` returned
  app logs and `make run-emulator` streamed video to headless scrcpy.
- [x] Run `make run` and `make logcat` on the API 37 ARM64 phone. The
  optimized process started and logged while the phone was locked.
- [x] Build libghostty-vt 1.1.0 with Zig 0.17.1 and Rust through Gradle
  and NDK 27.1. Both ABIs export the JNI method and use 16 KiB alignment.
  The x86_64 debug emulator displayed the version returned by Ghostty.
  `make check`, Clippy, rustfmt and ShellCheck passed.

Phase 1 review approved in one round by `google/gemini-4-neon`. The build
now tracks compiler versions, generates JNI libraries per variant and stages
downloads before unpacking. The version API guarantees a non-null pointer.
`make clean` preserves the native cache in `build/native/`.

## 2. Prove the terminal on a phone

Use recorded output and a local input loop so rendering can be tested
independently of SSH.

- [x] Feed bytes on a native worker. Use Ghostty for emulation, scrollback,
  modes and input encoding. Batch changed RenderState rows across JNI.
  Render with a hardware-accelerated Canvas in a custom Android View.
- [x] Check combining marks, wide glyphs, colours and cursor on the API 37
  ARM64 phone with the optimized APK. The default JetBrains Mono Nerd Font
  Mono (Nerd Fonts v3.5.1) shows folder and branch icons in single cells.
  Regular, bold, italic and bold italic are bundled with the OFL.
- [x] Verify rotation on the API 37 phone with the optimized APK.
- [x] Verify scrollback with the keyboard hidden on the phone. On the API 36
  emulator, dragging after `stress` moved through history in both IME states.
  The local demo seeds scrollback above the welcome screen. A downward
  drag showed earlier lines on launch and after dismissing Gboard.
- [ ] Check alternate screen, hardware input, cursor reports and grid and cell
  dimensions during IME resize on the phone.
- [x] Replay heavy output and record frame responsiveness. On the API 36
  x86_64 debug emulator, a 20,000-line replay recorded 3 janky frames out
  of 201 and a 26 ms 95th percentile in `dumpsys gfxinfo`. In a second run
  the frame count stayed at 275 while backgrounded and the final line was
  visible on resume.

The emulator also exercised the soft keyboard, ADB key events, cursor
reports, rotation, scrollback and alternate screen. Native tests cover
graphemes, colours, resize, keyboard modes and per-terminal replies.

- [x] Support OSC 0/2 titles, OSC 7 working directory, OSC 8 links, OSC 52
  text offers and OSC 133 output markers. The API 36 debug emulator showed
  both link destinations and pasted a confirmed OSC 52 copy into the prompt.
  Clipboard reads from remote programs are disabled. Ghostty handles
  bracketed paste. Native tests cover soft wraps, resize, the right margin
  and alternate screens. Without output markers, select visible text.
  The follow-up review by `google/gemini-4-neon` approved in two rounds.
  Dialog previews escape control and formatting characters.

- [x] Support live composing text, word corrections, completion and a
  suggestion toggle. Gboard corrected `teh` on the optimized API 37 phone.
  On the API 36 debug emulator it also completed `rea`, toggled suggestions
  and exposed a clickable voice typing button. Private keyboard mode applies
  only with suggestions disabled. Speech recognition itself remains untested.
  Ctrl+Shift+C and Ctrl+Shift+V copied and pasted the last report.
  The editor review by `google/gemini-4-neon` approved in one round.
  Tests cover API 26, 31 and 35, stale edits, selection and Unicode.

Phase 2 code review approved in two rounds by `google/gemini-4-neon`.
JNI now returns immediately on errors and Ghostty uses a stable callback
buffer. Incremental tests cover scrolling and alternate-screen changes.

## 3. Use a plain SSH shell

- [x] Test the Rust transport with a local russh server. Unknown and changed
  fingerprints stopped before authentication. Password and ephemeral key
  login, rejected credentials, rejected PTYs, two shells, resizing and
  closing one channel passed. `make check`, Clippy and ShellCheck passed.
  The transport review by `google/gemini-4-neon` approved in one round.
  Failed PTY and shell requests close their channel. Tests also cover
  encrypted Ed25519 keys, RSA and incorrect passphrases.
- [x] Save named, colour-coded hosts, usernames and ports. The API 36
  debug emulator confirmed a new fingerprint, blocked a changed key and
  authenticated with both a password and an imported OpenSSH key against
  a loopback server over ADB reverse.
- [x] Persist the last host and appearance in DataStore. A cold start opened
  a new shell with the saved font, size, palette and cursor after changing
  the scrollback limit. Credentials use AES-GCM with an Android Keystore
  key bound to the profile ID, endpoint and user through authenticated data.
- [x] Switch between two independent channels. One disconnected and offered
  a new shell while the other accepted input and OSC 133 copy and paste.
  Gboard resized the PTY from 39 to 23 rows. Neovim accepted edits and
  resized when the keyboard closed.

The integration review by `google/gemini-4-neon` approved in one round.
The terminal validates settings, opening a host guards against duplicate
submissions, and closing a pending tab cancels its handshake. Native tests
cover stalled connections and changing appearance mid-escape sequence.
`make check` passed with 13 Rust and 16 JVM tests. Clippy passed. The
optimized build installed and launched on the API 37 ARM64 phone. SSH
device tests used the API 36 emulator, including removal of the test host
and its encrypted credentials.

### SSH key vault

Hosts → SSH keys stores named private keys and optional passphrases for
reuse. Import from a file or paste a complete PEM block. Old inline keys
require manual reimport. Login passwords remain per host. On Android 11+
each import and fresh key authentication requires a strong biometric and
hardware-backed protection from the default Android Keystore provider.
Additional channels on a live connection reuse its authentication. Keep
an independent key backup.

- [x] `make check` passed with 13 Rust and 20 JVM tests. The API 36 debug
  emulator confirmed password login, visibility controls, invalid paste
  handling and refusal to import without hardware biometric enforcement.
  The optimized build installed and launched on the API 37 ARM64 phone.
- [ ] Verify biometric import, cancellation and fresh SSH authentication
  with a passphrase-protected key on the phone.

## 4. Attach to Herdr Core

Start with one SSH machine and one workspace. Keep the existing rail,
use live Herdr titles and omit tab numbers. Defer workspace switching.

Core shares the `herdr-app` document. The desktop stores its view separately.
On explicit connect, read the remote `~/.config/herdr-app/view.json` with a
size limit. Resolve `active`, `spaces[active]` and `tabs[tab].focused` against
the live layout. Treat missing or stale hints as optional. Prefer the last
valid mobile selection, then the first live terminal in layout order.
Keep phone focus independent after connection. Reconnect by stable IDs.
After a terminal exits, keep focus in the split if possible, otherwise
prefer the nearest surviving tab to the left, then the right. When the
workspace empties, resume a recent live pane or a neighboring workspace.
Block input until a live pane is attached.

- [x] Design C approved by `google/gemini-4-neon` in two rounds.
  Show the selected pane beneath the active split tab title in the same
  rail. Tap that tab for a picker without dismissing the keyboard. Discard
  pending composition and reject stale input across switches. Confirm
  shared reordering against the original revision. Disconnect detaches
  the mobile viewer without stopping programs or changing desktop focus.
- [x] Reuse Whipit's standalone `crates/herdr-protocol` with its licences
  and notices. Discover the remote hc socket. Test direct Unix socket
  forwarding and the `hc connect` exec fallback.
- [x] Discover spaces, tabs and panes. Bound output and send keystrokes as
  attachment DATA. Test shared layout edits alongside desktop changes,
  including unknown document fields and independent mobile focus.
- [x] Keep three recent panes attached per connection alongside the
  active pane. An API 36 debug emulator sharing a test PTY with a desktop
  viewer received background output and preserved scrollback across
  switches without resizing the PTY. Opening a fifth pane released the
  oldest one. Returning to an evicted pane can still trigger a redraw.
  Switching back to Codex was smooth on the optimized ARM64 phone build.
  `make check` passed (34 JVM and 22 Rust tests). Gemini 4 Neon approved
  in two rounds after fixes for simultaneous attach and close events
  and removal of stale panes after layout changes.
- [x] On the API 36 debug emulator, Ctrl+D returned from a new shell to
  the tab on its left, selected a surviving split pane, and opened the
  right neighbor when the first tab closed. Closing the last shell of a new
  workspace returned to the previous split pane with the keyboard open.
- [x] Test missing terminals, network loss and suspend/resume, including a
  reconnect completed during suspension. Verify focused-first recovery and
  no duplicate input or mutations. Exercise Claude Code and Codex remotely.

Verified with the API 36 debug emulator, an isolated SSH peer and hc
0.1.22. Both transports worked. The second workspace opened at its
desktop selection. Switching panes retained keyboard focus and routed
input independently. Dragging preserved unknown document fields. Remote
renames updated live. Cold start, network loss and resume restored the
mobile selection. A delayed
reconnect completed in the background without another attachment on
resume or repeated input or layout changes.

Codex rendered its welcome screen. Claude Code launched and exited when
its service was unreachable offline. Authenticated agent sessions and
a personal desktop connection on the phone remain unverified.

`make check` passed (15 Rust and 21 JVM tests, lint, debug and optimized
builds). All 86 vendored protocol tests passed. Rust formatting and Clippy
passed. `make run` installed and launched the optimized ARM64 phone build.
Implementation review by `google/gemini-4-neon` approved in two rounds
with all five findings resolved.

## 4.1. Touch, select and share terminal text

Implement and verify each step separately on plain SSH and Herdr Core.

- [x] **Tap and scroll in TUIs.** When the foreground program requests
  mouse reporting, send a left-button press and release for a completed
  tap and wheel events for vertical swipes. Reserve horizontal swipes
  for tab navigation. Use Ghostty's current mouse mode and coordinates.
  A swipe or hold must never also send a click.
  Keep ordinary shell taps, link previews and scrollback unchanged.
  Provide a keyboard action even when the TUI consumes taps.
- [x] **Select in place.** Long-press a word to highlight it and show
  two draggable handles with a floating toolbar. On blank space, make
  Paste immediately available. Keep selection gestures local even in a
  mouse-enabled TUI. Hold the displayed text steady while output arrives,
  allow dragging into available scrollback and return to live output on
  dismissal. Back or a tap outside cancels without sending input.
- [x] **Copy or share.** Offer Copy, Share and Paste directly. Keep Copy
  line, Copy last output, link actions and suggestions under More. Copy
  and Share use the same plain text, joining soft wraps and preserving
  hard breaks, indentation, emoji and wide characters. Share opens the
  Android chooser with only the selection and leaves the clipboard alone.
  Keep the 256 KiB limit and report oversized selections without truncation.
- [x] **Paste into the original pane.** Paste sends clipboard text at the
  terminal cursor without replacing selected output or adding Enter.
  Keep bracketed paste, multiline and control-character confirmation,
  and OSC 52 consent. Cancel selection and pending actions on tab or pane
  change, reconnect or resize. Never replay a click or paste.
- [x] **Verify and review.** Test mouse modes and text extraction, then
  exercise LazyGit file and diff clicks, Neovim scrolling and a normal
  shell on Android. Check both keyboard states, output during selection,
  cancelled shares, clipboard contents and switching panes mid-paste.
  Run `make check` and review the phase.
- [ ] Check the optimized build on the ARM64 phone with a personal TUI
  session, including selection handles and keyboard access.

API 36 debug emulator checks passed with plain SSH and isolated Herdr
Core. LazyGit opened the tapped file diff and Neovim scrolled both ways.
The SSH peer received a single press/release pair and no horizontal swipe
input. Selection stayed fixed during output and extended into history.
Cancelling Share preserved the previous clipboard text. Removing a pane
dismissed a multiline paste prompt without sending input. More opened
the keyboard. Back dismissed selection in a disconnected shell.

Ghostty snapshots are capped at 16 MiB. If a snapshot is unavailable,
the terminal menu remains available. Copy and Share are limited to
256 KiB. `make check` passed (18 Rust and 21 JVM tests, lint and both
builds), as did Rust formatting and Clippy. Review by
`google/gemini-4-neon` approved in two rounds with all four findings
resolved. The subsequent Back handler passed the emulator retest.
`make run` installed and launched the optimized ARM64 build.

## 5. Finish keyboard and navigation

- [x] Center the selected tab within scroll limits. Tap anywhere on a tab
  to focus it, then tap a focused split tab to choose a pane. Verified on
  the API 36 debug emulator with eight Herdr tabs, including title, pane
  and padding taps, long press and drag confirmation.

- [x] Show only the selected workspace on the terminal rail. Use TG to
  switch workspaces or expand one to choose a tab or pane. WJ and WK
  cycle live workspaces. JP and JA visit agents across workspaces.
- [x] Long-press a Herdr tab to move it to another shared workspace.
  Moving an active tab keeps its pane attached. Moving a background tab
  leaves focus in place. Empty workspaces can receive tabs. Verified
  both cases on the API 36 debug emulator, including a split, a return
  move to an empty workspace and cancellation on a concurrent rename.
  `make check` passed (37 JVM and 30 Rust tests). Gemini 4 Neon approved
  in two rounds. Automatic workspace changes require a confirmed exit.
- [ ] Verify agent attention changes on the phone.
- [x] Verify Whipit layout JSON, aligned columns, key sizes, macro
  escapes, configurable prefix sequences and snippet persistence on the JVM.
- [x] Import two keyboard rows from JSON, preview them in the visual
  editor and send a prefix shortcut and a saved snippet over SSH.
- [ ] Check drag-and-drop, Min/S/M/L sizing, labels and escape macros
  on the phone. Test Ctrl, Alt, Shift,
  Escape, Tab, arrows, Home, End, Backspace, autocomplete, hold-to-repeat
  and backtick shortcuts.
- [x] Double-tap the terminal to toggle the keyboard. Swipe left for the
  next tab or right for the previous one, following TN and TP. On the API
  36 debug emulator with three SSH shells, swipes preserved keyboard
  visibility and typing reached the selected shell. With mouse reporting
  enabled, a single tap sent one click, double-taps sent none and a tap
  followed by a vertical drag sent only wheel events.
  In Herdr Core, switching between tests and logs with Gboard open sent
  typing only to the selected pane. Double-tap showed and hid Gboard.
- [ ] Verify gestures on the phone. Check Gboard
  composition and corrections, hardware modifiers, rotation and visible top
  rows above the IME. Switch tabs mid-composition and verify input isolation.

Settings → Keyboard accepts two Whipit rows or an object with a prefix.
Importing just the rows retains the current prefix. The default is Ctrl+B.
For example, the following layout sends Ctrl+B followed by k when WK is
pressed. SSH and Herdr Core both send those bytes directly to the terminal.
Use `prev_workspace` for a Core navigation action instead.

```json
{
  "prefix": "ctrl+b",
  "rows": [
    ["keyboard", "esc", "ctrl", {"label": "WK", "send": "prefix+k"}],
    ["enter", "tab", "shift", "snippets"]
  ]
}
```

On the API 36 debug emulator, a file import and visual preview produced
`02 6b` on a disposable SSH server. Escape, Tab and a saved snippet with
Enter also arrived intact. A Core pane echoed ^Bk. TC opened Gboard in a
new shell with the source directory. Switching back and typing Ctrl+A then
d produced ^Ad. Dragging Esc onto Ctrl swapped their positions.

`make check` passed with 26 JVM tests, 19 Rust
tests, lint and both builds. `make run` installed the optimized phone build.
Keyboard review by `google/gemini-4-neon` approved in round 2 with no open
findings after fixes to composition, modified Backspace and repeat cancellation.

## 5.1. Keep sessions running in the background

- [x] Keep SSH and Herdr Core connections in a foreground service while
  sessions are open. Allow notifications to see Disconnect in the shade.
  The notification exposes no host names or terminal contents.
- [x] Stop redraws while hidden, use a 90-second SSH keepalive and take no
  wake or Wi-Fi locks.
- [x] Start a 90-minute timer when the last activity stops. Returning before
  expiry resets the timer. Disconnect and expiry close all local connections
  and stop the service. Remote Herdr terminals keep running.
- [ ] Measure idle battery and verify a full 90-minute screen-off interval
  over real Wi-Fi on the phone. Android can suspend networking or delay
  inexact alarms in Doze. ChouTerm checks elapsed time again on return.

API 36 debug emulator checks covered first permission grant, notification
Disconnect, two SSH shells and Herdr Core over ADB reverse. Brief forced
Doze runs resumed without a second attachment. Output written during idle
was visible on return. A 12-second test build verified timer reset and
expiry with live remote Core terminals. The normal build scheduled its
alarm for 90 minutes. JVM tests exercised that interval, deep sleep,
overlapping activities and stale notification actions.

`make check` passed with 31 JVM tests, 19 Rust tests, lint and both builds.
`google/gemini-4-neon` approved round 2 with no outstanding findings.

## 6. Jump, copy and share

- [x] Search connected SSH shells and live Core workspaces, tabs, panes
  and agents from full-screen TG. Workspace rows resume the last valid
  mobile pane for this connection, falling back to the first live pane.
  Agent rows show reported status with blocked agents first.
  Unnamed workspaces use the saved folder’s final component. Verified
  folder labels, explicit names and live renaming on API 36 debug.
  `make check` passed (35 JVM and 25 Rust tests).
  Gemini 4 Neon approved the fix with no remaining findings. The final
  review parser flagged extra prose before the approval verdict.
- [x] Identify Codex, Claude Code, OpenCode, Pi and Antigravity in the
  tab rail, pane picker and TG. Workspace summaries show up to three
  distinct agent types. Verified light and dark themes and switching
  between Codex and Claude in a split tab on the API 36 debug emulator.
  `make check` passed (36 JVM and 25 Rust tests).
  Gemini 4 Neon approved. The compiled agent lookup uses Locale.ROOT.
- [x] Persist searchable snippets with a title, command and optional Enter.
- [x] Create a tab or named workspace from TG in a shared Herdr
  workspace. Start one shell in the source directory and focus it
  locally. In plain SSH, open another shell on the same host.
  On the API 36 debug emulator, cancellation left the layout unchanged.
  Gboard Done created one workspace after a concurrent desktop rename,
  preserving the draft, rename and desktop selection. Verified new tabs
  and a second SSH shell. `make check` passed (35 JVM and 23 Rust tests).
  Gemini 4 Neon approved the final build changes with no findings.

- [ ] Verify OSC 133 Copy last output with the in-place selection fallback
  for missing or expired markers. Test search, external links and pinch-to-zoom.
- [x] Accept shares and picker files via russh-sftp. Check type, owner and
  permissions of `/tmp/s` and avoid filename collisions. After a successful
  upload, insert the quoted path only into the original terminal. Save history only
  after the terminal write completes. Test failures and tab changes.

  Android shares and Upload files accept up to 10 files of 128 MiB each.
  Confirm the destination before transfer. The host needs SFTP and
  `id -u`. Recent paths stay in memory for the session. On API 36 with
  an isolated SSH/SFTP server, verified picker and Files shares, batch
  order, byte content, private file modes, quoted paths without Enter
  in SSH and Herdr, and rejection of a world-writable directory. Changing
  tabs during a delayed upload left both panes untouched. Rotation kept
  the confirmation bound and disconnect cleared it. A new shell could
  upload again. `make check` passed (39 JVM and 31 Rust tests, lint and
  both builds). Gemini 4 Neon approved in two rounds with no open findings.

On the API 36 debug emulator, a disposable Core session switched between
workspaces and returned to the previous split pane. Search, agent jumps
and live workspace renaming worked without changing desktop focus.
TG also switched from SSH to Core and back, and showed just SSH shells
after Core disconnected.
`make check` passed with 34 JVM tests, 20 Rust tests, lint and both builds.
`google/gemini-4-neon` approved the design in two rounds and implementation
in one round. The switcher handles pending jumps, single workspaces,
empty lists and blank agent names.

## 7. Verify performance and release tooling

- [ ] Run native and Android tests, lint, `make check` and device scenarios
  via `make e2e`. Compare frame responsiveness with phase 2 and measure idle
  battery and memory with multiple sessions. Record any unverified checks.
- [ ] Adapt Liseur's pass-based signing helpers, ignored local properties
  and CI secret references. Verify `make release-apk`, `make bundle`, APK
  identity, version allocation and release notes.
- [ ] Test nightly builds, prerelease retention and patch/minor release
  workflows offline. Verify `make nightly` and `make release VERSION=patch`
  or `VERSION=minor` target ChouTerm without dispatching them.

## References

- `../liseur` provides `DEVELOPER.md`, `app/build.gradle.kts`, `Makefile`,
  `hack/` and `.github/workflows/`.
- `../whipit` branch `feat/configurable-terminal-keyboard-integrated` at
  `d78691b2130778a2224986989e7695cdbc340f19` defines behaviour. Consult
  `src/components/TerminalScreen.tsx`,
  `src/components/TerminalKeyboardEditorModal.tsx`,
  `src/lib/terminalKeyboard.ts`, `__tests__/terminalKeyboard.test.ts`,
  `src/services/terminalSnippets.ts` and `scripts/sync-terminal-assets.ts`.
  See `packages/expo-whip-terminal-input/` for IME tests and
  `packages/react-native-whip-ssh/rust/` for transport behaviour.
- [Ghostty build](https://libghostty.org/vt/installing.html),
  [rendering API](https://libghostty.org/vt/first-terminal.html) and
  [Android discussion](https://github.com/ghostty-org/ghostty/discussions/11370).

Start fresh without Whipit data migration. Keep the scope to native Android,
plain SSH and Herdr Core. Omit legacy Herdr, standalone chat, voice, AI
services, embedded browsing, Git integrations, billing, telemetry,
Tailcat and cloud services. Limit notifications to the background session
service.
