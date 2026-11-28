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
- **Decoys.** When the `slots` directory is first created the app writes
  between 5 and 11 `decoyVaultSlot()` files into it. Deleting a vault removes
  its file and writes one new decoy. The app can never tell a decoy from
  another vault, and must not try.
- **Names.** Always pass what the user typed through `normalizeVaultName`
  before showing it or putting it in a QR. The name offered when creating a
  vault is `defaultVaultName()` ("main"). The name field for an unlock starts
  empty.
- **Main vault.** At most one vault per device is the main vault: the one
  Get, Add, Fill and Save use while locked. For it the device also keeps,
  outside the slots: `Vault.toBytes()` (public), the quick store, and an
  inbox of locked saves. Each inbox item is the first 8 bytes of
  SHA-256(`Vault.toBytes()`) followed by `Vault.sealEntry(...)`. When a vault
  is unlocked, inbox items with its prefix are added to its log (before the
  first reconcile) and removed. The quick store is rebuilt only from the main
  vault. A vault is the main vault if its `Vault.toBytes()` equals the stored
  one. The first vault set up on a device becomes its main vault; the user
  can change that in Settings while unlocked. This marker shows that a vault
  exists, not its name and not how many others there are.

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

## Roles and transport

- **Host**: the device showing a QR. It listens on a TCP port and advertises
  it with Bonjour / DNS-SD as service type `_vulti._tcp` in the local
  domain, only while a QR is on screen or a link is open.
- **Guest**: the device that scans the QR. It browses for `_vulti._tcp` and
  connects. If several hosts are visible it tries each: a host answers
  `error` for a session id it does not own.
- All devices must be on the same Wi-Fi network.
- **Setup** is always hosted by the Mac, which is device id `1`. The two
  phones become ids `2` and `3` in the order they scan.
- **Unlock** can be hosted by any device and scanned by any phone. The Mac
  has no scanner, so it always hosts.
- **Frame**: 4-byte big-endian length, then that many bytes of UTF-8 JSON
  (one object). Maximum 1 MiB. Binary values are standard padded base64
  strings. Unknown `t` values are ignored.
- A QR code contains `qrWithVault(SessionInitiator.qr(), name)`. The scanner
  calls `splitQr` to get the offer and the vault name. The session id and
  everything else in this document use the offer part only.
- **After a scan**, before connecting, the guest asks for biometrics / device
  passcode once ("Unlock <vault>?" or "Add vault <vault>?"), derives the
  slot for the name in the QR under that approval, and reads its vault from
  it. For `unlock` there must be a vault ("No vault <name> on this phone"
  otherwise); for `pair` there must be none ("Already set up").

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

1. G→H `{"t":"confirmed"}`, sent immediately.
2. H→G `{"t":"assigned","device_id":2,"setup_id":"<b64 16 random bytes>"}`.
   The connection stays open.
3. The Mac shows QR 2; the second phone repeats steps 1–2 and gets id `3`
   and the same `setup_id`.
4. H→both `{"t":"roster","devices":{"1":"<b64 x963>","2":"...","3":"..."}}`.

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
11. The Mac calls `createVaultUnlocked(share)`; H→both
    `{"t":"vault","vault":"<b64 Vault.toBytes()>"}`.
12. H→both `{"t":"done"}`; every device saves its state (into the slot for
    the vault's name) when it has sent or received `done`; connections close. The Mac goes straight to its
    vault list, unlocked. The phones show their locked home screen.

Any failure: send `{"t":"error","reason":"..."}`, close, and discard all
setup state on that device.

## Unlock and link (`unlock` session)

The host's user chose Unlock, typed the vault's name and passed biometrics /
device passcode (every host, the Mac too: finding the vault needs the device
key). If the device has no vault with that name it offers "Add vault"
instead. The guest scans, approves (see "After a scan") and opens a session
with the pinned peers of that vault. Then:

1. H→G `{"t":"unlock_request","challenge":"<b64 Vault.unlockChallenge()>","name":"<host device name>"}`.
2. The guest MUST check that `challenge` equals the `unlockChallenge()` of
   the vault it opened for the QR's name. It has already been approved by
   its user for this scan and does not ask again; it shows "Unlocking with
   <name>".
3. G→H `{"t":"partial","partial":"<b64 KeyShare.partialUnlock(challenge)>","name":"<guest device name>"}`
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
