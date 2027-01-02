<p align="center">
  <img src="fastlane/metadata/android/en-US/images/icon.png" width="88" alt="">
</p>
<h1 align="center">ChouTerm</h1>
<p align="center">An OpenSource Herdr and Rex client for Android</p>
<p align="center"><a href="https://github.com/chmouel/chouterm/releases/latest">Download for Android 8 or newer</a> · <a href="https://github.com/chmouel/chouterm/releases">All builds and nightlies</a></p>

Connect to a server over SSH. If you use [Herdr](https://github.com/herdrdev/herdr-core) or [Rex](docs/rex.md), you can pick up a terminal you left open on your computer. Switching tabs on your phone leaves your desktop where it was.

<p align="center">
  <img width="31%" style="vertical-align: top" src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" alt="SSH session showing Git status and test results">
  <img width="29.4%" style="vertical-align: top" src="fastlane/metadata/android/en-US/images/phoneScreenshots/codex.jpg" alt="Agent status and notifications in ChouTerm, with a Codex demo session">
  <img width="31%" style="vertical-align: top" src="fastlane/metadata/android/en-US/images/phoneScreenshots/workspace-switched.png" alt="Expanded workspaces with Codex, Claude and terminal sessions">
</p>
<p align="center">
  <img width="31%" src="fastlane/metadata/android/en-US/images/phoneScreenshots/hints.png" alt="Pick text with Hints: select terminal paths, links and commits using letter labels">
  <img width="31%" src="fastlane/metadata/android/en-US/images/phoneScreenshots/pasteboard.png" alt="Find your copied commands: search clipboard history and pin reusable snippets">
  <img width="31%" src="fastlane/metadata/android/en-US/images/phoneScreenshots/dictation.png" alt="Offline dictation transcribing “Run the tests and show me what failed.”">
</p>

<p align="center">
  <img width="31%" src="fastlane/metadata/android/en-US/images/phoneScreenshots/jump-to-agent.png" alt="Agent picker showing Codex, Claude and OpenCode sessions">
  <img width="31%" src="fastlane/metadata/android/en-US/images/phoneScreenshots/git-changes.png" alt="Git Changes showing a unified diff with line numbers and hunk navigation">
  <img width="31%" src="fastlane/metadata/android/en-US/images/phoneScreenshots/build-your-keyboard.png" alt="Custom terminal keyboard with a Git Changes key">
</p>

## Gestures

<p align="center">
  <img width="72%" src="fastlane/metadata/android/en-US/images/phoneScreenshots/herdr-gestures.png" alt="Swipe left or right on the terminal with one finger to switch tabs or two fingers to switch Herdr workspaces. Swipe up or down with two fingers to switch connected hosts. Double-tap to open the action wheel.">
  <img width="24%" src="fastlane/metadata/android/en-US/images/phoneScreenshots/action-wheel.png" alt="Two-finger tap opens the action wheel, shown with Copy output selected">
</p>

You can change or disable these defaults in **Settings** under **Gestures**.

| Other gestures | What they do |
| --- | --- |
| Flick up or down | Scroll smoothly through long output. Tap to stop. |
| Swipe down on the shortcut bar | Switch between your two rows and the Compact key bar |
| Pinch | Change the font size |
| Long-press text | Select text to copy, share or send to an agent |
| Hold a tab and drag | Reorder tabs |
| Long-press a tab | Copy its path, close it or move it to another workspace |
| Tap the active split tab | Choose a pane |

## Terminal

ChouTerm uses Ghostty’s terminal engine and ships with JetBrains Mono Nerd Font.

- Keep up to 50,000 lines of scrollback. Search the output without losing your place.
- Smooth scroll the scrollback.
- Copy the last command’s output or preview a multiline paste before sending it.
- Find copied commands and snippets in the searchable pasteboard. Pin the ones you reuse; ChouTerm keeps the history encrypted on your device.
- Tap links to preview their destination. In apps that support a mouse, taps work as clicks.
- Hints adapts [kitty’s hints](https://sw.kovidgoyal.net/kitty/kittens/hints/) for mobile.
  It labels on-screen links, paths, commits, IP addresses and words. Tap or
  type a label to select a match, then copy it, insert it at the prompt or open
  a link.
- View images inline with the Kitty graphics protocol.
- Share a photo or file with ChouTerm. It uploads the file over SFTP and pastes its path into the terminal. You decide when to press Enter.

## Keyboard and shortcuts

By default, opening the keyboard scrolls the prompt into view without resizing your shell. Full-screen apps like Vim resize to fit.

Choose your own two rows of shortcuts or the Compact key bar as your primary keyboard. You can swipe down to switch between them or turn the secondary keyboard off.

When Herdr or Rex detects an agent in the active pane, the Compact bar shows its icon. The icon opens a menu of shortcuts and slash commands like `/model`. You can add the same **Agent shortcuts** key to either row of your custom keyboard.

All hosts share your custom layout. Give a saved snippet or a key sequence like Ctrl+X followed by Ctrl+F its own key. Add a mic key to dictate a command and review it before sending. Insert blank spacers to line up keys across the two rows. You can choose an icon or label for each key and share layouts as JSON.

The jump key finds shells, workspaces and running agents on the current host. With Herdr or Rex, the prefix key opens the command palette. In a plain SSH session, it sends your configured prefix.

## Connections

ChouTerm opens the Hosts page by default. You can choose one host to connect to automatically on startup.

Sign in with a password or an SSH key. ChouTerm protects your keys with biometrics or your device lock. If neither is available, you can set a ChouTerm PIN.

Keep several hosts connected and return to the last shell or pane you used on each.

When your phone switches networks, ChouTerm keeps the last screen visible while it reconnects to the same Herdr pane or Rex block. It never resends keystrokes or uploads after a disconnect.

The background timeout starts at 90 minutes. You can set a different duration, remove the limit or disconnect as soon as you leave the app.

Encrypted backups include your hosts and private keys. Login passwords and key passphrases stay out of the backup.

## Development

- [Developer guide](DEVELOPER.md)
- [Third-party notices](app/src/main/assets/licenses)

## Author

[![Sponsor](https://img.shields.io/badge/Sponsor-❤️-ff69b4?style=for-the-badge&logo=github)](https://github.com/sponsors/chmouel)

### Chmouel Boudjnah

- Fediverse - <[@chmouel@chmouel.com](https://fosstodon.org/@chmouel)>
- Twitter - <[@chmouel](https://twitter.com/chmouel)>
- Blog  - <[https://blog.chmouel.com](https://blog.chmouel.com)>

## Licence

[AGPLv3 or later](LICENSE)
