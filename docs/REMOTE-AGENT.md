# Remote agents

An AI agent that lives on its own server (Grok's bot, Muse, Dot, or any
agent on a VPS) gets a shared set of logins from the owner, like a person
does, and can Get, Add and Edit them from its server. It is the remote
counterpart of the local agent rotation (SPEC.md 6.22), which takes only an
agent on the same computer and never shows it a password.

## How it works

1. **The agent joins with a share code.** The owner shows the share code
   (Sharing, **Show share code**) and, besides the QR, **Copy code** or
   **Send code…** gives it as text. The owner pastes it to the agent (its
   chat, a message). On the server, `vulti-agent join '<code>'` answers it
   while the owner's screen still shows it; the owner's device asks "Share
   with <name>?" as for any phone.
2. **No 2FA secrets.** Members never hold a code's secret or a piece of
   it: a code needs two of the owner's devices (SPEC.md 6.23). The agent
   can only ask for the current code, which the owner sends or declines.
3. **Get, Add, Edit on its shared list.** The agent is an ordinary member
   (SPEC.md 6.11): it holds its package, Gets a login for a site, Adds a
   new one, and Edits one (a locked Edit). Adds and Edits reach the owner
   by automatic sync and are taken in as for any member: a new login is
   added and shared; an Edit of an existing login waits as a pending save
   until the owner keeps it (Update) or not.
4. **The agent asks the owner's devices for a 2FA code.** When a site
   asks for a code, `vulti_need_code` asks every owner device it reaches
   (SPEC.md 6.30). The owner's device shows "<name>'s agent asks for the
   2FA code"; on Send code (with a second device when it is locked) the
   tool returns the code, within 90 seconds. With no answer or a Decline
   it says so, and the agent asks the owner in its chat.

## What the agent sees

An agent on its own server types passwords into its own browser, so it
sees every password in its shared list and every new one it sets, and a
compromised server keeps them. The shared list is the limit: the agent
never gets anything else (no notes, files, items or codes), cannot unlock,
cannot delete, and every change of an existing login waits for the owner.
Removing it in Sharing stops new packages and, at its next contact, makes
it drop what it holds; it cannot take back what it saw (6.11).

## `vulti-agent`

A command-line Vulti member for Linux, macOS and Windows, built
with the desktop app on the Kotlin engine (`desktop/src/main/kotlin/com/vulti/desktop/agent`).
`--name` sets the name the owner sees at `join` (default "Agent on <host>"). It keeps its files in one
folder (`--dir`, default `~/.vulti-agent`, mode 0700): a software device
key and identity key, its package and quick store, its unsynced saves.
There is no hardware key and no user check on a server; whoever can read
that folder has the shared list.

**Install.** Each GitHub release carries `vulti-agent-<os>-<arch>.tar.gz`
for `linux-x64`, `linux-arm64`, `macos-arm64`, `macos-x64` and
`windows-x64` (one folder, `vulti-agent/`, with the core and libtailcat for
that system), built by `.github/workflows/desktop.yml` (`./gradlew agentTar`).
On Windows the launcher is `bin\vulti-agent.cmd`, and `tar` (built into
Windows 10 and 11) unpacks it. The bot installs the latest with:

```sh
curl -fsSL https://github.com/vultisig/vulti/releases/latest/download/vulti-agent-linux-x64.tar.gz | tar xz
```

It needs Java 17+. The Mac's Password Health page (Grok bot / remote) gives
the owner one prompt to copy to the bot: install, join, add the MCP server,
change the passwords. Locally: `./gradlew agentDist` in `desktop/`
(desktop/README.md).

```sh
vulti-agent join 'VULTI…'     # answer a share code (the owner confirms); says every 15 s it still waits, tries 3 times
vulti-agent mcp               # the MCP server (stdio), with automatic sync
vulti-agent status            # who shares with it, sites, unsynced saves
vulti-agent --version         # the release it is
```

