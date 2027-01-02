---
title: ChouTerm Privacy Policy
---

# Privacy Policy

**App:** ChouTerm (`com.chmouel.chouterm`)
**Developer:** Chmouel Boudjnah
**Last updated:** 2 January 2027

ChouTerm is an open-source SSH terminal client for Android with
no advertising, no analytics, no crash reporting and no ChouTerm account. It
collects no data from your device.

## What stays on your device

- SSH private keys and host credentials you import or create,
  protected by your device lock, biometrics or your ChouTerm PIN.
- Hosts, snippets, keyboard shortcuts and other settings you configure.
- Terminal content, which is displayed only on your device.

Nothing listed above ever leaves your device except to the SSH servers you
configure yourself.

## What leaves your device

Data leaves your device only as part of actions you take:

- Terminal traffic, which goes to the SSH servers you connected to.
- File uploads you initiate, sent over SFTP to the server you connected to.
- When you accept a system share of a file, ChouTerm copies it into a
  per-user directory it creates on the remote host (`/tmp/chouterm-<uid>`)
  over SFTP.

ChouTerm does not operate any servers of its own, does not phone home, and
sends nothing to the developer or to third parties. It includes no usage or
crash-reporting SDKs in any build.

## Your rights

Because no personal data is collected, there is nothing to request, export or
delete from the developer. To delete everything ChouTerm stores locally,
uninstall the app; to remove remote upload directories, delete
`/tmp/chouterm-<uid>` on the relevant host.

## Changes

Material changes will be published in this document and in the release notes.
The GitHub and F-Droid builds and the Google Play build share the same
behaviour described here.

## Contact

Questions: chmouel@chmouel.com or
[chmouel/chouterm](https://github.com/chmouel/chouterm) on GitHub.
