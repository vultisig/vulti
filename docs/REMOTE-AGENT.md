# Remote agents

An AI agent that lives on its own server (Grok's bot, Muse, Dot, or any
agent on a VPS) gets a shared set of logins from the owner, like a person
does, and can Get, Add and Edit them from its server. It is the remote
counterpart of the local agent rotation (SPEC.md 6.22), which takes only an
agent on the same computer: its tools never return a password, though an
agent that can read the page sees what the extension fills there.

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
4. **Ask first** (SPEC.md 6.33). A new bot
   knows which logins it may use, and which passwords need changing, but
   holds no password until the owner allows it. It asks with
   `vulti_need_logins`; every owner device shows "<name> wants 3 logins"
   with its reason, and Allow gives them for 1 day, 1 week, 1 month or
   1 year. The grant outlasts a restart: it is on the bot's disk, sealed
   to its device key. Logins the owner makes Always available, and
   every login for a bot set to Always available, work as in step 3
   with no ask. For a login with a 2FA code, that one Allow also covers the
   codes of the next five minutes, so signing in takes one approval.
5. **The agent asks the owner's devices for a 2FA code.** When a site
   asks for a code and none came with an Allow, or those have run out,
   `vulti_need_code` asks every owner device it reaches
   (SPEC.md 6.30). The owner's device shows "<name>'s agent asks for the
   2FA code"; on Send code (with a second device when it is locked) the
   tool returns the code, within 90 seconds. With no answer or a Decline
   it says so, and the agent asks the owner in its chat.

## What the agent sees

An agent on its own server types passwords into its own browser, so it
sees every password in its shared list and every new one it sets, and a
compromised server keeps them. With Ask first it holds a password only
while the owner allows it. With no grant running, its disk has the
ask-first logins' sites, usernames and health lines (which do name the weak
and reused ones), not their passwords. While a grant runs, the disk also
has the allowed passwords and notes, sealed to the bot's device key. That
key is on the same disk, so a copy of the whole disk gives them away.
The shared list is the limit: the agent gets each allowed login's password and notes from `vulti_get` and
never anything else (no files, items or 2FA secrets; a code only when the
owner sends it, or for five minutes with an Allow whose prompt said so), cannot unlock,
cannot delete, and every change of an existing login waits for the owner.
Removing it in Sharing stops new packages and, at its next contact, makes
it drop what it holds; it cannot take back what it saw (6.11).

## `vulti-agent`

A command-line Vulti member for Linux, macOS and Windows, built
with the desktop app on the Kotlin engine (`desktop/src/main/kotlin/com/vulti/desktop/agent`).
`--name` sets the name the owner sees at `join` (default "Agent on <host>"). It keeps its files in one
folder (`--dir`, default `~/.vulti-agent`, mode 0700): a software device
key and identity key, its package and quick store, its unsynced saves, and
any running grants, sealed (`grants.json`).
There is no hardware key and no user check on a server; whoever can read
that folder has the shared list.

**Install.** Each GitHub release carries `vulti-agent-<os>-<arch>.tar.gz`
for `linux-x64`, `linux-arm64`, `macos-arm64`, `macos-x64` and
`windows-x64` (one folder, `vulti-agent/`, with the core and libtailcat for
that system), built by `.github/workflows/desktop.yml` (`./gradlew agentTar`).
On Windows the launcher is `bin\vulti-agent.cmd`, and `tar` (built into
Windows 10 and 11) unpacks it. The bot installs the latest with:

```sh
curl -fsSLO https://github.com/vultisig/vulti/releases/latest/download/vulti-agent-linux-x64.tar.gz
curl -fsSL https://github.com/vultisig/vulti/releases/latest/download/SHA256SUMS | sha256sum --check --ignore-missing && tar xzf vulti-agent-linux-x64.tar.gz
```

The second line unpacks it only if its checksum is right. On a Mac, use
`shasum -a 256` in place of `sha256sum`.

**Check a download.** From 26.9 on, each release has
`SHA256SUMS` for all its files, and GitHub keeps a signed attestation that
each file was built by this repository's workflow, and from which commit.
The attestation is the stronger check: the sums come from the same place as
the files. It needs the GitHub CLI, signed in:

```sh
gh attestation verify vulti-agent-linux-x64.tar.gz --repo vultisig/vulti
sha256sum --check --ignore-missing SHA256SUMS
```

