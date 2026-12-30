# Rex over SSH

Choose **Rex** when you save a host. ChouTerm signs in over SSH and connects
to the [personal Rex server](https://www.superlogical.com/rex/docs/linux/server-modes)
for that account. You don't need to open a Rex port. The remote shell must be
able to run `rex __internal dial-stdio`. ChouTerm also checks `~/.local/bin`
and `/usr/local/bin` on the host.

Leave **Rex socket path** blank to use that SSH account's personal server.
Set it to a socket path on the host to use another server, such as the shared
server at `/run/rex/server.sock` on Linux or `/var/run/rex/server.sock` on
FreeBSD. Shared-server access exposes its sessions to everyone allowed to
open the socket, and programs run as the shared Rex account.

A Rex session appears as a workspace, a window as a tab and each terminal
block as a pane. You can create and rename workspaces and tabs, reorder tabs
and move them between workspaces. Moving a tab keeps all its blocks running
and preserves scrollback. Closing a tab closes the terminal blocks you
confirmed. Disconnecting leaves them running. Automatically named tabs follow
the terminal title set by your shell or program, even in the background.
Renaming a tab gives it a fixed title.

While connected, ChouTerm receives alerts from all Rex panes. Programs that
report status with OSC 7501 can notify you when they finish, fail or need
your input. Terminal notifications (OSC 9 and 777) also work in hidden panes.
Open an alert to jump to the pane that sent it.

The agent list uses the app name reported by the program or the foreground
process Rex sees. You can find Codex, Claude Code, OpenCode, Pi and
Antigravity across workspaces even when they don't report status.

**Copy path** uses the foreground process's working directory. If Rex can't
read it, ChouTerm uses the last directory reported by the shell.

Switching tabs keeps your desktop selection in place. ChouTerm takes ownership
of the visible block so it can resize the terminal to your phone. That changes
the size other clients see too. If another client takes ownership, ChouTerm
fits that client's terminal size to your screen.

## Differences from Herdr

The [Rex API](https://www.superlogical.com/rex/docs/reference/api) accepts
terminal input as UTF-8, including control characters
and escape sequences. ChouTerm skips input it can't represent as UTF-8.

These limits apply to ChouTerm's Rex support:

- ChouTerm connects over SSH to the account's personal Rex server or a
  configured local socket. It doesn't connect directly to Rex over Tailscale.
- Only terminal blocks appear. ChouTerm doesn't display plugin blocks or
  reproduce floating layouts. Files still upload over SSH using SFTP.
- Only the selected pane streams output. Returning to a pane or reconnecting
  loads a fresh Ghostty snapshot. ChouTerm limits the initial stream
  buffer to 128 MiB and waits up to 12 seconds for the initial snapshot.
- If the original block disappears during reconnect, select another tab.
  ChouTerm never resends input or uploads.

The transport follows [RexPocket's SSH design](https://github.com/leizhiyuan/rexpocket/blob/HEAD/docs/design/ssh-hosts.md).
The protocol test uses Rex 0.1.0-preview.25 with API revision 24.