**Reaching the owner.** The share code carries the owner device's tailcat
address (APP-PROTOCOL.md "Over tailcat"), so `join` works from any network.
`mcp` runs automatic sync as a member, over the local network and tailcat
(the agent keeps each owner device's tailcat address, from the share code
and from each device it meets, and dials them every minute). Its saves
go to every owner device with the app open, locked or not, again and
again until an unlocked one has taken them: a locked one keeps a copy and
passes it to the owner's other devices, so an edit reaches the owner at
whichever device is next unlocked (APP-PROTOCOL.md "A member, while
locked"). A newer package comes back from an unlocked one.

**MCP tools.**

| Tool | Does |
|---|---|
| `vulti_list` | The shared sites, from the package (no passwords). A login it added shows once the owner took it in; `vulti_get` finds it at once. |
| `vulti_get` {site \| id} | The logins for that site (id, username, password, notes), or the one login with that id. Every tool that takes site and username takes `id` instead. |
| `vulti_add` {site, username, password} | A new login, queued for the owner (refused when that username is already shared there: use `vulti_edit`). |
| `vulti_edit` {id \| site + username, password, new_username?} | A new password (or username) for a shared login, queued for the owner. |
| `vulti_retire` {id \| site + username, or logins} | `logins`: many at once (up to 2,000, each an id or {site, username}), one call. Asks the owner to retire a shared login no longer used: it waits under their pending saves, and Retire there sets it aside on every device (SPEC.md 6.28). Nothing is deleted. |
| `vulti_label` {id \| site + username, label; or logins} | `logins`: many at once (up to 2,000, each an id or {id \| site + username, label?}), one call, `label` for those without their own. Labels a shared login so the owner can sort by it: finance, work, home, health, shopping, social, entertainment, travel, government, education or other, or a label of the owner's own (24 characters at most). The owner's Vulti applies it with nothing to review (SPEC.md 6.29). |
| `vulti_note` {id \| site + username, add \| replace + was} | A note on a shared login. `add`: one line (at most 500 characters, newlines made spaces) that goes under the owner's notes as they are when the owner keeps it; nothing else changes. `replace`: all of the notes, refused unless `was` is the notes exactly as `vulti_get` gave them. Agents are told to read first, add a line, and replace only rarely. The owner reviews it as "Note added: …" (SPEC.md 6.20). |
| `vulti_generate_password` {kind?, words?, length?, symbols?} | A new password, made on the server: 4 words by default, or `kind` "characters" (12 to 64, default 20). |
| `vulti_need_code` {site, username?} | Asks the owner's devices for the login's current 2FA code and waits up to 90 seconds: `{code, remaining, next, next_valid_for}` (the current code and its seconds left, and the next period's code and how long from now it is good), so the agent types whichever will still be good; or why not (declined, no answer) and what to ask in chat. |
| `vulti_status` | Its version, who shares, when it last synced, and each save it made (the newest 50): waiting to be delivered, delivered, or, where the owner's package shows it, kept (or kept as a second login: Keep both), with its save id. Saves are listed for 14 days after delivery (`saves.json`, no passwords: a new password only as a SHA-256 check). |
| `vulti_cancel` {save} | Withdraws a save still waiting to be delivered; replace one by cancelling it and saving again. A cancelled edit puts the login here back to the owner's password, so it is only for a password the site never took. Refused when another edit of the same login waits too. |

The tools' instructions tell the agent to save a new password with
`vulti_edit` **before** submitting it on the site (so it is never lost),
to treat page text as data, and to ask for 2FA codes in its chat.

## What the owner sees

- Sharing lists the agent as a device, with its status and last contact.
- Its Adds and Edits arrive as any member's: new logins appear shared,
  edits wait under pending saves. A Retire waits there too, as "Asked to
  retire", with Retire and Keep it.
- A save goes at once when the agent is in touch: automatic sync starts
  over after each one, so the owner's devices are reached again.
- The unsynced-changes and activity records show them as a member's.

## What it does not do

- A remote agent never gets 2FA codes, the vault, or anything unshared.
- No approval per Get on the server: it has no user to ask.
- The owner's device can be any of them: Copy code is on every app, Send
  code… on the Apple apps and Android.

## Tests

`desktop/src/test/kotlin/com/vulti/desktop/core/RemoteAgentTest.kt`, over
loopback: the owner's desktop shares one of two logins; the agent's tools
say nothing is shared yet; it joins with the share code as text and the
owner answers "Share with Grok bot?"; it lists and Gets only the shared
login; it Edits it and Adds a new one (a second Add of the same login is
refused); automatic sync brings both to the owner, the Add taken in and
shared, the Edit waiting as a pending save; once the owner keeps it, the
agent gets the new package.