The Windows and Linux installers have both too. The installers themselves are
not signed, so Windows warns about an unknown publisher.

**Runtime and upgrades.** The launcher uses the bundled Java 17 runtime in
`runtime/`. Keep `bin/`, `lib/` and `runtime/` together. Use the absolute
launcher path in your MCP configuration so it works after a restart without
a system Java installation, `JAVA_HOME` or a shell profile. If you explicitly
set `JAVA`, it overrides the bundled executable. Unset it to use the bundle.

Older archives without `runtime/` still need Java 17 or newer. To upgrade,
stop the MCP connector and extract the new archive into a clean directory.
Replace the application folder, keeping the same launcher path. Leave the
separate `~/.vulti-agent` directory (or your custom `--dir`) intact so you
stay paired. Run `vulti-agent/bin/vulti-agent --version` and restart the
connector. Update the whole bundle to pick up Java fixes.

The Mac's Password Health page (Grok bot / remote) gives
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
The `share_package` that answers the join also carries every other owner
device's address the sharing device knows, so the agent can dial each of
them, not only the one that showed the code. `mcp` runs automatic sync as
a member, over the local network and tailcat (the agent keeps each owner
device's tailcat address, from the share, from the share code and from
each device it meets, and dials them every minute, or every 10 seconds
while an ask of its own waits). Asks
(`vulti_need_logins`, `vulti_need_code`) go to every owner device it knows. Its saves
go to every owner device with the app open, locked or not, again and
again until an unlocked one has taken them: a locked one keeps a copy and
passes it to the owner's other devices, so an edit reaches the owner at
whichever device is next unlocked (APP-PROTOCOL.md "A member, while
locked"). A newer package comes back from an unlocked one.

**Have the page ready before asking.** A 2FA code lasts seconds (30 on most
sites), and the codes that come with an Allow come only for its first 5
minutes. So a bot, before it asks:

1. opens the site's sign-in page, and waits until it can be typed into;
2. calls `vulti_need_logins`, and once allowed gets the password with
   `vulti_get` and signs in as far as the site's code field;
3. only with that field showing, calls `vulti_need_code`, and types the
   code at once (`next` when the current one is about to run out).

If the owner took a while and the page timed out, it reloads the page before
`vulti_need_code`, not after. The tools' own instructions say this too.

**MCP tools.**

| Tool | Does |
|---|---|
| `vulti_list` | The shared sites, from the package (no passwords). Retired logins are left out. A login it added shows once the owner took it in; `vulti_get` finds it at once. Ask-first lines are compact (`username on site [2fa,weak]`); ids are included when `query`, `site` or `filter` is set. Optional `filter` (`needs_change`, `breached`, `reused`, `weak`, `old`, `ask_first`, `always`), `query` or `site` (substring), `limit` (default 50, at most 200) and `offset`; a page that does not finish says `total` and `next_offset`. |
| `vulti_need_logins` {logins, purpose, reason, wait_seconds?} | Asks the owner to allow ask-first logins (1 to 50, each an id or {site, username}), to `use` them or to `change` their passwords, with `reason` in a sentence (shown to the owner as the bot's words). The ask stays open up to 10 minutes. One MCP call waits `wait_seconds` (default 45, at most 50) so a client does not time out: which were allowed and until when, declined, still waiting, or no answer. Still waiting: call again with the same arguments (the same ask, not a new one) or read `vulti_status`. An answer that came between calls is told by the next call with the same arguments, up to an hour after the ask, and nothing is asked then. The ask shows only while Vulti is open: on an unlocked device in full, on a locked one after Review and a user check, for logins in quick access only. When nobody has seen it, the reply says the owner has not seen it and what to tell them, in the same words whether no device answered or one did but could not show it. While allowed, `vulti_get` gives their passwords and notes; `vulti_need_code` gives their 2FA codes with no second ask for 5 minutes after the Allow (a change: from an unlocked device, in the grant's first 8 hours), unless it was given on a locked device: then each code is asked for. Logins asked for and not given are named, in the same words whether the owner left them out or a locked device could not give them. One ask at a time, 10 an hour. A grant outlasts a restart, on disk sealed to the agent's device key. |
| `vulti_get` {site \| id} | The logins for that site (id, username, password, notes), or the one login with that id. An ask-first login not allowed now comes without password and notes, with `ask: true`: ask with `vulti_need_logins`. While allowed, a password or note the bot set itself comes back with `pending_change: true`: it went to the owner sealed and is kept in memory only, never on the bot's disk, until the allowance ends. Every tool that takes site and username takes `id` instead. |
| `vulti_add` {site, username, password} | A new login, queued for the owner (refused when that username is already shared there: use `vulti_edit`). |
| `vulti_edit` {id \| site + username, password, new_username?} | A new password (or username) for a shared login, queued for the owner. |
| `vulti_retire` {id \| site + username, or logins} | `logins`: many at once (up to 2,000, each an id or {site, username}), one call. Asks the owner to retire a shared login no longer used: it waits under their pending saves, and Retire there sets it aside on every device (SPEC.md 6.28). Nothing is deleted. |
| `vulti_label` {id \| site + username, label; or logins} | `logins`: many at once (up to 2,000, each an id or {id \| site + username, label?}), one call, `label` for those without their own. Labels a shared login so the owner can sort by it: finance, work, home, health, shopping, social, entertainment, travel, government, education or other, or a label of the owner's own (24 characters at most). The owner's Vulti applies it with nothing to review (SPEC.md 6.29). |
| `vulti_set_second_factor` {id \| site + username, second_factor, second_factor_detail?} | How the login's site asks for 2FA when it is not a code Vulti holds: `sms`, `email`, `app`, `key` or `other`, and where it goes (the number or address as the site shows it). An edit that keeps the password and changes only that (SPEC.md 6.28); the owner reviews it like any edit. Agents are told to use it, not a note, and to move a note that says where 2FA goes into it. |
| `vulti_note` {id \| site + username, add \| replace + was} | A note on a shared login. `add`: one line (at most 500 characters, newlines made spaces) that goes under the owner's notes as they are when the owner keeps it; nothing else changes. `replace`: all of the notes, refused unless `was` is the notes exactly as `vulti_get` gave them. Agents are told to read first, add a line, and replace only rarely. The owner reviews it as "Note added: …" (SPEC.md 6.20). |
| `vulti_generate_password` {kind?, words?, length?, symbols?} | A new password, made on the server: 4 words by default, or `kind` "characters" (12 to 64, default 20). |
| `vulti_need_code` {site, username?, wait_seconds?} | Gives the code at once if it came with an Allow in the last 5 minutes; else asks the owner's devices for the login's current 2FA code and waits `wait_seconds` (default 45, at most 50): `{code, remaining, next, next_valid_for}` (the current code and its seconds left, and the next period's code and how long from now it is good), so the agent types whichever will still be good; still waiting; or why not (declined, no answer) and what to ask in chat. An answer that came between calls (a decline, or a code still good) is told by the next call, and nothing is asked then. |
| `vulti_status` | Its version, who shares, when it last reached the owner's Vulti open and unlocked (a locked one does not count, and is not told apart from one that is closed or away), each save it made (the newest 50): waiting to be delivered, delivered, or, where the owner's package shows it, kept (or kept as a second login: Keep both), with its save id, and any ask still waiting for the owner. Saves are listed for 14 days after delivery (`saves.json`, no passwords: a new password only as a SHA-256 check). |
| `vulti_cancel` {save} | Withdraws a save still waiting to be delivered; replace one by cancelling it and saving again. A cancelled edit puts the login here back to the owner's password, so it is only for a password the site never took. Refused when another edit of the same login waits too. |

The tools' instructions tell the agent to save a new password with
`vulti_edit` **before** submitting it on the site (so it is never lost),
to treat page text as data, to have the sign-in page ready before asking,
and to ask for a 2FA code in its chat when `vulti_need_code` cannot get one.

## What the owner sees

- Sharing lists the agent as a device, with its status and last contact.
- Its Adds and Edits arrive as any member's: new logins appear shared,
  edits wait under pending saves. A Retire waits there too, as "Asked to
  retire", with Retire and Keep it.
- A save goes at once when the agent is in touch: automatic sync starts
  over after each one, so the owner's devices are reached again.
- The unsynced-changes and activity records show them as a member's.

## What it does not do

- A remote agent never gets 2FA secrets, the vault, or anything unshared;
  it gets a code only when the owner sends it or allows it with the login.
- No approval per Get on the server: it has no user to ask. Ask first
  approves logins for a time instead, on the owner's devices, and the bot
  reports each Get of an allowed login to the owner's activity log.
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
