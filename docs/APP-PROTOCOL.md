# Vulti app protocol v3 (local network)

How the Mac, iPhone and Android apps talk to each other. The cryptography
is in `vulti-core`; this document only defines who connects to whom and
the order of messages, so that independently written apps interoperate.

Changes from v1: setup has no code or fingerprint to confirm; an unlock
unlocks **both** devices and leaves them **linked** with live sync; any
device can show the unlock QR, not only the Mac.

Changes from v2: a device can hold several vaults and keeps no list of
them (see "Vaults on a device"); every QR carries the vault's name; the
scanning device asks for its approval once, right after the scan.

Added to v3 (compatible: a device that does not know them ignores the new
messages): files. See "Files" and the `blob_*` messages of the link.

Added to v3 (compatible): sharing chosen logins with other people. See
"Sharing". It adds the session purpose `share`.

Added to v3 (compatible): automatic sync on the local network, with no QR.
See "Automatic sync". It adds the session purpose `sync`.

**The Mac** in this document is the role, not the brand: a Windows or Linux
computer running the desktop app (`desktop/`, docs/SPEC.md 8.6) takes it on
the wire exactly as the Mac does: device id `1`, setup host, always the host
of an unlock. "Mac accounts" are the accounts on that computer, and the
shared folder is `C:\Users\Public\Vulti` on Windows and
`/var/lib/vulti/shared` on Linux, with the same layout and the same rule
that a file is trusted only by who owns it.

## Vaults on a device

A device stores each vault as one encrypted blob, found only by the vault's
name. Nothing on the device lists the vaults or their names.

- **Slot.** `VaultSlot(deviceKey, name)` costs one device-key operation (so
  one biometrics / passcode approval) and gives `tag()` and `seal` / `open`.
  The blob is stored as a file named `tag()` in one `slots` directory. No
  file under that tag means "no vault with that name on this device".
- **Blob contents** (before `seal`), UTF-8 JSON:
  `{"v":1,"share":"<b64 KeyShare.toBytes()>","vault":"<b64 Vault.toBytes()>","log":"<b64 VaultLog.toBytes()>","roster":{"1":"<b64 x963>","2":"...","3":"..."},"names":{"1":"<device name>",...}}`.
  The key share lives here and nowhere else. The blob is written again after
  every change to the log, so a device keeps the `VaultSlot` in memory while
  that vault is unlocked and drops it on lock.
- **Filler slots.** When the `slots` directory is first created the app writes
  between 5 and 11 `decoyVaultSlot()` files into it. Deleting a vault removes
  its file and writes one new filler. The app can never tell a filler from
  a vault, and must not try. (These are not the decoy vault, below.)
- **Names.** Always pass what the user typed through `normalizeVaultName`
  before showing it or putting it in a QR. Name fields always start empty:
  nothing is offered or remembered, when creating a vault or unlocking.
- **Main vault.** At most one vault per device is the main vault: the one
  Get, Add, Fill and Save use while locked. For it the device also keeps,
  outside the slots: `Vault.toBytes()` (public), the quick store, and an
  inbox of locked saves. Each inbox item is the first 8 bytes of
  SHA-256(`Vault.toBytes()`) followed by `Vault.sealEntry(...)`. When a vault
  is unlocked, inbox items with its prefix are added to its log (before the
  first reconcile) and removed. The quick store is rebuilt only from the main
  vault. A vault is the main vault if its `Vault.toBytes()` equals the stored
  one. A device's one real vault is its main vault: it is marked at setup,
  and again whenever a real vault that is not marked is unlocked. There is
  no setting for it. This marker shows that a vault
  exists, not its name and not how many others there are.

## The decoy vault

A device holds one real vault, found by its name, and that vault's **decoy
vault**, which opens for every other name. There is no "no such vault"
answer once a device has a vault.

- **What it is.** An ordinary vault under the same key shares, created by
  the real vault: `realUnlocked.createDecoy(share)` gives its `Vault`. Any
  two devices unlock it with the normal unlock protocol. The real vault's
  unlocked session can also open it alone (`realUnlocked.openDecoy(vault)`)
  to write what it holds. The decoy's key does not open the real vault.
- **Where it is.** In the slot `VaultSlot.decoy(deviceKey)`, with the same
  blob format as any vault (the same `share`, `roster` and `names`; the
  decoy's `vault` and its own `log`).
- **Finding a vault for a name** (one approval, up to two key operations):
  derive the slot for the name; if it holds a vault, that is the real
  vault. If not, open the decoy slot; if it holds a vault, continue with
  that one exactly as if it had been found by name: same screens, same QR
  (carrying the name as typed), same messages. Only when both are empty
  does the device say it has no vault. The scanning device does the same
  with the name from the QR, so a wrong name opens the decoy on both.
- **State.** `VaultContents.decoy` of the real vault is its `DecoyState`:
  the decoy `Vault` bytes and the ids of the entries that show in it. It is
  stored in the real vault's log by saving `decoyEntry(state)` like an
  edited entry (`updatedAt = max(now, old + 1)`), so it syncs with the real
  vault. `reconcile` never returns it among `entries`.
- **Keeping the decoy up to date.** Whenever a real vault is unlocked, and
  after every change to its contents while unlocked:
  1. If `contents.decoy` is null, create the decoy
     (`createDecoy`) and save `decoyEntry` with no ids. (A vault from before
     this feature gets its decoy this way at its first unlock.)
  2. If the decoy slot is empty, or its `vault` differs from
     `contents.decoy.vault`, replace it: that vault, an empty log, the real
     vault's share, roster and names.
  3. `openDecoy(...).mirror(decoyVault, decoyLog, wanted, now)` with
     `wanted` = the real entries whose ids are in `contents.decoy.ids`. If it
     returns true, save the decoy slot.
  Files are never in the decoy (`mirror` skips them). A device that is not
  part of an unlock catches up at its next real unlock; two devices that
  open the decoy together sync it over the link like any vault.
- **The decoy vault looks like any vault.** No screen may differ between
  the two. So the decoy vault has a decoy state of its own, with nothing
  behind it: when the unlocked vault is the decoy and `contents.decoy` is
  null, save `decoyEntry` with an empty `vault` and no ids. "Show in decoy"
  then works there as it does in the real vault (it saves `decoyEntry` with
  the new ids into the decoy vault's log); `mirror` leaves that record alone.
  None of the three steps above runs in the decoy vault. It is never the
  main vault, so Get, Add, Fill and Save and the quick store never use it.
  Other edits made in the decoy are
  allowed and are overwritten by the next real unlock.
- **Deleting the vault** from the real vault removes the real slot and the
  decoy slot, and writes a filler slot for each. From the decoy vault the
  real slot cannot be found, so Delete vault there removes every slot (and
  writes new fillers), the main vault's files and the blob store: the device
  is left with no vault either way.

## Renaming the vault

The name is how each device finds the vault, so all three devices change it
together, in one sitting, like setup. The Mac hosts, with the vault unlocked
there (Settings, Rename vault); both phones scan, one after the other. Each
connection is an ordinary `unlock` session: the QR carries the name the Mac
unlocked with, the phone asks for its approval once after the scan and
finds its vault for that name (see "After a scan"), and peers are pinned.

Per phone, after the session opens:

1. H→G `{"t":"rename_request","challenge":"<b64 Vault.unlockChallenge()>","name":"<new name, normalised>","host":"<host device name>"}`.
   This comes where `unlock_request` would; a guest accepts either as the
   first message.
2. The guest MUST check that `challenge` equals the `unlockChallenge()` of
   the vault it found, derives the slot for the new name (under the scan's
   approval), shows "Renaming vault" with the new name, and answers
   G→H `{"t":"rename_ready"}`. The connection stays open. The second phone
   must be a different device from the first.

When both phones are ready:

3. H→both `{"t":"rename_commit"}`. Each phone writes its vault into the new
   name's slot (the old slot stays for now) and answers `{"t":"renamed"}`.
4. The Mac writes its own vault into the new slot, then H→both
   `{"t":"rename_done"}`. Every device, on sending or receiving it, removes
   the old slot (no filler: the new slot took its place, so the number of
   slots is unchanged). Connections close. The
   Mac locks; every device shows "Renamed" and the new name once.

Rules:

- Nothing is written before `rename_commit`. Cancel, an `error` or a lost
  connection before it leaves every device as it was.
- A phone that wrote the new slot but never gets `rename_done` keeps both
  slots, so both names open the vault there; it must not delete either.
- A new name whose slot is the vault's current slot changes nothing on that
  device; the messages are the same.
- **In the decoy vault** the same screens and messages run and no device
  writes or removes anything (every name already opens the decoy). The
  phones are in their decoy too, because they found it for the QR's name.
- Only the real vault's slot moves. The decoy slot, the main vault's files
  and the blobs are not named and stay.

## Adding a device

A new device takes the place of a lost one, the Mac included. Either of the
two devices that still have the vault hosts (Settings, Add device), with the
vault unlocked there: the **host**, id `h`. The other device that has the
vault (the **survivor**, id `s`) scans first, then the new device. The new
device takes the lost device's id `l`, the third of 1, 2 and 3 (`l = 6 - h -
s`). The host and the survivor reshare their key shares (SPEC 6.8) to ids 1,
2 and 3, so the lost device's share no longer combines with anything. `P`,
the entry key and every record stay as they are. Any device can be any of
the three: the Mac scans with its camera.

The survivor's connection is an ordinary `unlock` session, as for a rename:

1. H→S `{"t":"add_request","challenge":"<b64 Vault.unlockChallenge()>","host":"<host device name>"}`
   where `unlock_request` would come. S checks the challenge as for an
   unlock, takes `h` from the host's pinned identity, shows "Adding a
   device" and answers S→H `{"t":"add_ready"}`. The host takes `s` from the
   survivor's pinned identity.

The new device's connection is a session of purpose **reshare**, unpinned,
like setup; its QR carries the vault name, and the new device must have no
vault (as for setup):

2. N→H `{"t":"confirmed","name":"<device name>"}`; the host refuses an identity that is its own or
   the survivor's. H→N `{"t":"assigned","device_id":l}`.
3. H→S,N `{"t":"roster","devices":{...},"public_shares":"<b64 old KeyShare.publicShares()>","names":{...}}`
   (`names` as in setup: the host's, the survivor's as the host knows it,
   and the new device's; never the lost device's):
   the old roster with `l` now the new device's key. S checks that only `l`
   changed; N checks that `l` is its own key and takes `h` as the id whose
   key is the host it is talking to (not `l`). All three keys must differ.
4. S and N open a peer link through the host (setup steps 5-7, with `relay`
   `from`/`to` their ids; the lower id makes the offer, so device 2 in
   setup).
5. S→H `{"t":"dealing"}` from `ReshareSession(share, [h, s] in id order)`;
   H→S,N `{"t":"dealings","dealings":{"h":...,"s":...}}`.
6. Shares: H→S and H→N `{"t":"share","from":h}` (each for its recipient);
   S→H `{"t":"share","from":s}`; S→N the same, inside the peer link only,
   so the host never holds two shares of the new set.
7. Every device calls `reshareFinalize(id, public_shares, [h, s], dealings,
   shares)`; S,N→H `{"t":"ready","vault_key":...}`, which must equal the
   vault key.
8. H→N `{"t":"vault","vault":...,"decoy":...}` as in setup. N saves its new
   vault (and its decoy vault) and answers `{"t":"saved"}`.
9. The host saves its new share and roster, in the vault's slot and in the
   decoy vault's slot (which keeps a copy of both), overwriting the old
   share. Then H→S `{"t":"add_commit"}`; S saves the same way and answers
   `{"t":"saved"}`.
10. H→S,N `{"t":"done"}`. Connections close. The host locks; all three show
    that the device was added. The new device gets the entries at its first
    unlock.

With the Mac as host (`h = 1`) and a lost phone, every message is the same
as before this section allowed other hosts, so an older phone still takes
part.

Rules:

- The order of saving keeps the vault usable: until the host saves, nothing
  that works has changed (a new device that saved without a `done` holds a
  vault nobody else can unlock with; delete it there and add it again). After
  the host has saved, the host and the new device unlock together even if
  the survivor never got `add_commit`; that device is then replaced the same
  way.
- **In the decoy vault** the host runs steps 1-7 the same, then fails with
  "Could not add the device", and nothing is saved on any device. A survivor
  in its decoy vault never saves.
- A replacement Mac can have any id, and a phone can be id 1: nothing but
  setup ties an id to a kind of device.
- The lost device keeps its quick store and device key; they cannot be
  revoked from here (SPEC 10.3).

## Files

A file in the vault is an entry with `file` set (a `FileRef`) plus a
**blob**: the file encrypted under its own key, named by its **blob id**
(`fileBlobId`, the hex SHA-256 of the blob). The entry is in the vault log
like any other and syncs with it. The blob is not in the log.

- **Blob store.** One `blobs` directory per device, outside the slots; each
  blob is a file named by its blob id. The directory is shared by all vaults
  on the device and a blob does not say which vault it belongs to. Phones
  keep it in the app's own container, not the shared one. Before using a
  blob id from another device as a file name, check `isFileBlobId`.
- **Adding a file** (unlocked only). `sealFile(bytes)`; write the blob to
  the blob store; only then save the entry: `host`, `username` and
  `password` empty, `quick = false`, `file = FileRef(label, name, mime,
  size, blob: blobId, key)`. Refuse a file over `maxFileSize()` (16 MiB)
  before reading it into memory where the platform gives its size.
- **Editing** changes `file.label` and `notes` only. The blob, name, size
  and key never change.
- **Deleting** saves the entry again with `deleted = true` and `file` left
  in place.
- **After every reconcile** (`VaultContents`): delete from the blob store
  every id in `goneBlobs`; the ids in `blobs` that are not in the blob
  store are *missing* and are asked for over the link (below). An entry
  whose blob is missing is shown as not on this device yet.
- **Opening**: `openFile(entry.file, blob)`. It fails unless the blob is
  exactly the one the entry names.
- **Delete vault** also deletes the blobs in that vault's last `blobs`
  list.

## Sharing

The vault's **owner** (the person with the three devices) marks logins as
shared and names **members**: other people's phones, or other accounts on
the owner's Mac. A member's device gets the shared logins, builds its own
quick store from them under its own device key, and can then Get them (and
Fill), propose changes to them and Add new ones. A member never has a key
share: it cannot unlock, list or delete, and it never sees a login that is
not shared.

### State

`VaultContents.shared` is the vault's `SharedState`: `all` (share every
login), `ids` (the entries marked as shared) and `members`. It is stored
in the vault's log by saving `sharedEntry(state)` like an edited entry
(`updatedAt = max(now, old + 1)`), so it syncs between the owner's devices.
`reconcile` never returns it among `entries`. A vault that has never shared
has `shared == null`; treat that as `all = false`, no ids, no members, and
create it (`createdAt = now`) on the first change.

- **What is shared** is always `sharedLogins(state, contents.entries)`: no
  files, and nothing without a password or a one-time code.
- **Marking** an entry adds its id to `ids`; unmarking removes it. `ids`
  may name entries that do not exist; never prune it.
- A **member** is `SharedMember(id, name, kind, key, identity, uid,
  addedAt)`: `id` is 16 random bytes as lowercase hex; `kind` is `"phone"`
  or `"mac"`; `key` is the public half (X9.63) of the member device's quick
  device key; `identity` is a phone's identity key (empty for `"mac"`);
  `uid` is a Mac account's user id (0 for `"phone"`).
- **Tracking.** Each member also carries what the owner knows about its
  device, kept in the same record so every device of the owner shows the
  same: `lastSeen` (Unix seconds when the member's device last took a
  package; 0 = never) and `synced` (the `sharedDigest` of the logins it is
  known to hold; empty = nothing yet). `sharedDigest(state,
  contents.entries)` changes exactly when what members are given changes.
  A member is **up to date** when `synced` equals the current digest. For
  `"mac"` members there are also `sent` and `sentSeq`: the digest and `seq`
  of the package last written for it. Save the state only when one of
  these values really changes.
- **The decoy vault** has all of this too, on what the decoy holds, with
  its own state in its own log. Nothing may differ on screen.

### The package

What a member receives is `sealSharePackage(member.key, SharePackage(vault:
Vault.toBytes(), roster: <the vault's three identity keys>, from: <owner's
device or account name>, member: member.id, seq: <now, Unix seconds; above the `seq` its `share_hello` gave (at most an hour ahead), so a package made in the same second still counts>,
logins: sharedLogins(...)))`. Only the member's device opens it:
`openSharePackage(deviceKey, ownPublicKey, sealed)`, one device-key
operation, so under a user approval.

A member device, on a package it accepts:

1. Checks `package.member` is its own member id (when it has one) and that
   `package.seq` is greater than the `seq` it last stored. Otherwise it
   keeps what it has.
   It refuses a package whose `vault` is its own main vault ("This is your
   own vault").
2. Keeps what it is given in its own place, beside any vault of the
   device's own (iPhone and Mac: a `member` folder next to the main vault's
   files; Android: `member/`): `package.vault` (the public `Vault` bytes
   that Add seals with), a **shared quick store** rebuilt from
   `package.logins` with `QuickStore.rebuild` under the same approval, and
   the sealed package itself (the unlocked vault opens it to list the
   shared sites).
3. Stores its **membership** there too (never in a slot): `{"v":1,"member":"<id>","from":"<package.from>","seq":<seq>,"key":"<b64 own public key>","roster":{"1":"<b64>",...},"owner":<owner's uid, Mac only>,"mark":"<vault mark>"}`.
   The **vault mark** is the first 8 bytes of SHA-256(`Vault.toBytes()`) as
   16 lowercase hex characters.

A device is a member exactly when it has a membership. Then:

- **Get and Fill** search the device's own quick store and the shared one,
  under the same one approval.
- A Get result from the shared quick store has `FoundLogin.shared` set (the
  app sets it; the core returns false).
- A **save for the owner** is `Vault.sealEntry` with the shared vault,
  queued in the inbox (marked with the shared vault), and upserted into the
  shared quick store. Those saves are delivered to the owner as described
  below and removed from the inbox once delivered. A save goes to the owner
  when it is:
  - a locked **Edit** of a shared result (`editOf` set, as on any locked
    device);
  - an **Add** with "Save to" set to the shared logins, on a device with a
    vault of its own;
  - any Add on a member with no vault of its own.
  Otherwise Add and Edit go to the device's own main vault as usual.
- A device with a vault of its own can become a member, and a member can
  set up or join a vault, keeping what is shared. One of the shared vault's
  own devices (its identity is in the vault's roster) is refused by the
  host with `share_denied`, before anything is asked. **Leaving** removes
  the membership, the shared vault, the shared quick store, the package and
  the shared vault's inbox items; the device's own vault is untouched.

### The owner taking in a member's saves

For each delivered save (the bytes of `Vault.sealEntry`, at most 65536
bytes), first `UnlockedVault.memberSaveAllowed(save, contents.entries,
state)`: false drops it. That is a save that does not open, or one whose
login (site and `editOf`, or else username) is an existing login that is
not shared (always true while `state.all`). A member never sees such a
login, so only a forged save names one. For each save that is kept:
`VaultLog.add` it and, unless `state.all`, add `acceptedEntryId(save)` to
`state.ids` and save the state; then reconcile. A save for a new login
becomes an entry and is shared at once. A save that would change a shared
login is a pending save like any other.

### Phones: the `share` session

The owner's device must be unlocked. It shows a QR that is exactly
`SessionInitiator(.share).qr()`: no vault name is appended. A scanner whose
`splitQr` fails tries `readOffer` on the whole text; purpose `share` starts
this flow. Transport, `hello` and `finish` are as for every session.

- **Pinning.** The host passes `allowedPeers = null`. A guest that is a
  member passes the identity keys of its stored `roster`; a guest that is
  not passes `null`. So a member can only reach its own owner's devices.
- The guest asks for biometrics / device passcode once ("Get shared
  logins?"). The only thing that needs it is opening the package and
  rebuilding the quick store in step 4, and the owner may take a while to
  answer in step 2. So a guest whose approval only lasts a short time
  (Android) asks when the package arrives, not after the scan; either way
  the package MUST be opened under an approval that is still valid, asking
  again if it is not. The host waits up to 120 s for `share_done`.

1. G→H `{"t":"share_hello","name":"<guest device name>","key":"<b64 X9.63 of the guest's device key>","member":"<member id, or empty>","mark":"<vault mark of the guest's membership, or empty>","seq":<stored seq, or 0>,"saves":["<b64 save>",...]}`.
   `saves` is the guest's inbox, at most 256 items; a non-member sends none.
2. If `member` is not empty and `mark` is not the vault mark of the vault
   the host has unlocked (for example the host is in its decoy vault, or
   the guest is a member of the other one): H→G `{"t":"share_denied"}`,
   close. The guest keeps its membership and everything it holds, and
   shows "Not shared". Nothing is taken in. Otherwise the host looks for a
   member whose `id` is `member`:
   - **Found**, with `identity` equal to `SecureSession.peerIdentity()` and
     `key` equal to the message's `key`: take in the saves (above), then go
     to step 3. No question is asked.
   - **`member` empty**: show "Share with <name>?" with **Share** and
     **Don't**. Don't: H→G `{"t":"share_denied"}`, close. Share: add
     `SharedMember(new id, name, "phone", key, peerIdentity, 0, now)` to the
     state (a member with the same `identity` is replaced), save it, go to
     step 3. Any `saves` are ignored.
   - **Anything else** (an id that is not a member, or one whose identity
     or key differ): H→G `{"t":"share_removed"}`, close. The guest leaves
     (see "Leaving") and shows "No longer shared".
3. H→G `{"t":"share_package","package":"<b64 sealSharePackage(...)>"}`.
4. The guest opens and accepts the package (above), deletes the inbox items
   it sent, and answers `{"t":"share_done"}`. Both close. On `share_done`
   the host sets the member's `lastSeen = now` and `synced` to the
   `sharedDigest` the package was built from, saves the state, and shows
   "Shared with <name>". Without `share_done` neither value changes.

A phone member also gets changes, and delivers its saves, automatically
whenever it and an unlocked device of the owner have the app open on the
same network (see "Automatic sync"); scanning the share QR again still
works.

### Mac accounts: the shared folder

Other accounts on the owner's Mac are reached through
`/Users/Shared/Vulti`. Everything in it is public or sealed. Every
directory the app creates there gets mode 0777 and every file 0644, set
explicitly after creating it; files there are written without any
data-protection option. Because any account can write there, **who owns a
file** (its user id from `lstat`) is the only thing trusted about it: a
file is used only if it is a regular file, not a link, at most 1 MiB, and
owned by the account it must come from.

- `people/<uid>.json`, owned by `<uid>`: a **card**,
  `{"v":1,"uid":<uid>,"name":"<account's full name>","key":"<b64 X9.63 of that account's device key>"}`.
  The app writes its account's card at launch when the account has no vault
  of its own, and keeps it current.
- `shares/<uid>/<vault mark>.bin`, owned by the owner's account: the
  package for the member account `<uid>`.
- `shares/<uid>/<vault mark>.removed`, owned by the owner's account, empty:
  the member was removed.
- `shares/<uid>/<vault mark>.seen`, owned by the member account `<uid>`:
  `{"v":1,"seq":<seq of the package it last accepted>,"at":<Unix seconds>}`.
- `inbox/<vault mark>/<random>.bin`, owned by a member's account: one save.

**Owner (Mac, unlocked).** Sharing lists the accounts that have a valid
card and are not members. Choosing one adds
`SharedMember(new id, card.name, "mac", card.key, <empty>, card.uid, now)`.
On every unlock and after every change to the contents or the state, for
each `"mac"` member: if its package file is missing or the current
`sharedDigest` differs from the member's `sent`, write the package and set
`sent` to that digest and `sentSeq` to the package's `seq`; and remove any
`.removed` file. At the same times, and when the app comes to the front
while unlocked, read the member's `.seen` file: if its `seq` equals
`sentSeq`, set `synced = sent`; set `lastSeen` to its `at` if that is later
(never later than now). When a member is removed: delete its package and
write the `.removed` file. On every unlock, and when the app comes to the
front while unlocked: take in every file in `inbox/<vault mark>/` that is
owned by a current `"mac"` member's `uid`, then delete it.

**Member account (Mac).** Every account publishes its card. While it is
not a member, the app looks in `shares/<own uid>/` for packages (never one
for its own main vault). For one, it shows
"<owner account's full name> shared logins with you" with **Use** and
**Not now**; the name comes from the system for the file's owner, never
from the file. Use: one approval, open the package, accept it, and store
the file's owner as `owner` in the membership. From then on only
`shares/<own uid>/<mark>.bin` owned by `owner` counts. When that file
changes, the next Get opens it and rebuilds the quick store under the
Get's own approval, before the lookup. Every time the account accepts a
package it writes its `.seen` file. A `.removed` file owned by `owner`
makes the account leave and show "No longer shared". A missing package
changes nothing. Every Add also writes the save to `inbox/<mark>/`.

## Automatic sync (no QR)

Devices that belong together sync on their own when they are on the same
network and the app is open: the owner's devices with each other, and the
owner's devices with phone members. Nobody scans anything. Nothing new can
join this way: a device takes part only if it is already in the vault's
roster or already a member. Adding a member is still only the `share` QR
and "Share with <name>?".

### Who advertises, who connects

- **Host**: a device whose vault is **unlocked** while the app is in the
  foreground (the Mac and the desktop app: while the vault is unlocked,
  window shown or not). It advertises `_vulti._tcp` with the TXT record
  `auto=1` and an instance name of 16 random lowercase hex characters, new
  each time it starts advertising. The record carries nothing else: no
  device name, no vault name, no key. It stops advertising when it locks.
  It listens on a port of its own, apart from any QR session's: on this
  port the host speaks first (`offer`), on a QR session's port the guest
  does (`hello`).
- **Guest**: every device with the app in the foreground that has a main
  vault (locked or not) or a membership. It browses for `_vulti._tcp`
  instances with `auto=1` and connects to each one it sees, once per
  appearance. **A locked device never advertises**, and neither does a
  member, so on a network only an unlocked owner device can be seen at all.
- Two unlocked devices of the same vault both host and both browse; the
  one with the **lower device id** connects at once, the higher one only
  after 3 s and only if no link between them exists by then.
- A QR session (`pair`, `unlock`, `reshare`, `share`) on screen always
  comes first: a device may delay or refuse an automatic connection while
  it hosts one, never the other way round.

### Opening an automatic session

1. G connects. H→G plain `{"t":"offer","qr":"<SessionInitiator(.sync).qr()>"}`,
   a new initiator for every connection.
2. G refuses (closes, nothing shown) unless `readOffer(qr).purpose` is
   `sync`. Then it answers `hello` exactly as in "Opening a session", with
   `SessionResponder(qr, allowedPeers: P)`; H `finish`es with the same
   rule. **Both sides always pin**; `allowedPeers` is never null here.
   - A guest that is an owner device: `P` = the identity keys of its main
     vault's roster, minus its own. A locked device keeps this roster
     beside its main vault (the `roster` of the slot blob, public keys
     only), written whenever it saves the main vault; a device without it
     does not take part until its next unlock writes it.
   - A guest that is a member: `P` = its membership's `roster`.
   - The host: `P` = the other two devices of the unlocked vault's roster,
     plus the `identity` of every `"phone"` member of its `SharedState`.
   A handshake that fails closes the connection with nothing shown. (A
   real-vault member reaching a host in its decoy ends here, since the
   decoy's members do not include it; to the guest that looks the same as
   `sync_none`.)
3. G→H `{"t":"sync_hello","mark":"<vault mark of its main vault or membership>","device":<its device id, or 0 for a member>,"unlocked":<bool>,"member":"<member id, or empty>"}`.
4. If `mark` is not the vault mark of H's unlocked vault (the host is in its
   decoy, or the guest belongs to the other vault), H→G `{"t":"sync_none"}`
   and both close. **The guest shows nothing and changes nothing**, exactly
   as after a sync with nothing new. A guest MUST NOT tell this case apart
   on screen from an ordinary sync.
5. Otherwise, by what the guest is:
   - **An owner device that is unlocked** (both unlocked, same vault): the
     session becomes a **link**, as after an unlock (step 6 of "Unlock and
     link" and everything after it: summary, delta, `changed`, blobs,
     pings, `bye`).
   - **An owner device that is locked**: see "A locked device of the
     vault".
   - **A member**: see "A member".

### A locked device of the vault

A locked device cannot open its vault's slot (that needs the user), so it
cannot merge records. What it can use at once is its quick store, so the
host sends it what Get needs, and the log itself catches up at the
device's next unlock, as before.

1. G→H `{"t":"device_hello","key":"<b64 X9.63 of its quick device key>","seq":<seq of the last device package a Get used, or 0>,"saves":["<b64 inbox item>",...]}`.
   `saves` is its inbox (at most 256 items).
2. H takes in the saves (`VaultLog.add`, then reconcile, as when an inbox
   is merged on unlock) and the guest deletes them once H answers.
3. H→G `{"t":"device_package","package":"<b64 sealDevicePackage(key, DevicePackage(mark, seq: now, entries))>"}`,
   where `entries` is what H's own quick store is rebuilt from for this
   vault (`sealDevicePackage` keeps only what the quick store uses: the
   opened entries have no ids or dates and go to `QuickStore.rebuild`
   only, never into a log), and `seq` is above the guest's `seq` (as for share packages).
   If the guest's `seq` is the seq of the package H last sent it and
   nothing in `entries` changed since, H sends `{"t":"device_same"}`
   instead. (A guest cannot read the seq of a package still waiting
   sealed, so a host may resend one it already sent.)
4. The guest stores the sealed package beside its main vault, replacing
   the one it had, and answers `{"t":"device_done"}` (after `device_same` too). The **next Get** (or
   Fill, or locked save) opens it and rebuilds the quick store with
   `QuickStore.rebuild` under that Get's own approval, before the lookup,
   then deletes it. A package whose `mark` is not the main vault's, or
   whose `seq` is not above the last one used, is deleted without a
   rebuild. An unlock of the main vault deletes any waiting package.
5. H records `noteSynced(device, name, now)` (Settings shows it as the
   device's last sync), keeps the connection open, and sends a new
   `device_package` whenever `entries` changes, until either side locks,
   goes to the background or leaves the network. Pings as on a link.

The guest shows only its usual "Synced <time>" line; it asks for no
approval during the session.

A device package is sealed to the device's key but not signed. What vouches
for it is that it arrived inside a session pinned to the vault's roster;
it is stored with the app's own files, like the quick store it replaces, so
anyone able to plant it could equally replace the quick store. It carries
what the quick store holds after an unlock, passkey private keys included,
and its size, like a share package's, roughly shows how many logins there
are.

### A member

The same as steps 1, 3 and 4 of the `share` session (`share_hello`,
`share_package`, `share_done`), sent inside this session, with two
differences: a host never asks a question (a guest whose `member` is not a
current member, or whose identity or key differ, gets `share_removed` as
before), and the guest **stores** the sealed package instead of opening it.
The next Get opens it and rebuilds the quick store under its own approval,
as for a Mac account member. On `share_done` the host updates `lastSeen`
and `synced` as for a scanned share. The host keeps the connection open and
sends a new `share_package` whenever `sharedDigest` changes. A host in its
decoy never reaches this step (step 4 above), so a member of the real
vault sees no difference.

### What the user sees

- The owner's devices show the usual linked / "Synced <time>" state.
  Settings shows each device's last sync, as recorded in the vault.
- The owner's shared tab shows the member's status and "Last connected",
  as for a scan.
- A member shows "Updated <time>" under the shared logins' source, the
  same line whether or not anything changed.
- No sound, notification or prompt for an automatic sync, ever.

### Daily reminder: saves not synced yet

An owner device (one with a main vault and no membership) whose inbox is
not empty reminds its user once a day, as a local notification: "<n>
passwords saved on this <phone|Mac|computer> haven't synced yet. Open Vulti
near your other devices to sync them." (n = 1: "1 password saved ...
hasn't"). Nothing in it names the vault, a site or a login.

- It fires at 10:00 local time when the inbox holds a save more than 12
  hours old, and again each day while it does. It is cancelled as soon as
  the inbox is empty.
- The app asks for notification permission the first time a locked save
  is queued, not before. Declining changes nothing else.
- Settings: **Remind me about unsynced passwords**, on by default, on the
  device itself (not in the vault).
- A member's inbox does not remind; nor does the decoy, which has none.
- This is the only notification Vulti sends.

## Roles and transport

- **Host**: the device showing a QR. It listens on a TCP port and advertises
  it with Bonjour / DNS-SD as service type `_vulti._tcp` in the local
  domain, only while a QR is on screen or a link is open, and, as an
  automatic-sync host, while its vault is unlocked (see "Automatic sync").
- **Guest**: the device that scans the QR. It browses for `_vulti._tcp` and
  connects. If several hosts are visible it tries each: a host answers
  `error` for a session id it does not own.
- The devices are on the same Wi-Fi network, or reach each other over
  Tailscale (below).
- **Setup** is always hosted by the Mac, which is device id `1`. The two
  phones become ids `2` and `3` in the order they scan.
- **Unlock** can be hosted by any device and scanned by any other device:
  phones with their camera, the Mac with its built-in or attached camera.
- **Frame**: 4-byte big-endian length, then that many bytes of UTF-8 JSON
  (one object). Maximum 1 MiB. Binary values are standard padded base64
  strings. Unknown `t` values are ignored.
- A QR code contains `qrWithVault(SessionInitiator.qr(), name)`. The scanner
  calls `splitQr` to get the offer and the vault name. The session id and
  everything else in this document use the offer part only.
- **After a scan**, before connecting, the guest asks for biometrics / device
  passcode once ("Unlock <vault>?" or "Add vault <vault>?"), derives the
  slot for the name in the QR under that approval, and reads its vault from
  it, or failing that its decoy vault. For `unlock` a device with neither
  says "No vault on this phone"; for `pair` the device must have neither
  ("Already set up").

### Over Tailscale

Bonjour does not cross a tailnet, so devices that know each other learn
where to look instead. Nothing here is needed on one Wi-Fi, and an app
without it works as before.

- **Addresses.** A device's Tailscale addresses are those on a tunnel
  interface (`utun*`, `tun*`) in 100.64.0.0/10 or fd7a:115c:a1e0::/48, at
  most 4. Only addresses in those ranges are sent, kept or tried.
- **Sent during an unlock.** `unlock_request` (host) and the guest's
  `partial` carry `"addrs":["100.x.y.z", ...]` when the device has any.
  Each device keeps the other's in the vault's slot (`"addrs":{"<id>":[...]}`
  beside `names`), replaced by a newer non-empty list, kept when the peer
  sends none, and dropped with the device's name when Add device replaces
  it.
- **Fixed port.** An app's host listens on TCP **47823** when it is free
  (one host per app at a time), else on any port as before. Bonjour still
  advertises whichever it got.
- **Guest.** After a scan, the guest knows which of the vault's devices
  showed the code (the offer's identity key). It browses Bonjour as usual;
  if nothing answers within about 2 seconds, it also tries that device's
  known addresses on port 47823, after any Bonjour hosts. The session is
  the same pinned, encrypted one either way.
- Setup and Add device stay on the local network: a new device knows no
  addresses yet.

## Opening a session (every connection)

Plain frames:

| Dir | Frame |
|---|---|
| G→H | `{"t":"hello","sid":"<lowercase hex of OfferInfo.sessionId>","response":"<b64 SessionResponder.response()>"}` |
| H→G | `{"t":"finish","finish":"<b64 finishMessage>"}` or `{"t":"error","reason":"..."}` then close |

`allowedPeers` is `null` only for a `pair` session on devices that have no
roster yet. For `unlock` both sides pass the pinned identity keys of the
other two devices from their stored roster.

After `finish`, every frame in both directions is

```json
{"t":"s","c":"<b64 SecureSession.seal(utf8 of inner JSON)>"}
```

Inner messages are listed below. Each side sends strictly in order. An
`error` may be sent plain before the session is open and sealed after; a
receiver accepts both.

## Setup (`pair` sessions, Mac hosts)

There is nothing for the user to confirm: a new vault is assumed to be set
up in private. The Mac's user chose Add vault and a name (which must not be
a vault already on the Mac). The Mac shows QR 1; the first phone scans and opens a
session. Then:

1. G→H `{"t":"confirmed","name":"<device name>"}`, sent immediately.
2. H→G `{"t":"assigned","device_id":2,"setup_id":"<b64 16 random bytes>","names":{"1":"<Mac name>","2":"..."}}`.
   The connection stays open.
3. The Mac shows QR 2; the second phone repeats steps 1–2 and gets id `3`
   and the same `setup_id`.
4. H→both `{"t":"roster","devices":{"1":"<b64 x963>","2":"...","3":"..."},"names":{"1":"...","2":"...","3":"..."}}`.

`name` and `names` are optional (an older app sends none, and the receiver
uses "Mac" for id 1 and "phone" otherwise). They are only for the join
picture (APP-UI.md "Joining") and the vault's `names`: `names` holds the
devices that have joined so far, by id; a receiver keeps ids 1 to 3 only,
trims each name and drops empty ones, at most 64 characters. Each device
keeps the names the others actually sent in its vault state.

**Peer link (2↔3), relayed by the Mac.** Relay envelope, inside the Mac
session: phone → Mac `{"t":"relay","to":N,"m":{...}}`; Mac → phone
`{"t":"relay","from":N,"m":{...}}`. The Mac forwards `m` without
interpreting it.

5. Device 2 creates `SessionInitiator(.pair)` and relays
   `{"t":"peer_offer","qr":"VULTI1:..."}` to 3.
6. Device 3 creates `SessionResponder(qr, allowedPeers: [roster[2]])` and
   relays `{"t":"peer_response","response":"<b64>"}` to 2.
7. Device 2 calls `finish(response, allowedPeers: [roster[3]])` and relays
   `{"t":"peer_finish","finish":"<b64>"}`. Device 3 completes. From here,
   peer payloads are relayed as
   `{"t":"peer","c":"<b64 peerSession.seal(utf8 inner JSON)>"}`.

**Key generation.** Every device creates `SetupSession(deviceId, setup_id)`.

8. Each phone → Mac `{"t":"dealing","dealing":"<b64>"}`. When the Mac has
   both, H→both
   `{"t":"dealings","dealings":{"1":"<b64>","2":"...","3":"..."}}`.
   Pass dealings to `finalize` sorted by device id.
9. After receiving `dealings`, private shares
   `{"t":"share","from":A,"share":"<b64 shareFor(B)>"}`: Mac ↔ each phone
   inside the Mac session; 2 ↔ 3 as a `peer` payload. Each device computes
   its own `shareFor(self)` locally. Receivers accept shares in any order.
10. Each device calls `finalize` and keeps its `KeyShare`. Phone → Mac
    `{"t":"ready","vault_key":"<b64 vaultPublicKey()>"}`. The Mac checks
    both equal its own; otherwise it sends `error`.
11. The Mac calls `createVaultUnlocked(share)`, then `createDecoy(share)`
    on the unlocked result, and adds `decoyEntry` (no ids) to the new
    vault's log. H→both
    `{"t":"vault","vault":"<b64 Vault.toBytes()>","decoy":"<b64 decoy Vault.toBytes()>"}`.
12. H→both `{"t":"done"}`; every device saves its state (the vault into the
    slot for its name, the decoy vault with an empty log into the decoy
    slot) when it has sent or received `done`; connections close. The Mac goes straight to its
    vault list, unlocked. The phones show their locked home screen.

Any failure: send `{"t":"error","reason":"..."}`, close, and discard all
setup state on that device.

## Unlock and link (`unlock` session)

The host's user chose Unlock, typed the vault's name and passed biometrics /
device passcode (every host, the Mac too: finding the vault needs the device
key). The device unlocks the vault found for that name: the real one, or
the decoy for any other name (see "The decoy vault"). The guest scans, approves (see "After a scan") and opens a session
with the pinned peers of that vault. Then:

1. H→G `{"t":"unlock_request","challenge":"<b64 Vault.unlockChallenge()>","name":"<host device name>","addrs":[...]}`
   (`addrs` and the guest's in step 3 are optional; see "Over Tailscale").
2. The guest MUST check that `challenge` equals the `unlockChallenge()` of
   the vault it opened for the QR's name. It has already been approved by
   its user for this scan and does not ask again; it shows "Unlocking with
   <name>".
3. G→H `{"t":"partial","partial":"<b64 KeyShare.partialUnlock(challenge)>","name":"<guest device name>","addrs":[...]}`
   or `{"t":"denied"}` (then both close; a host must still accept it).
4. H→G `{"t":"partial","partial":"<b64 host's own partialUnlock(challenge)>"}`.
5. Each side calls `Vault.unlock(publicShares, [own partial, peer's partial])`.
   **Both devices are now unlocked.**
6. Initial sync, both directions at once: each sends
   `{"t":"summary","summary":"<b64 VaultLog.summary()>"}` and answers the
   other's with `{"t":"delta","delta":"<b64 VaultLog.deltaFor(summary)>"}`.
   On receiving a delta: `VaultLog.apply`, then `UnlockedVault.reconcile`,
   save the log, refresh the list, rebuild the quick store.

**The link stays open.** While it is open the two devices show each other
as linked and keep their lists identical:

- After any change to its own log (save, edit, delete, resolve, or a
  reconcile that changed the log), a device sends `{"t":"changed"}`. Only
  send it when `VaultLog.summary()` differs from the summary before the
  operation, so two devices cannot ping-pong.
- On receiving `changed`, send a fresh `summary`. The other side answers
  with a `delta`, which is applied and reconciled as in step 6 (which may
  in turn cause a `changed`).
- Every 20 s of silence each side sends `{"t":"ping"}`. A side that has
  received nothing for 50 s treats the link as lost.
- When a device locks (button, idle timeout, app closed or backgrounded on
  a phone), it sends `{"t":"bye"}` and closes. The other device stays
  unlocked until its own lock, and shows that it is no longer linked.

**Blobs over the link.** These are ordinary inner messages of the link.

- After a reconcile that leaves blobs missing, a device sends
  `{"t":"blob_want","ids":["<blob id>",...]}` with the missing ids it has
  not yet asked this link for (at most 64 ids per message; send several
  messages for more). It asks for each id at most once per link.
- The other side answers each id, in the order asked. For a blob it holds:
  the blob cut into pieces of at most 262144 bytes, each sent as
  `{"t":"blob","id":"<blob id>","seq":<0,1,2,...>,"last":<bool>,"data":"<b64 piece>"}`;
  an empty blob cannot exist, so there is always at least one piece. For a
  blob it does not hold, or an id that fails `isFileBlobId`:
  `{"t":"blob_none","id":"<blob id>"}`.
- The pieces of one blob are sent in `seq` order and the pieces of two
  blobs are never mixed, but other messages (`ping`, `changed`, `summary`,
  `delta`, `blob_want`, `bye`) may come between pieces. A device that is
  sending blobs MUST go on reading and answering: send one piece, then
  handle whatever has arrived, then the next piece. Sending counts as
  traffic for the 20 s ping rule.
- The receiver keeps a blob only if it asked for that id on this link, the
  pieces arrived with `seq` 0, 1, 2, ... without a gap, the total is at
  most `maxBlobSize()`, and `fileBlobId(all pieces) == id`. Anything else
  is dropped without ending the link: a `blob` for an id not asked for, a
  gap, an oversize or a wrong hash (and the rest of that blob's pieces).
  After storing a blob the device refreshes its list.
- Both devices may be asking and sending at the same time.
- When the link ends, partly received blobs are thrown away. They are
  asked for again on the next link.

The third device, which was not part of this unlock, receives the changes
the next time it takes part in an unlock, and the blobs it is missing from
whichever device it links with, if that device holds them.
