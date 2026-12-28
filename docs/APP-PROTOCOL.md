# Vulti app protocol v3

How the apps (Mac and iPhone in `apple/`, Android in `android/`, Windows
and Linux in `desktop/`) talk to each other. The cryptography is in
`vulti-core` (docs/SPEC.md); this document defines who connects to whom,
the order of messages and what each device stores, so that independently
written apps interoperate. The screens are in docs/APP-UI.md.

**Version.** The protocol is v3. Everything below is part of it. A device
ignores a message type (`t`) and a JSON field it does not know, so files
(`blob_*`), sharing (purpose `share`), automatic sync (purpose `sync`),
password history, photos and typed items work beside an app without them.
Two exceptions: a device
that does not know the emergency-key messages cannot take part in an export,
and a new device that does not know `"emergency"` in `roster` cannot be
added from an emergency key; and a device that does not know two-device
setup (`"devices":2`) fails at `roster` (see "Setup with two devices").

**Every unlocked edit of a login** is `withPasswordHistory(previous: <the
version shown>, edited: <the edit>, now)` before `sealEntry`, on every
platform, so the entry carries its earlier passwords (`passwordHistory`,
newest first, at most 10) and they sync with it (docs/SPEC.md 6.15). Never
write `passwordHistory` any other way. A delete marker carries none.

**Kinds of device.** Any device can take any role below: host or guest of
setup, of an unlock and of Add device. What differs by app is in
docs/APP-UI.md "Where each feature exists" (for example, passkeys are not
on Windows or Linux). A Windows or Linux computer running the desktop app takes the
Mac's place wherever this document names the Mac for something that is
not Apple-specific: "Mac accounts" are the other accounts on that
computer, and the shared folder is `C:\Users\Public\Vulti` on Windows and
`/var/lib/vulti/shared` on Linux, with the same layout and the same rule
that a file is trusted only by who owns it.

## Roles and transport

- **Host**: the device showing a QR. It listens on a TCP port and advertises
  it with Bonjour / DNS-SD as service type `_vulti._tcp` in the local
  domain, only while a QR is on screen or a link is open, and, as an
  automatic-sync host, while its vault is unlocked (see "Automatic sync").
- **Guest**: the device that scans the QR. It browses for `_vulti._tcp` and
  connects. If several hosts are visible it tries them all at once, each
  as it is found, and the first to answer `finish` is the session: a host
  answers `error` for a session id it does not own. It leaves out
  automatic-sync hosts (an instance name of 16 hex characters), which
  never own a QR's session.
- The devices are on the same Wi-Fi network, or reach each other over
  Tailscale, tailcat or, when enabled, iroh (below).
- **Setup** can be hosted by any device, which becomes device id `1`. The
  guests become ids `2` and `3` in the order they scan (two-device vault:
  only `2`).
- **Unlock** can be hosted by any device and scanned by any other device:
  phones with their camera, computers with a built-in or attached camera
  (or, on Windows and Linux without one, a picture or the clipboard).
- **Frame**: 4-byte big-endian length, then that many bytes of UTF-8 JSON
  (one object). Maximum 1 MiB. Binary values are standard padded base64
  strings. Unknown `t` values are ignored. Inside an open session a frame
  may instead be raw (see "Raw sealed frames").
- A QR code contains `qrWithVault(SessionInitiator.qr(), name)`, drawn
  under `https://vulti.org/c#` (`qrLink`) so a phone's Camera app opens
  Vulti with it (APP-UI.md "Scanning"). The scanner calls `splitQr` to get
  the offer and the vault name; `splitQr` and `readOffer` take the code
  with or without the link. The session id and
  everything else in this document use the offer part only.
- **After a scan**, before connecting, the guest asks for biometrics / device
  passcode once ("Unlock <vault>?" or "Add vault <vault>?"), derives the
  slot for the name in the QR under that approval, and reads its vault from
  it, or failing that its decoy vault. For `unlock` a device with neither
  says "No vault on this device"; for `pair` the device must have neither
  ("Already set up"). For `reshare` (the new device of Add device) it must
  have neither, or hold a vault whose roster has the code's host
  ("Adding a device", **Rejoin**); otherwise "Already set up".
- **With a vault open.** Apple: a `pair`, `unlock` or `reshare` code
  scanned while a vault is open is ignored, back to the list with no
  approval (the open copy would still hold the key share from before
  whatever the run changes). Android, Windows and Linux: a `reshare` code
  scanned then is refused with "Already set up".

### Over Tailscale

Bonjour does not cross a tailnet, so devices that know each other learn
where to look instead. Nothing here is needed on one Wi-Fi, and an app
without it still works on the local network.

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
  (one host per app at a time), else on any free port. Bonjour still
  advertises whichever it got. The fixed port is bound without port
  reuse, so copies in two accounts on one computer never share it: the
  second takes any port. A computer's device name is `user@computer`
  ("dev@mbp"), so the two copies show up apart.
- **Guest.** After a scan, the guest knows which of the vault's devices
  showed the code (the offer's identity key). It browses Bonjour as usual;
  if nothing answers within about 2 seconds (1.5 s on Apple, 2.5 s in the
  Kotlin engine), it also tries that device's
  known addresses on port 47823, after any Bonjour hosts. The session is
  the same pinned, encrypted one either way.
- Setup and Add device stay on the local network: a new device knows none
  of the others' addresses.

### Over tailcat (second choice)

tailcat (github.com/tailscale/tailcat, built by `scripts/build-tailcat.sh`
from a pinned release) gives two devices an encrypted connection from
anywhere: direct between them when their networks allow, through a relay
otherwise, with no account. A device tries the local network **first**
(it is faster) and tailcat **second**, for when the local network does not
connect them, for every connection in this document: setup (`pair`),
Add device (`reshare`), unlock, sharing (`share`), and automatic sync. tailcat only carries
the bytes. The frames, the pinned session and everything above it are
exactly as on a local connection, and nothing is trusted because it came
over tailcat. An app without the library (`libtailcat` does not load)
behaves as if no device had an address; everything else works as without
tailcat.

- **Identity.** A device makes one tailcat identity (`tc_key_generate`:
  private key and pre-shared key) the first time it needs one and keeps it
  with the app's own files on that device, never in a vault and never
  synced. Its **address** (`tc_info` of the started server, a string
  starting `tc`, about 250 characters) stays the same from run to run:
  the address names the relay region the server chose, so the device
  keeps that region (or the address) with the identity and starts with
  it again. Should that relay stop working, or have become slow from
  where the device now is (it takes over 200 ms to answer at a
  start: every session through a far relay is slow), the device chooses
  again and its address changes; the others learn the new one at their
  next session with it, by any path, and every QR carries the current
  one. **The device measures the relays itself**: it reads the relay map
  (tailcat's own default, `https://tailcat.dev/derpmap.json`, the relays
  it runs for this and not Tailscale's general relay map; or the one
  constant that replaces it), asks the first node of every region at
  the same time (`GET https://<HostName>/derp/probe`, three times on one
  connection, timing the later two: a round trip to the relay itself,
  where the time of a bare TCP connection says nothing on a network that
  answers connections itself), and starts its server with the region
  that answered soonest (`region` in `tc_server_new`). tailcat's own choice needs UDP, and on a network
  that blocks it settles on its first relay, however far away. An Apple
  device does this on its first start and when its kept relay is slow
  (and then only for a relay at least a third faster); the Kotlin engine,
  which keeps no relay, does it when its server starts and uses the
  answer again for an hour. With no map or no answer, tailcat chooses.
  An Apple device notes with its kept relay which map it came from, and
  does not use one kept from another map (or from before this) again. Treat the address as a secret: do not log
  it or show it. Other people get it only in a share QR the owner shows them. It is the same for the device's real
  vault and its decoy.
- **Listening.** While the app hosts anything (a QR on screen, a link
  open, or automatic sync's host), and for as long as it likes besides
  (the Apple apps keep the server up while they run, so a QR has the
  address at once; the Kotlin engine starts it when needed and stops it
  after 30 s with nothing open), its tailcat server listens inside the
  tunnel on TCP **47823** for QR sessions (the guest speaks first:
  `hello`) and on TCP **47824** for automatic sync (the host speaks first:
  `offer`). An accepted connection is handled exactly like one accepted on
  the local port of the same kind; a connection to a port whose kind is
  not being hosted is closed. The server uses tailcat's default relay map
  (one constant per engine, so a relay of our own can replace it) and no
  client allowlist: the Vulti session does the pinning.
- **In a QR.** Every QR that carries a vault name (`pair`, `reshare`,
  `unlock`, and the unlock sessions of Add device, rename and the
  emergency key) is `qrWithTailcat(offer, name, address)` when the host
  has an address, else `qrWithVault`. `splitQr` returns it as `tailcat`
  (empty when absent). So a device can be reached from anywhere by
  whoever scans its code, whether or not they have met before. A `share`
  QR carries the address too, so the other person's device can answer
  from another network: it is `qrWithTailcat(offer, "share", address)`,
  the fixed word `share` standing where a vault name would be (the
  vault's own name is never in a share QR), and the bare offer when the
  host has no address. A scanner tells it from the others by the offer's
  purpose. The person shared with so learns the owner's device address;
  the Vulti session still does all the pinning. A host that has no
  address yet when it is about to show a code waits a few seconds for
  its server to start (Apple 4 s, Kotlin 5 s) before showing one for the
  local network only. A device running a build from before this cannot
  read a QR with an address in it.
- **Learned in a session.** Every message that carries a device `name`
  also carries that device's address as `"tc":"<address>"` when it has
  one: `confirmed`, `unlock_request`, the guest's `partial`,
  `add_request` (whose name field is `host`). Every message that carries
  `names` carries `"tcs":{"<id>":"<address>",...}` the same way
  (`assigned` in setup, `roster`), with the addresses the sender knows,
  its own among them; Add device's `roster` never carries the lost
  device's. `rename_request` and the emergency-key requests carry none.
  An owner device's `sync_hello` carries its `"tc"` (a member's may; it
  is ignored), and the host answers an owner device's `sync_hello` with
  its own as a `"tc"` field on the first message it sends after it (the
  link's first `summary`, or `device_package` / `device_same`). A
  receiver takes a `tc` from any message of a session whose peer it has
  pinned, and ignores one that is not a string of 1 to 600 characters
  starting `tc`.
- **Gossip, newest first.** An address changes when a device's server
  starts on another relay region (it moved, or its region stopped
  answering), so automatic sync passes on every address it knows: the
  `sync_hello` of an owner device and the host's first message after it
  (to an owner device or a member) carry, beside `tc`, the vault's other
  devices' addresses as the sender keeps them (`tcs`, never the sender's
  or the receiver's own). Each address goes with when its device started
  using it, by that device's clock: `"tc_at":<unix seconds>` beside `tc`,
  and `"tcs_at":{"<id>":<unix seconds>}` beside `tcs`. A device stamps
  its own address when it first starts with it (an address kept from
  before stamps is stamped at the first start after). A receiver takes a
  device's own `tc` as it is (stamped with its `tc_at`, or now when it
  has none), and an address in `tcs` only when its stamp is later than
  the one it keeps for that device; one without a stamp (an older app)
  only fills a gap. So a stale copy never undoes a newer address, and
  every device and member ends up with each device's newest one, even
  for a device it has not reached since it moved. `tcs` in setup and Add
  device carry no stamps; what they bring replaces the known address, as
  before, unstamped.
- **Kept.** Each device keeps the others' addresses in the vault's slot
  as `"tcs":{"<id>":"<address>"}` beside `names` and `addrs`, with their
  stamps as `"tcs_at"`, and a copy of both beside the roster a locked
  device keeps for automatic sync (a member: in its membership). A newer
  address for a device replaces the old one; none sent keeps the old one;
  Add device drops the replaced device's with its name. The decoy vault's
  slot keeps the same ones (the Kotlin engine does not write them there
  during an Add device made inside the decoy). An address a locked device
  learns goes into the copy beside the roster, and from there into the
  slot at its next unlock.
- **Guest, after a scan.** The guest takes the host's address from the QR
  (`tailcat`); when the QR has none, for `unlock` it uses what it keeps
  for the device whose identity key is in the offer. It starts the local
  search (Bonjour, then Tailscale addresses, as above) and, with an
  address, a dial to port 47823 over tailcat **at the same time**: this
  holds for every QR (setup, Add device, unlock, rename, share and the
  rest). A host on the local network that could not be reached (no
  connection came up, so it never saw the `hello`) is tried again shortly
  after, while the search lasts; one that answered is not. Whichever connection first gets the host's `finish` is the
  session; the others are closed. So that the local network wins when
  both are there, the `hello` over tailcat is not sent before 1 second
  after the start, or before the local search has ended if that is
  sooner. This dial is given up after 25 seconds (other tailcat dials
  after 10): on a slow network it takes 5 to 10.
- **Automatic sync.** A device that would browse for automatic hosts also
  dials port 47824 at each address it keeps for its vault's other devices:
  1 second after the app comes to the foreground or an unlock, then
  every 60 seconds, and at once when it has a priority message to send
  ("Two queues"), each time only for a device it has no link or session
  with. It does this after, and as well as, browsing the local network, so
  a device on the same network is linked there; "the lower id
  connects at once, the higher after 3 s" holds over tailcat too. A device
  already linked to a peer does not open a second link to it by the other
  path: one link per pair of devices, the first to open. It is the guest
  that holds back; a host does not refuse a device that connects again
  (its earlier connection may be closing). A member dials its owner
  devices' addresses too ("A member, while locked", **Any network**).
- **What the relay sees.** Through a relay, its operator (Tailscale, for
  the default map) sees the two devices' tailcat keys and network
  addresses and how much they send, never a frame: tailcat encrypts end to
  end, and the Vulti session is inside that. The shared relays are
  rate-limited and come with no promise of service.

### Over iroh (on trial beside tailcat)

On trial in every app (`apple/Shared/Core/Iroh.swift`;
`android/vault/.../engine/Iroh.kt`, the engine the Android and desktop
apps share; `crates/vulti-net`, built by `scripts/build-vulti-net.sh`):
the same connections over iroh as well. Nothing above the transport
changes. A build without the library (the desktop app bundles it only when
it was built for that system) uses tailcat alone and is dialed at the
tailcat part of an address, as any app from before iroh.

- **Both at once.** A device listens on tailcat and on iroh, and a dial
  to a device that has both goes both ways at the same time: the first to
  connect is the connection, and the other is closed without a frame sent
  (it is given 4 seconds to connect first, only to be counted). The dial
  fails when both have. So either of the two being down, slow or blocked
  costs nothing. The device's own switch **Use iroh as well as tailcat**
  (on by default, read at launch) turns iroh off: tailcat alone, as before.
- **Address.** A device's iroh address is `vn`, its iroh public key in
  hex, a comma, and its relay's URL (about 100 characters). The device
  gives it out **inside its tailcat address**: that address is `tc` and
  the base64url of a CBOR map with text keys, and the iroh address is one
  more pair at the map's end, under the key `vn` (about 390 characters
  together). tailcat passes over a key it does not know, so an app without
  iroh, on any system, dials the address as it always did and nothing else
  changes for it: the one address travels wherever a tailcat address does
  (`tc`, `tcs`, their stamps, every QR) and is kept the same way. A device
  with iroh takes the two apart before dialing. The iroh part changes
  when the device settles on another relay; the whole address is stamped
  again then. Its iroh address comes up to 1.5 seconds after its tailcat
  one at a start; later than that the address gains it when it is there.
  An Apple device with only iroh up gives out the bare `vn` address,
  which only an Apple app with iroh keeps; the Android and desktop apps
  always have a tailcat address and give out the joined one or the tailcat one. This
  rests on tailcat's parser as pinned (`scripts/build-tailcat.sh`):
  `VultiHarness --iroh` and `android/engine-test/run.sh iroh` dial a
  joined address with tailcat itself, as an older app does.
- **Identity.** A device's iroh key is its own, made at first use and kept
  where its tailcat identity is, never in a vault and never synced: on
  Android and the desktop inside the same record (`iroh_key`), which an
  app without iroh reads as before.
- **Android and desktop.** The endpoint is up while the tailcat server is,
  or a dial or a dialed connection over iroh is open, and closes with it
  when idle. The remote agent uses it too, always on, its counts kept only
  while it runs. On Android iroh does not watch the network: the app tells it when the phone's
  network changes and when the app comes to the front. At its start the
  app hands the library its context, through which iroh reads the current
  network's name servers; without that it asks public ones.
- **Kinds.** QR sessions and automatic sync are two protocol names on one
  endpoint (`vulti/qr/1`, `vulti/sync/1`) where tailcat has two ports. The
  dialer opens one two-way stream and sends one byte (0x56) first; the
  frames follow as on any connection.
- **Relays and lookup.** iroh's default public relays, reached over HTTPS.
  No address lookup: nothing is published to or asked of iroh's name
  servers. The relay's operator sees what a tailcat relay's does; with
  both on, both operators do.
- **Counted.** Each device counts, for the dials that went both ways,
  which connected first and what became of the other (connected too, too
  slow, failed): numbers only, on that device, shown in Settings. A dial
  that got through neither way counts nothing: the other device is away
  (its app closed, or off the network), which says nothing of either.
- **Tests.** `VultiHarness --iroh`, and `VultiHarness --net-bench 8` for
  tailcat, iroh and both side by side; `android/engine-test/run.sh iroh`
  for the Android engine (on the JVM).

## Opening a session (every connection)

Plain frames:

| Dir | Frame |
|---|---|
| G→H | `{"t":"hello","sid":"<lowercase hex of OfferInfo.sessionId>","response":"<b64 SessionResponder.response()>","raw":1,"pack":1,"sketch":1}` |
| H→G | `{"t":"finish","finish":"<b64 finishMessage>","raw":1,"pack":1,"sketch":1}` or `{"t":"error","reason":"..."}` then close |

`"raw":1` says the sender reads raw sealed frames (below), `"pack":1` that
it reads packed summaries and deltas (below), `"sketch":1` that it reads
sketches (below). A device from before any of them does not send it and
ignores the other side's.

`allowedPeers` is `null` only where a side has no roster to pin yet: a
`pair` session, the new device's `reshare` session ("Adding a device"),
and a first `share` ("Sharing"). For `unlock` both sides pass the pinned
identity keys of the other devices from their stored roster.

After `finish`, every frame in both directions is

```json
{"t":"s","c":"<b64 SecureSession.seal(utf8 of inner JSON)>"}
```

Inner messages are listed below. Each side sends strictly in order. An
`error` may be sent plain before the session is open and sealed after; a
receiver accepts both.

**Raw sealed frames.** To a side that said `"raw":1`, the other sends each
sealed frame raw instead: no base64 and no JSON around the ciphertext, and
a message's bytes beside its JSON, not in it. A megabyte of file then
costs a megabyte on the wire (the JSON form costs 1.78, base64 twice
over), and neither end spends its time on base64 and JSON. Each direction
is decided on its own, by what its receiver said; a device that reads raw
frames reads the JSON form too, whatever it is sent, so a sealed `error`
may always go in the JSON form.

- **Frame**: the byte `0x01`, the length of the ciphertext in 3 bytes
  (big-endian, at most 1 MiB), then the ciphertext,
  `SecureSession.seal(plain)`. A JSON frame's length is at most 1 MiB, so
  its first byte is always `0x00`: the first byte tells the two apart. Any
  other first byte is an error and the connection is closed.
- **Plain**: the length of the inner JSON in 4 bytes (big-endian), the
  inner JSON (UTF-8, one object), then the **attachment**, which may be
  empty. With an attachment the inner JSON has `"_att":"<field>"`: the
  message is the inner JSON without `_att` and with that field set to the
  attachment's bytes. `<field>` MUST NOT be `t` or a field the JSON
  already has (the frame is then malformed). A message has at most one
  attachment; any other bytes in it are base64 as before.
- Everywhere below, a field written `"<b64 ...>"` is those bytes: base64
  in the JSON form, and in a raw frame either base64 or the attachment. A
  receiver takes both. The apps attach the fields that are big: `data` of
  `blob`, `delta` of `delta` and `records`, `summary` of `summary` and
  `log_summary`, and `package` of `device_package`.
- The session's keys, nonces and order are the same: one `seal` a frame,
  in the order sent, whichever form each frame has.

**Packed summaries and deltas.** `VaultLog.summary()` and a delta are JSON
in which every id, record and signature is hex: twice its size. To a side
that said `"pack":1` (and `"raw":1`: a packed one goes only as a raw
frame's attachment), the `summary` of `summary` and `log_summary` and the
`delta` of `delta` and `records` are sent packed: `packSummary(summary)`,
`packDelta(delta)`. A receiver passes what came through `unpackSync`, which
gives back the JSON (and leaves JSON as it is), so everything else in this
document is as before. The first byte tells them apart: JSON starts `{`.

- **Summary**: `0xb1`; the count of record ids (4 bytes, big-endian) and
  the ids, 32 bytes each, in order; then the same for the retired ids.
- **Delta**: `0xb2`, then three lists, each a count (4 bytes, big-endian)
  and its items. The records: a length (4 bytes) and the record. The
  retirements: the record's id and its batch's id, 32 bytes each. The
  batches: its id (32 bytes), the count of its ids and the ids, then its
  ECDSA and its ML-DSA signature, each a length (4 bytes) and the bytes.
- Nothing may follow the last list, and a count or length beyond what is
  there is malformed: the message fails like any that does not verify.
- Packing loses nothing: unpacked, the summary or delta is the one that
  was packed. One that cannot be packed so (an id that is not 32 bytes
  of lowercase hex, a retirement that names no batch) is sent as JSON.
- A delta's parts are still cut by their JSON size (`deltaPartsFor`), so
  each packed part is about half a part's limit.

**Sketches.** A summary lists every record id: packed, 32 bytes each, 140 KB
for a vault of 4,500 logins, and both sides send one at the start of every
connection, so a link that drops before they are through never syncs. To a
side that said `"sketch":1`, a link sends `{"t":"sketch","sketch":"<b64
VaultLog.sketch()>"}` wherever it would send its `summary` (step 6, and in
answer to `changed`): about 14 bits a record, 8 KB for that vault.

- **Answer**: `VaultLog.deltaPartsForSketch(sketch, maxBytes)` in place of
  `deltaPartsFor`, sent the same way (at least one part); the first part's
  message also has `"n"`, the count of records and retirements in all the
  parts (`deltaChanges`), which the receiver's progress counts down. Then
  `{"t":"fp","fp":"<b64 VaultLog.fingerprint()>"}`. The link keeps its own
  summary for the other side, as after answering a `summary`.
- **What is sent**: every record and retirement whose salted hash is not in
  the sketch, so the other device surely lacks it. One it lacks whose hash
  happens to be in the sketch (1 in 4,096) is missed this time.
- **Fingerprints**: `fingerprint()` is the whole log (its record and
  retired ids) in 32 bytes, the same on two devices exactly when they hold
  the same; `sketchFingerprint(sketch)` reads the one a sketch carries. A
  side keeps the other's from its last `sketch` or `fp`. With nothing
  waiting to be taken in, it sends `fp` when its own changed since it last
  told it; when the two still differ and nothing has moved for a second, it
  sends a fresh `sketch` (a new salt), at most once for each pair of
  fingerprints, so two devices never ping-pong. That finds what the last one
  hid.
- **Format**: `0xb3`, a random salt (16 bytes), the fingerprint (32), the
  count of items `n` (4, big-endian), then one hash for each record and
  each retirement: the first 8 bytes of SHA-256 of `vulti/sketch/v1`, the
  salt, `r` (a record) or `t` (a retirement) and the id as text, as a
  number scaled into `[0, n·4096)`; sorted, and Golomb-Rice coded: each gap
  from the one before (from 0 for the first; 0 where two share a hash) as
  its quotient by 4,096 in unary (that many 1 bits, then a 0) and its low
  12 bits, most significant first, then 0 bits to the end of the byte.
  Anything after, a hash out of order or out of range, or a count beyond
  what the bytes can hold is malformed: the link ends as on any message
  that does not verify.

## Setup (`pair` sessions, any device hosts)

Any device can host setup: a Mac, a Windows or Linux computer, an iPhone
or an Android phone. The host (H) is id 1 whatever it is; the guests (G)
are the other devices. There is nothing for the user to confirm: a new
vault is assumed to be set up in private. The host's user typed a name
that opens no vault on the host and chose **Two devices** (see "Setup with
two devices") or **Three devices**. The host shows QR 1; the first guest
scans and opens a session. Then:

1. G→H `{"t":"confirmed","name":"<device name>"}`, sent immediately.
2. H→G `{"t":"assigned","device_id":2,"setup_id":"<b64 16 random bytes>","names":{"1":"<host name>","2":"..."}}`.
   The connection stays open.
3. The host shows QR 2; the second guest repeats steps 1–2 and gets id `3`
   and the same `setup_id`.
4. H→both `{"t":"roster","devices":{"1":"<b64 x963>","2":"...","3":"..."},"names":{"1":"...","2":"...","3":"..."}}`.

`name` and `names` are optional (a receiver shows "Other device" for any id
it has no name for). They are only for the join picture (APP-UI.md
"Joining") and the vault's `names`: `names` holds the devices that have
joined so far, by id; a receiver keeps ids 1 to 3 only, trims each name
and drops empty ones, at most 64 characters. Each device keeps the names
the others actually sent in its vault state.

**Peer link (2↔3), relayed by the host.** Relay envelope, inside the
host's session with each guest: G→H `{"t":"relay","to":N,"m":{...}}`;
H→G `{"t":"relay","from":N,"m":{...}}`. The host forwards `m` without
interpreting it.

5. Device 2 creates `SessionInitiator(.pair)` and relays
   `{"t":"peer_offer","qr":"VULTI1:..."}` to 3.
6. Device 3 creates `SessionResponder(qr, allowedPeers: [roster[2]])` and
   relays `{"t":"peer_response","response":"<b64>"}` to 2.
7. Device 2 calls `finish(response, allowedPeers: [roster[3]])` and relays
   `{"t":"peer_finish","finish":"<b64>"}`. Device 3 completes. From here,
   peer payloads are relayed as
   `{"t":"peer","c":"<b64 peerSession.seal(utf8 inner JSON)>"}`.

**Key generation.** Each of the three devices creates
`SetupSession(deviceId, setup_id)`. The dealings distribute shares of the
P-384 threshold key `x` and a separate Ed25519 signing root. Device 1
also chooses the Shamir key `k` and distributes one `k_i` per member.
It generates the complete vault secret `m` at step 11 and keeps an
unlocked session. See [SPEC 6.3](SPEC.md) for the trust assumptions.

8. Each guest → host `{"t":"dealing","dealing":"<b64>"}`. When the host has
   both, H→both
   `{"t":"dealings","dealings":{"1":"<b64>","2":"...","3":"..."}}`.
   Pass dealings to `finalize` sorted by device id.
9. After receiving `dealings`, private shares
   `{"t":"share","from":A,"share":"<b64 shareFor(B)>"}`: host ↔ each guest
   inside the host's session; 2 ↔ 3 as a `peer` payload. Each device
   computes its own `shareFor(self)` locally. Receivers accept shares in
   any order.
10. Each device calls `finalize` and keeps its `KeyShare`. G→H
    `{"t":"ready","vault_key":"<b64 vaultPublicKey()>"}`. The host checks
    both equal its own; otherwise it sends `error`.
11. The host calls `createVaultUnlocked(share)`, then `createDecoy(share)`
    on the unlocked result, and adds `decoyEntry` (no ids) to the new
    vault's log. H→both
    `{"t":"vault","vault":"<b64 Vault.toBytes()>","decoy":"<b64 decoy Vault.toBytes()>"}`.
12. H→both `{"t":"done","partial":"<b64 host's partialUnlock(vault.unlockChallenge())>"}`;
    every device saves its state (the vault into the slot for its name, the
    decoy vault with an empty log into the decoy slot) when it has sent or
    received `done`; connections close. The host goes straight to its vault
    list, unlocked. Each guest calls `Vault.unlock(publicShares, [own
    partial, host's partial])` and goes to its vault list too, unlocked,
    with no link (as after an unlock whose link has ended). A `done` with no
    `partial` (an older host), or one that does not open the vault: the
    guest is left locked ("Vault created", then its locked home). `partial`
    in a two-device setup is malformed.

Any failure: send `{"t":"error","reason":"..."}`, close, and discard all
setup state on that device.

### Setup with two devices

SPEC 6.21. The host's user chose **Two devices** on the name
screen. Any two devices: two phones, a phone and a computer, two
computers. The members are 1 (the host), 2 (the other device) and 4 (the
emergency key, whose session the host runs in memory). Differences from the steps
above:

- Steps 1–2 once: H→G `assigned` also carries `"devices":2` (absent: 3).
  The guest then makes `SetupSession.twoDevices(2, setup_id)` (instead of
  `SetupSession(2, setup_id)`). There is no step 3 (no second guest).
- Step 4: `roster` has `devices` 1 and 2 only and `"members":[1,2,4]`. The
  guest checks that `members` is `[1,2,4]` when it was told `devices: 2`.
- Steps 5–7 (the peer link) are skipped.
- The host makes `SetupSession.twoDevices(1, setup_id)` and
  `SetupSession.twoDevices(4, setup_id)`.
- Step 8: `dealings` has keys 1, 2 and 4.
- Step 9: H→G `{"t":"share","from":1,...}` and `{"t":"share","from":4,...}`
  (the key's share for 2). G→H `{"t":"share","from":2,...}` (for 1) and
  `{"t":"share","from":2,"to":4,...}` (for the key). A `share` with no `to`
  is for the receiver, as before.
- Step 10: the host finalizes both its sessions (for 1 and for 4) and
  checks the guest's `vault_key` against both.
- Steps 11–12 as above: the vault, the decoy, `done`, every device saves.
  The host's `done` carries the key's share: `{"t":"done","key":"<base64
  KeyShare>"}`, so the guest can show the key too. The guest checks it is
  id 4 with its own vault key and combines it with its own share to
  unlock. Both devices temporarily hold two plaintext shares and save
  their vault with the "key not checked" flag. A
  `key` in a three-device setup is malformed; a two-device `done` without
  one (an older host) leaves the key screens to the host. Beside `key`,
  `"picture_key":"<b64 HiddenPicture.bytes()>"`: the picture key, should
  the user choose a picture. The host saves its own share as
  `share.withSealedKey(picture.seal(key share))`; the guest does the same
  with `HiddenPicture.fromBytes(picture_key)` before it saves. Both
  save this sealed copy of share 4 before the user chooses a format.
  The picture key itself stays in memory during setup. A picture made
  on either device works with either device. Without `picture_key` (an
  older host) the guest offers the QR form only. The connection then stays
  open through the key screens, for "The picture on every device" below;
  a picture made, or a check passed, on one device counts on the other.
  The host saves the flag "key not checked" (epoch 0) with its vault
  state, keeps the key's `KeyShare` in memory, and goes on to the key
  screens (APP-UI.md "Adding a vault") while unlocked. When the vault
  locks or the key screens end, the apps drop their references to the
  plaintext emergency share. The sealed copy remains on each device.
- **The check.** The user reads the saved key back (Choose image or a drop
  of the picture or of the QR's image; Scan for a printed QR; a QR also
  asks for its passphrase): `EmergencyKey.fromPicture` / `open(text,
  passphrase)`, then `shareFor(host's share)`. Success clears the flag.
  `StaleShare`: "That isn't this vault's key". Wrong passphrase: "Wrong
  passphrase". A picture with no key: "This picture doesn't open a vault".
- **In the decoy vault** (an export from the decoy of a two-device vault)
  the key shown holds a share of nothing, so `shareFor` cannot pass. The
  check passes instead for a key that reads back with the epoch of the key
  shown, and saves nothing; the screens are the same. The decoy keeps no
  flag, so it never shows the not-saved line.
- A device that does not know `devices` answers as for three
  devices and fails at `roster`; the host shows "Update Vulti on the other device"
  (or its failure line).
- **Rename** in a two-device vault asks for one scan, as export does.

### Setup on one device

SPEC 6.27. The user chose **1 device**. No session is
opened and nothing is sent. The device makes `SetupSession.oneDevice(1,
setup_id)`, `(4, setup_id)` and `(5, setup_id)` with a fresh `setup_id`,
passes each the three dealings and the shares addressed to it, finalizes
all three and checks they give the same vault key. Then as step 11 for the
host alone: the vault (roster: device 1 only, members 1, 4 and 5) and the
decoy (a one-device vault too), in memory (`SetupHost.prepareAlone`).
They are saved (`commit`) only once the code and the key are checked, with no flags;
before that nothing is on disk. Share 4 is always shown
as the QR (`sealEmergencyKey` under the passphrase), share 5 always as the
picture (`HiddenPicture`). The device and the QR code both keep a copy
of share 5 sealed under the picture key. The app releases the plaintext
shares 4 and 5 when the vault locks or the key screens end. The vault
state includes the time of the last backup saved and a "changed since
backup" flag (set by any save of the vault that changed its log); they
drive the backup line at the top of the list (APP-UI.md).

## Unlock and link (`unlock` session)

**What the partial carries.** `KeyShare.partialUnlock` serialises a
P-384 contribution for the selected vault's challenge, its proof and
the member's Shamir share `k_i`. It does not send the P-384 scalar
`s_i`. Each device combines P-384 contributions to get `x·R` and
reconstructs `k` to unwrap the vault secret `m`. Each full session can
read its entire local vault without a live link. Both endpoints must be
trusted with `m`. A proof is specific to the wrapper and its fixed
challenge, so it does not attest to a new user approval (SPEC 6.4).

The host's user chose Unlock, typed the vault's name and passed biometrics /
device passcode (every host, the Mac too: finding the vault needs the device
key). An unlocked device can host it too (a tap on its link status): it
shows the code for the vault it has open, sends the same `unlock_request`
and partial, and, already unlocked, keeps its session; the link is added to
it beside any other (and step 5 removes the guest from `pending` as at
any unlock). The device unlocks the vault found for that name: the real one, or
the decoy for any other name (see "The decoy vault"). The guest scans, approves (see "After a scan") and opens a session
with the pinned peers of that vault. Then:

1. H→G `{"t":"unlock_request","challenge":"<b64 Vault.unlockChallenge()>","epoch":<the epoch of the host's share>,"name":"<host device name>","addrs":[...]}`
   (`addrs` and the guest's in step 3 are optional; see "Over Tailscale".
   A host from before this sends no `epoch`, and a guest from before this
   ignores it).
2. The guest MUST check that `challenge` equals the `unlockChallenge()` of
   the vault it opened for the QR's name. It has already been approved by
   its user for this scan and does not ask again; it shows "Unlocking with
   <name>".
3. G→H `{"t":"partial","partial":"<b64 KeyShare.partialUnlock(challenge)>","name":"<guest device name>","addrs":[...]}`
   or `{"t":"denied"}` (then both close; a host must still accept it).
   The guest's partial is from its previous share ("Vaults on a device",
   **Previous share**) when it holds one and `epoch` equals that share's
   epoch; otherwise from its current share.
4. H→G `{"t":"partial","partial":"<b64 host's own partialUnlock(challenge)>"}`.
   When the guest's partial is from another epoch than the host's share
   and the host holds a previous share, the host's partial is from its
   previous share instead. When neither of its shares combines with the
   guest's partial, the host sends `{"t":"error","reason":"keys out of step"}`
   instead and closes: one of the two devices missed a key change (an
   export or Add device) the other took part in. Each side then shows
   "<the other device> and this device are out of step: one missed the
   last key change. Unlock with another of your devices, then bring the
   one left out back with Add device".
5. Each side calls `Vault.unlock(publicShares, [own partial, peer's partial])`,
   `publicShares` being those of the share its own partial came from.
   **Both devices are now unlocked.** A side whose two partials were both
   from current shares removes the other device from its previous share's
   `pending`, if it is there; an unlock that used a previous share on
   either side removes nothing.
6. Initial sync, both directions at once: each sends
   `{"t":"summary","summary":"<b64 VaultLog.summary()>"}` (a `sketch`
   to a side that reads them, "Sketches") and answers the other's with
   `{"t":"delta","delta":"<b64 part>"}` once for each part of
   `VaultLog.deltaPartsFor(summary, maxBytes: 65536)`: a big vault's
   delta does not fit one frame, and small parts land on a link that
   drops part way (a device from before used 524288). Each part is a
   delta of its own and there is always at least one. On receiving a
   delta: `VaultLog.apply` at once, so a link cut part way keeps every
   part that came; then, once no other message waits (or the link ends),
   `UnlockedVault.reconcile`, save the log, refresh the list, rebuild the
   quick store: once for a run of parts, not after each.

**The link stays open.** While it is open the two devices show each other
as linked and keep their lists identical:

- After any change to its own log (save, edit, delete, resolve, or a
  reconcile that changed the log), a device sends the other side what it
  lacks, as `delta` messages, at once: nothing is asked for and no
  summary is sent again (a summary lists every record id, 64 characters
  each: over 100 KB for a vault of a couple of thousand records, too
  much to repeat after each change on a slow link). To know what the
  other side lacks, a device keeps for the link a summary of what the
  other side has: its own `VaultLog.summary()` at the moment it answered
  the other side's `summary` (after that answer the other side has all
  of it), then its own summary at each later push, plus the ids of every
  record and retirement the other side sent it (so they are not sent
  back). The push is `deltaPartsFor(that summary)`; nothing is sent when
  its own summary equals the kept one, so two devices cannot ping-pong.
  A `delta` that was not asked for is applied like any other.
- Before the other side's first `summary` or `sketch` has come, a change is
  not announced: that message is on its way (step 6), and its answer has the
  change. 26.9 and earlier said `{"t":"changed"}` then, which asked for it a
  second time and sent a device far behind everything twice.
  On receiving `changed`, send a fresh `summary` (or `sketch`). The other side answers
  with a `delta`, which is applied and reconciled as in step 6 (which may
  in turn cause a push or a `changed`).
- Every 20 s of silence each side sends `{"t":"ping"}`. A side that has
  received nothing for 50 s treats the link as lost.
- **How a link goes.** The apps say "local" (the local network),
  "direct" (over tailcat or iroh, straight between the two devices) or
  "relay" (through a relay), and follow it as it changes. iroh tells
  both ends. tailcat tells only the end that dialed, which asks it 1, 4
  and 10 s after the dial and every 15 s after that (the same ask has
  tailcat look for a direct path); that end adds `"direct": true` or
  `false` to each `ping` it sends, on any session, and on a link sends
  one at once when the answer changes; the end that accepted takes its
  word. Until it has one it says "relay", which is
  how every tailcat connection starts. A `ping` without the field, or
  the field on any other connection, changes nothing. It is a word for
  the screen only: nothing is decided by it.
- **Why a device is not connected.** Each round of automatic sync's
  dials (every 60 s, for each device of the roster with no link or
  session) leaves, in memory only, what became of the try: no answer
  (both ways failed), refused (not an automatic-sync host of this
  device's, or the host refused the handshake), failed (it broke part
  way), ended (the session opened and is gone), or no address kept for
  that device. A session clears it. The Inbox shows it (APP-UI.md
  "Inbox"); nothing is sent or decided by it.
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

A device that was not part of this unlock receives the changes
the next time it takes part in an unlock, and the blobs it is missing from
whichever device it links with, if that device holds them.

## Ending unlocked

Every run that pairs this vault's devices ends with the vault open on each
of them, as setup does: Add device (and Add device with the emergency key),
Export emergency key and Renaming the vault. Each device that saves sends
its **partial** with the message that says it saved (`saved`, or `renamed`),
and the host sends its own in `done` (or `rename_done`):
`"partial":"<b64 share.partialUnlock(vault.unlockChallenge())>"`, from the
share and vault as saved in the slot after that device's save (a rename
saves no share; the decoy vault saves nothing, so its slot's share and
vault, the same look). Then:

- Each guest calls `Vault.unlock(publicShares, [own partial, host's
  partial])` on its saved vault and goes to its vault list, unlocked, with
  no link (as after an unlock whose link has ended).
- The host does the same with a guest's partial: the survivor's in Add
  device (else the new device's), else the first that opens it.
- After a rename every device opens the vault under the new name: the real
  vault from the new name's slot, the decoy vault from the decoy slot.
- A run that ends on the key screens (an export, or a one-device vault's
  Add device) shows them first; their Done goes to the vault list.
- No `partial` (an older device), or one that does not open the vault: that
  device is left locked, and shows what it showed before.

Unknown fields are ignored, so an older device on either end just stays
locked. In **Add device** the new device would open an empty vault, since
records come over a link: the host sends it the vault's records first, in
`log` messages before `vault` (step 8). **Make a new code and key** on a
one-device vault opens it again too, with the new code's share once it is
saved (the decoy vault: the key it was opened with).

With a **previous share** kept beside the new one ("Vaults on a device"):
the partial is always made from the slot's current share, the new one,
read after `reshared`, never from `prev`. The opening at a run's end is a
plain `Vault.unlock` with two such partials; it sends no `unlock_request`,
compares no `epoch`, and confirms nothing: `prev` and `pending` change
only by `saved` / `done` as each run says. A device that did not say
`saved` in an export gets no `done` and no partial, and stays locked. A
device that **rejoins** through Add device opens with what its slot held
(the host's `log` parts are not applied there; a link brings what it
lacks).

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
- **Previous share.** A key change (Add device, an export) does not
  always overwrite the old share at once. The blob may also carry
  `"prev":{"share":"<b64 KeyShare.toBytes() of the share before the key change>","pending":[<device id>,...]}`;
  `v` stays 1. `pending` lists the devices not yet known to hold their
  new share. Which devices start in it, and which message removes one, is
  said with each key change ("Adding a device", "Exporting"); an unlock
  with a pending device in which both partials are from current shares
  removes it too ("Unlock and link", step 5). When `pending` is empty,
  `prev` is dropped. Only one previous share is kept: the next key change
  replaces it. It is written in the vault's slot and in the decoy vault's
  slot alike. It is used only to answer an unlock with a device that is a
  key change behind or ahead ("Unlock and link", steps 3 and 4): never in
  a recovery with the emergency key and never to deal in a reshare. While
  it is kept, the old key shares still combine with it: the replaced
  emergency key, a replaced device's share (SPEC.md 6.8, 6.18). If a
  pending device never comes back, it is kept until the next key change.
- **Never an older share over a newer one.** An unlocked device holds a
  copy of its blob and writes it again with every change. A copy from
  before a key change (the vault was open during the run, or the run
  failed after this device had saved) would put the old share back. So
  when the slot holds a share of the same vault at a later epoch than
  the copy being saved, the save keeps what goes with the slot's share,
  as the key change wrote it: its `share`, `roster` and `prev`, its
  "key not checked" flags (`key_unchecked`, and `spare_unchecked` where
  the platform has it) and its `names`, `addrs` and `tcs`. Only the rest
  of the copy is written (the log, the backup mark). So a copy from
  before a key change never drops a "key not checked" flag that key
  change set, and never writes back the name or address of a device it
  replaced. The same set on every platform. Epochs only count up, so the
  older share is never wanted back.
- **Filler slots.** When the `slots` directory is first created the app writes
  between 5 and 11 `decoyVaultSlot()` files into it. Deleting a vault removes
  its file and writes one new filler. The app can never tell a filler from
  a vault, and must not try. (These are not the decoy vault, below.)
- **No vault.** A plain empty file `no-vault` beside `slots` says the device
  holds no vault: written when the main vault is deleted (or everything is,
  from the decoy vault) and, on an app that makes `slots` at its first start
  (Android, Windows and Linux), with them; removed whenever any vault is saved. No `slots`
  directory at all means the same. The locked home then offers only Scan
  and Add vault. A second, non-main vault on the device is then not offered
  Unlock until a vault is saved again.
- **Names.** Always pass what the user typed through `normalizeVaultName`
  before showing it or putting it in a QR. Name fields always start empty:
  nothing is offered or remembered, when creating a vault or unlocking.
- **Main vault.** At most one vault per device is the main vault: the one
  Get, Add, Fill and Save use while locked. For it the device also keeps,
  outside the slots: `Vault.toBytes()` (public), the quick store, an
  inbox of locked saves, and the activity box ("Activity"). Each inbox item is the first 8 bytes of
  SHA-256(`Vault.toBytes()`) followed by `Vault.sealEntry(...)`. When a vault
  is unlocked, inbox items with its prefix are added to its log (before the
  first reconcile) and removed. Beside an inbox item the device may keep an
  **unsynced note** for the locked home's list (APP-UI.md "Locked home"):
  `sealUnsyncedNote(<the quick device key's public half>, {site, username,
  kind, at})`, `kind` one of `add`, `edit`, `passkey`, `file` (a file
  dropped on the locked app: `site` its label, `username` its file name),
  never a password. A locked file save writes its blob to the blob store
  first, then the item; the blob reaches other devices over a link once
  the entry is in the vault, as for any file.
  It is named after its item (Apple: `inbox/<uuid>.note` beside
  `<uuid>.bin`; Android: `inbox/<id>.note`), is written right after it, and
  is removed wherever the item is: at import, when automatic sync hands
  the inbox over (`device_hello`, and a member's `share_hello`), when a
  member's saves are delivered by a scan, at wipe and leave. Each platform has one function that removes
  inbox items, and it removes their notes (Apple
  `SharedContainer.removeItems`, the engine's `DeviceStore.removeInbox`);
  one function counts the unsynced changes (`VaultStore.unsyncedCount`,
  `Vaults.unsyncedCount`): the items with the main vault's prefix plus, on
  a member, those with the shared vault's. The daily reminder uses the
  same test for the main vault's items (Apple
  `SharedContainer.unsyncedItems`, the engine's `Vaults.isUnsynced`), so
  the Inbox's number and the reminder never disagree about an owner device. On
  Windows and Linux the note is `inbox/<id>.note` too. A note without its item is
  ignored (and removed at the next import); an item without a note is
  counted and listed without a site. When the main vault changes, the notes
  of the one before are removed. A note leaves the device only sealed to
  another device of the vault (**peer notes**, "Two locked devices"). The quick store is rebuilt only from the main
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
  blob format as any vault (the same `share`, `prev` if any, `roster` and
  `names`; the decoy's `vault` and its own `log`).
- **Finding a vault for a name** (one approval, up to two key operations):
  derive the slot for the name; if it holds a vault, that is the real
  vault. If not, open the decoy slot; if it holds a vault, continue with
  that one exactly as if it had been found by name: same screens, same QR
  (carrying the name as typed), same messages. Only when both are empty
  does the device say it has no vault. The scanning device does the same
  with the name from the QR, so a wrong name opens the decoy on both.
- **State.** `VaultContents.decoy` of the real vault is its `DecoyState`:
  the decoy `Vault` bytes, `ids` (the entries chosen for it, "Show in
  decoy"), `retired` (Settings, "Use retired logins as decoy"; on unless the record
  says `false`) and `shown`,
  which `reconcile` fills: `ids`, then, with `retired`, every retired login
  (SPEC.md 6.28) that is not a file. Everything the decoy is made of reads
  `shown`; "Show in decoy" changes `ids` only. It is
  stored in the real vault's log by saving `decoyEntry(state)` like an
  edited entry (`updatedAt = max(now, old + 1)`), so it syncs with the real
  vault (`shown` is not stored). `reconcile` never returns it among `entries`.
- **Keeping the decoy up to date.** Whenever a real vault is unlocked, and
  after every change to its contents while unlocked:
  1. If `contents.decoy` is null, create the decoy
     (`createDecoy`) and save `decoyEntry` with no ids. (A vault from before
     this feature gets its decoy this way at its first unlock.)
  2. If the decoy slot is empty, or its `vault` differs from
     `contents.decoy.vault`, replace it: that vault, an empty log, the real
     vault's share, `prev` if any, roster and names.
  3. `openDecoy(...).mirror(decoyVault, decoyLog, wanted, now)` with
     `wanted` = the real entries whose ids are in `contents.decoy.shown`, each
     with `retiredAt` 0 (a retired login is in use in the decoy). If it
     returns true, save the decoy slot. An entry taken out and put back
     within a second or two (Remove, then Add to decoy; the setting off and
     on) comes back: `mirror` writes it again with a time past its own
     deletion marker.
  4. Its activity, and the activity box's decoy key (see "Activity").
  Files are never in the decoy (`mirror` skips them); items are, like
  logins. No password history: every decoy copy has an empty
  `passwordHistory`. A device that is not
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
- **The decoy's quick store.** Beside the main vault's quick store the
  device keeps `quick-decoy.bin`: a quick store rebuilt with it, at every
  rebuild while the real vault is unlocked (and whenever `contents.decoy.shown`
  changes), from only the entries whose ids are in `contents.decoy.shown`,
  each with `retiredAt` 0. Its sites are the vault's own, so the key memo
  answers them: no extra key operation, except one for each retired login
  it holds (the main store leaves those out, so the memo has none). Holding Get searches it (with the shared logins'
  store) instead of the main one, and records a `get` like any Get; it
  carries no Recent marks. Locked Adds and automatic sync never change
  it, so it follows the decoy as the last real unlock left it. Removed and
  levelled with the main quick store.
  Other edits made in the decoy are
  allowed and are overwritten by the next real unlock.
- **Deleting the vault** from the real vault removes the real slot and the
  decoy slot, and writes a filler slot for each. From the decoy vault the
  real slot cannot be found, so Delete vault there removes every slot (and
  writes new fillers), the main vault's files and the blob store: the device
  is left with no vault either way.

## Homes

SPEC.md 6.37. A device keeps everything it has for a vault in a **home**,
and has one or two homes. Every rule in "Vaults on a device" and "The
decoy vault" above holds inside one home; "the main vault" there reads
"the home's vault". Screens: APP-UI.md "Homes".

### Where a home is

- **A home's number never changes.** No home folder is ever renamed. A
  device with one home may have it at `homes/1` (its `homes/0` was
  deleted). `homes/<n>` is a home only if it has `slots` or `new` in the
  private root, or `home.json` or the public vault bytes in the shared
  root; a bare folder is not.
- **Folders.** `homes/0` and `homes/1` under each root the app has: its
  private directory, and on Apple the App Group container too (what the
  AutoFill extension, the share sheet and the Mac's AutoFill read).
  Everything that was at a root for the one vault is under `homes/<n>` at
  the same relative path: `slots/`, `no-vault`, `blobs/`, the public vault
  (`vault.bin`; `main.vault`), `quick.bin`, `quick-decoy.bin`,
  `quick-memo.bin`, `inbox/` and its lists, `activity.bin`, `uses.bin`,
  the roster copy (`roster.json`; `main.roster`) with the co-signers, the
  sync files beside it, the member's files (`member/`; `member.json`),
  the passkey list and the app links (Android), the reminder's switches.
- **Kept once, at the root:** the device's identity keys and quick device
  key (Keychain, Keystore, the desktop's key files), the Get limit, the
  device name, the network identity (`tailcat.json` and iroh's), the
  settings, the SSH agent's key list, the sockets (`browser.sock`,
  `agent.sock`, `ssh-agent.sock`, Safari's), `front` and each home's
  `home.json` (below). `codes-in.json` and `codes-out.json` (Apple) are
  per home; the `codes-out` notification stays one, and every home is
  read when it fires.
- **`homes/<n>/home.json`**, plain: `{"v":1,"colour":"<name>"}`, `colour`
  one of `gold`, `teal`, `blue`, `violet`, `magenta`, `red`, `green`,
  `grey`. Missing or unreadable: `gold` for home 0, `teal` for home 1. A
  name this version does not know is shown as gold (teal when the other
  home is gold) and kept as it is. Never sent to another device, never in
  a backup.
- **`front`** at the root, plain: `0` or `1`, the home in front. Missing,
  or naming a home that is not there: the home that is there (the lower
  number of two). Written when the user brings a
  home to the front and when a home is removed.
- **One store per home.** Each platform builds its store (Apple
  `VaultStore` with its `SharedContainer`; the engine's `Vaults` over a
  `DeviceStore`) for one home's folder, and its quick tier and locked
  inbox with it. Nothing reads another home's folder through a store.
  `levelLocked` levels the files of every home, in one pass, so file
  times do not say which home was used.
- **Moving in.** At start, before anything else reads storage: when
  `homes/` is missing at a root, the app makes `homes/0` and moves every
  per-home path above from the root into it, then writes `home.json`
  (gold). The move runs, at each start, until a pass ends with no failed
  move; then `homes/moved` (plain, empty) is written at that root and
  nothing at the root is moved or read again. Only the app moves in: an
  extension that finds per-home paths at its root and no `homes/moved`
  moves nothing, reads nothing and says "Open Vulti first". Once marked,
  a root `slots` that still holds a file (a name both had) can be set
  aside by the user (APP-UI.md "Homes"): renamed `slots.aside` (then
  `slots.aside.2` and on when the name is taken), kept, never read.
  Nothing that could be the only copy is deleted. When `homes/0` already
  has that name: a directory (`slots`, `blobs`, `inbox`, `member`) is
  merged, each child moved in where the home has no child of that name,
  one that both have left at the root, and the root's directory removed
  only once it is empty; a plain file is left at the root. A move that
  fails (a locked device, a protected file) leaves its path for the next
  start. While a root still has a `slots` directory with a file in it,
  the device does not count as having no vault: no fillers and no
  `no-vault` are written in `homes/0`, Add vault and Scan are not
  offered, and the app says "Vulti could not read its storage. Unlock
  this device and open Vulti again." The old paths are otherwise never
  read again.

### No main vault

`setMain`, `setMainIfNone`, `clearMain` and `isMain` go. A home's vault is
the vault in its real slot; its public bytes are written beside the slots
when the vault is saved there (setup, Add device, restore) and removed
with the home. An unlock never writes them for another vault, so an
unlock in one home never clears the other's quick store, notes or sync
files. Where the rules above say "if it is the main vault": always, for
a real vault; never, for the decoy, as before.
A real unlock in its own home, from that home's own slot, does repair
them: when the public bytes there are missing or are not the opened
vault's, they are written, and what was kept for the old bytes (quick
stores, notes, sync files) goes, as it always did. Never for a decoy, a
removed home, or a vault the other home holds.

**A mark names a home, not what is open in it.** Between a vault's own
devices and to its co-signers (`cosign_unlock` too) a mark is always the
home's real vault's, also while the decoy is open, so nothing that
carries one tells a decoy unlock from a real one. Two exceptions:
`sync_hello` names the vault being synced; and on a member's session
every mark sent is the one that member's `sync_hello` said and no other,
so a decoy's member is never told the real vault's mark.

### The home in front, and one open vault

- The app keeps one model of the locked home for the home in front and
  swaps it when the front changes: its Get field, its unsynced count, its
  Inbox, "Synced <time>".
- **Bringing a home to the front** while a vault is open locks it first
  (as Lock does), then writes `front`.
- **Unlock** runs in the home in front. An unlock that a scan chose for
  the other home (below) brings that home to the front first.
- **Outside the app is the active vault only** (system AutoFill on
  iPhone, Mac and Android; the browser extension through the app; the
  share sheet; a file dropped on the locked Mac app's Dock icon; the
  passkeys given to the system; the SSH agent):
  - a lookup reads the quick store of the home in front and no other; a
    save goes to the home in front, resolved once when the request
    arrives; the passkey list given to the system is the front home's,
    given again when the front changes; the SSH agent offers and signs
    with the front home's keys;
  - nothing there reads or writes the other home: its stores, Inbox and
    activity box are untouched by any request from outside the app;
  - the browser's rows (every login, card and item) carry `"mark":"<hex>"`,
    the mark of the vault that gave them, and nothing else about homes.
    Its requests about a row (`used`, `code-ask`, `edit`, `add-code`) send
    that `"mark"` back; when it is not the front home's mark the answer is
    `{"ok":false,"error":"gone"}` and nothing is done (the vault was
    switched, deleted or replaced since). The extension then drops what
    it held for that tab and asks again;
  - the browser's `status` answer gains, with two homes only,
    `"homes":[{"home":<n>,"colour":"<name>","mark":"<hex>","active":true},
    ...]`, the active one first;
  - `{"t":"front","mark":"<hex>"}` from the browser brings that vault to
    the front and answers with a fresh `status`. While a vault is open:
    `{"ok":false,"error":"open"}`. A mark no home has: `"error":"gone"`.
    While anything is in progress on the device (a user check, a setup,
    the colour choice, a sheet outside the app): `"error":"busy"`, and
    the popup says "Finish what is open in Vulti first". Checked in this
    order: gone; the vault already in front (ok, nothing changes); open;
    busy. The bridge's own key is `type`; either `type` or `t` is read.
- **Decoy Get** (holding Get) searches the decoy quick store of the home
  in front, with that home's shared logins.

### Finding the vault

- **Typed name** (Unlock): `find` / `locate` in the home in front.
- **Scanned unlock code:** `splitQr`, `readOffer`, then, after the one
  user check:
  1. `find` the name in the home in front, then in the other. A home
     whose real slot holds a vault is the one. When both do (two vaults may
     have one name), the one whose roster has the offer's identity, the one
     in front if both or neither has it.
  2. Otherwise both gave their decoy (or nothing). Take the homes whose
     roster copy has the offer's identity (`roster.id(of:)`, the P-256
     half): the one in front if it is among them, else the other.
  3. No home has it: as a device with one home does (the front home's
     decoy; "No vault on this device" when it has none).
  The join then checks the full pin and the vault's challenge as always.
- **Scanned Add device code** on a locked device: step 1 and 2 pick the
  home for a rejoin (the previous share, SPEC.md 6.8). A code whose host
  no home's roster has is refused "Already set up", unless the scan came
  from (+).
- **Emergency key and backup** (Opening with the emergency key, restore):
  in the home in front; from (+), in the new home.

### Adding the second home

1. (+) makes the number not in use (`homes/1`, or `homes/0`) with `slots/` and its fillers and a `home.json`
   whose colour is the first of the eight that the other home does not have, and
   marks it **new**: a plain file `new` in it, holding the fillers' file
   names, one a line (empty until the fillers are written).
2. The app asks for the home's colour first (APP-UI.md "Homes"), then
   runs, with that home's store, exactly what a device with no vault runs: Add vault (every form), Scan of a setup or Add device
   code, restore from a backup with a key. "Already set up" is said only
   if the code's vault is the other home's (its mark equals that home's).
3. When a vault is saved in the home, `new` is removed, the home comes to
   the front.
4. Cancel or a failure: the folder is removed. Nothing of it was sent
   anywhere but the run's own messages. A start that finds `homes/<n>/new`
   removes the folder only if the home holds no vault. It holds one (the
   app stopped between the save and step 3) when its public vault bytes
   are there and not empty, or its `slots` has a file that `new` does not
   list; with no list in `new`, when `slots` has a file and the public
   bytes' file exists. Such a home is kept, `new` removed and `front` left
   as it is. The list is gone with `new`, so it never marks the fillers
   of a home in use.

5. **Saved but not opened.** A join in a home (+) made writes
   `homes/<n>/unopened` (plain, empty) just before it saves the vault. The
   first unlock there removes it, the real vault's or the decoy's: a mark
   that outlived an unlock would say that the decoy was what opened. While it is there the locked home
   offers "Remove this vault", which deletes that home as Delete vault
   does; no other home offers it. When the join fails before its `saved`
   was sent, what it wrote goes again and the home is discarded.
6. A run that saved the vault but did not finish keeps the home and says
   "Vulti could not finish saving this vault here. Unlock it to finish.":
   the next real unlock there writes what is missing.
7. (+) is refused with "Finish what is open in Vulti first" while anything
   is in progress for the home in front, and with "Vulti could not clear
   the old vault. Restart Vulti and try again." while a deleted vault's
   files under the free number cannot be removed.

A share scan (becoming a member) never makes a home: the shared logins go
to the home in front, beside its vault, as they went beside the one vault.

### Deleting a home

Delete vault, from the vault or its decoy, removes the open vault's home
folder at every root, after that home's sync, rebuilds and other
workers have stopped. The other home stays where it is, under its number,
and `front` is written with that number. The removal is noted in
`homes/removing` in the private root until the folder is gone at every
root; a start finishes it. The note is plain: the number and a random id
(`<n> <hex id>`), and the id is also written in the folder as
`homes/<n>/removing`: a start removes only a folder that holds that id,
and the note is cleared whenever a home is made under that number, so a
vault made after a removal that could not finish is never taken for it.
(+) is refused, with a message, while what a deleted vault left under the
free number cannot be removed.

On Apple, a locked save that an older extension still running after an
update queued at the root after `homes/moved` is moved, at the app's
start, into `homes/0`'s inbox: it was sealed for the vault that moved in.
Once `homes/0` has been deleted (`homes/moved-gone`, plain, empty, at the
root) such saves stay at the root, never moved and never deleted.

On Apple, the extensions and the SSH agent, being other processes, hold
the front during their user check with a file `homes/holds/<uuid>` at the
App Group root; one older than 120 s, or dated ahead of now, counts for
nothing and is deleted. A check still up dates its file again every 30 s.
Deleting the vault of
`homes/0` also removes any per-home path still at each root and
`slots.aside`, and writes `homes/moved`.
If it was the only home, `homes/0` is made again, empty, with `no-vault`
and fresh fillers. "Delete everything" in the decoy's Delete vault is
this too: one home.

### Sessions and asks, by vault

Two devices can be in two vaults together, so nothing is keyed by device
alone.

- **Automatic sync.** One `AutoSync` for the device, with a list of
  homes. A host (locked or unlocked) pins the union of every home's
  roster and kept members. The guest's first message, `sync_hello`,
  carries `mark`; the host takes the home whose vault has that mark and
  whose roster (or members) has the peer, and answers `sync_none` if none
  does. `device_hello` follows on the same session and is of that home.
  A guest dials a peer once **for each home whose roster has it**, and
  "one session per pair" becomes one per pair and mark. Session and
  dialler keys are `(home, id)`, members `(home, 1000 + id)`; the
  engine's `Connections` likewise. A host keeps one session per device
  for a vault: when the same device opens a newer one for that vault, the
  older is closed. A guest that closes its session takes nothing more
  from it, a message already on its way included.
- **`mark` on first messages.** These gain `"mark":"<vault mark>"`, the
  mark of the vault they are about: `scan_ask`, `scan_ask_end`,
  `code_piece` and its answers, `code_ask_fwd`, `code_ask_done`,
  `login_ask` and its answers (`login_grant`, `login_declined`,
  `login_ask_done`, an own device's `login_end`), `ssh_ask` (the mark of
  the vault its key is in; `ssh_signed`, `ssh_declined` and `ssh_done`
  repeat it), `cosign_unlock`, `cosign_code`. A receiver takes the home
  with that mark, and drops a `login_ask` or `ssh_ask` whose mark is not
  the vault of its session or of the key it names. Without `mark` (an
  older build): the vault of the session it came on; with none, the home
  whose roster has the sender, else the home that knows it as a member,
  the lower number first within each. An
  older build ignores the field.
- **What the app is told** carries the home: `onScanAsk`, the 2FA ask,
  a member's ask, a bot's login ask each name their home, and the sheet
  is drawn in its colour. A camera ask for the home that is not in front
  locks an open vault, brings that home to the front and opens the
  camera, as it locks an open vault today.
- **The mark on an inbox item** is unchanged; an item whose mark is not
  its home's vault is left alone, as before.
- **The daily reminder** counts each home's unsynced saves and sends one
  notification with the sum. Its switch is one, for the device.
- **Co-signers** are kept per home (in that home's roster copy). A watch
  or phone that co-signs for both vaults holds two co-signer slots, as it
  would for any two vaults.

## Renaming the vault

The name is how each device finds the vault, so every device of the vault
changes it together, in one sitting, like setup. Any device hosts, with
the vault unlocked there (Settings, the vault name's Edit); the
other devices scan, one after the other: two in a three-device vault, one
in a two-device vault. Below, "phone" means such a guest, whatever it is.
Each connection is an ordinary `unlock` session: the QR carries the name the
host unlocked with, the guest asks for its approval once after the scan and
finds its vault for that name (see "After a scan"), and peers are pinned.

Per guest, after the session opens:

1. H→G `{"t":"rename_request","challenge":"<b64 Vault.unlockChallenge()>","name":"<new name, normalised>","host":"<host device name>"}`.
   This comes where `unlock_request` would; a guest accepts either as the
   first message.
2. The guest MUST check that `challenge` equals the `unlockChallenge()` of
   the vault it found, derives the slot for the new name (under the scan's
   approval), shows "Renaming vault" with the new name, and answers
   G→H `{"t":"rename_ready"}`. The connection stays open. A second guest
   must be a different device from the first.

When every guest is ready:

3. H→each `{"t":"rename_commit"}`. Each guest writes its vault into the new
   name's slot (keeping the old slot until step 4) and answers
   `{"t":"renamed","partial":"<b64>"}`.
4. The host writes its own vault into the new slot, then H→each
   `{"t":"rename_done","partial":"<b64>"}`. Every device, on sending or
   receiving it, removes the old slot (no filler: the new slot took its
   place, so the number of slots is unchanged). Connections close. Every
   device opens the vault under its new name ("Ending unlocked"); one left
   locked shows "Renamed" and the new name once.

Rules:

- Nothing is written before `rename_commit`. Cancel, an `error` or a lost
  connection before it leaves every device as it was.
- A guest that wrote the new slot but never gets `rename_done` keeps both
  slots, so both names open the vault there; it must not delete either.
- A new name whose slot is the vault's current slot changes nothing on that
  device; the messages are the same.
- **A one-device vault** (SPEC.md 6.27) has no other device: no QR and no
  messages; the host writes the new slot, removes the old one and locks
  (`RenameHost.alone`).
- A new name that another vault on the host already has is refused before
  anything is written ("Not renamed"; Apple `RenameHost.checkFree`).
- **In the decoy vault** the same screens and messages run and no device
  writes or removes anything (every name already opens the decoy). The
  guests are in their decoy too, because they found it for the QR's name.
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
the three; a computer scans with its camera. The host locks its vault as
the run starts, as for an export (its share and roster are about to
change), and finds it again under its name.

The survivor's connection is an ordinary `unlock` session, as for a rename:

1. H→S `{"t":"add_request","challenge":"<b64 Vault.unlockChallenge()>","host":"<host device name>"}`
   where `unlock_request` would come. S checks the challenge as for an
   unlock, takes `h` from the host's pinned identity, shows "Adding a
   device" and answers S→H `{"t":"add_ready"}`. The host takes `s` from the
   survivor's pinned identity.

The new device's connection is a session of purpose **reshare**, unpinned,
like setup; its QR carries the vault name, and the new device must have no
vault (as for setup) or hold this vault already (**Rejoin**, below, where
the new device pins the session):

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
8. H→N `{"t":"log","delta":"<b64>","of":<how many parts>}`, zero or more: the vault's records,
   `VaultLog.deltaPartsFor(VaultLog().summary(), max)` of the host's saved
   log, each part under half a frame (`delta` goes raw and packed to a
   device that reads that, "Raw sealed frames"; `of` is for the new
   device's step, and an older host sends none). Then H→N
   `{"t":"vault","vault":...,"decoy":...}` as in setup. N applies each part
   to an empty log (`apply(vault, part)`, which needs no unlock; a part that
   does not apply is left out, and the next link brings it), saves its new
   vault with that log (and its decoy vault), and answers
   `{"t":"saved","partial":"<b64>"}`.
9. The host saves its new share and roster, in the vault's slot and in the
   decoy vault's slot (which keeps a copy of both), keeping the old share
   as `prev` with `pending` `[s]` ("Vaults on a device", **Previous
   share**). Then H→S `{"t":"add_commit"}`; S saves the same way,
   overwriting its old share (no `prev`), and answers
   `{"t":"saved","partial":"<b64>"}`, at which the host drops its `prev`.
   The new device keeps no `prev` either. Without the survivor's `saved`,
   see "A survivor that does not confirm" below.
10. H→S,N `{"t":"done","partial":"<b64>"}`. Connections close. All three
    open the vault ("Ending unlocked"; the host locked before the run), the
    new device with its passwords from step 8. A device left locked shows
    that the device was added; a new device left so gets the entries at its
    first unlock.

Rules:

- The order of saving keeps the vault usable: until the host saves, nothing
  that works has changed (a new device that saved without a `done` holds a
  share nobody else can unlock with; it is added again, as a rejoin, with
  nothing deleted). After the host has saved, the host and the new device
  unlock together even if the survivor never got `add_commit`. The
  survivor then still holds its old share and unlocks with the host by
  the host's previous share ("Unlock and link", step 4), but not with the
  new device; it rejoins the same way.
- **A survivor that does not confirm.** After `add_commit` the host has
  saved, so the run is no longer undone. On every platform the host
  waits 15 s for the survivor's `saved` (Android, Windows and Linux:
  `savedTimeoutMs`; Apple: `KeyChangeWait.saved`). Cancel is ignored,
  and an `error`, a connection that closed and one that is open but
  silent all count the same. Without the `saved` the host still sends
  the new device its `done` (with the host's `partial`, so the new
  device opens the vault; the host itself stays locked), keeps its
  `prev`, ends the survivor's connection with an `error`, and ends with
  "<device> did not confirm the key change. Bring it back with Add
  device" (the survivor's name, or "Other device"). The survivor is then
  as in the rule above. The host's wait
  for the new device's `saved` (step 8, before it saves) has no time
  limit on any platform.
- **A guest's wait for `done`.** A survivor or new device that has sent
  `saved` has saved, and Cancel no longer ends its run. An `error` or a
  lost connection instead of `done` ends it as a failed run, and so do
  30 s without `done` (twice the host's wait), with "No answer", on
  every platform. Nothing saved is undone, and the device is left locked
  (no `done`, so no partial). A host whose guests stopped waiting still
  ends its own run as usual: its `done` is sent as far as it goes.
- **Rejoin.** The new device may already hold this vault: a device that
  missed a key change comes back with Add device, and nothing is deleted
  there. A device that holds anything under the QR's name (its vault, or
  its decoy vault, whose slot keeps a copy of the roster) pins the
  session to the identity keys of its stored roster other than its own.
  A code whose host is not one of them is refused before any connection,
  with "Already set up", the same for the vault and the decoy; so a
  device that missed a roster change must be hosted by a device it still
  knows. With a host in the roster it runs the same messages and decides
  at step 7, after `reshareFinalize` and before `ready`. It goes on only
  if all of this holds: the name found its real vault and not the decoy;
  the new share has that vault's public key; its epoch is greater than
  that of the share the device holds; `l` is the device's own id, with
  its own identity key there in `roster`; the host is at the id the
  stored roster has for it; the host's vault is no one-device vault and
  the host is not adding with the emergency key (`roster` without
  `"emergency":true`). Otherwise it fails there with "Already set up" (an
  `error` to the host) and saves nothing. Every refusal is made at that
  step and in those words, so the decoy vault and a different vault of
  that name send the same messages and cannot be told apart. (Apple
  still fails at step 3, as a new device does, when `roster` does not
  have its key at `l`.) At step 8 the `vault` must be the one it holds,
  or it fails the same way; it keeps its slot (its records and log) and
  replaces only the share and the roster, in the vault's slot and the
  decoy vault's slot, with no `prev`, and writes the decoy vault's slot
  again from `decoy` if it no longer has one. Its identity key is
  unchanged, so it comes back under its own device id: `l` is the id it
  had, and the `roster` changes no key.
- While the host keeps its previous share (until the survivor's `saved`,
  or an unlock with the survivor at the new epoch; with no end if the
  survivor never comes back, until the next key change), the lost
  device's share and the emergency key this run revokes still combine
  with it.
- **In the decoy vault** the host runs steps 1-7 the same, then fails with
  "Could not add the device", and nothing is saved on any device. A survivor
  in its decoy vault never saves.
- Ids are not tied to a kind of device: the setup host is id 1, whatever
  it is, and a replacement takes the lost device's id.
- The lost device keeps its quick store and device key; they cannot be
  revoked from here (SPEC 10.3).
- Add device reshares to ids 1, 2 and 3 only, so it also revokes the
  emergency key (below). Export a new one afterwards.
- In a two-device vault (SPEC 6.21) both devices host and survive, and the
  new device takes id 3 (`l = 6 - h - s`), which the roster did not have:
  `roster` adds it. The vault then has three devices; its key is revoked.

## Refreshing a device's key

A device that keeps its P-256 identity key but whose ML-DSA-65 key changed
(its seed was lost and made again, as on 2026-12-20) is refused by every
pinned handshake. An ordinary unlock pins it again. There are no new
messages.

- The device whose key changed unlocks as ever and shows its code. A device
  of the vault scans it. The code carries only the host's P-256 key, so the
  app connects without pins and checks the host after the handshake. The
  host's whole pin as kept unlocks as ever. A whole pin with the roster's
  P-256 key for that device and another ML-DSA key means the host's key
  changed. The guest then asks "<name> will refresh its key", Continue or
  Cancel (`denied`). A changed host is taken at an `unlock_request` only,
  never for a rename, Add device or the emergency key. Anything else is an
  unknown device.
- The host's offer pins nobody either, and it checks the guest the same way
  after the handshake. A guest whose key changed is taken without a
  question: it opens nothing without its share.
- The unlock runs as ever, and each side checks the other's partial against
  the vault. Once the vault has opened, each side writes the other's new pin
  and, where it differs only in its ML-DSA key, its own. It saves them in the
  slot and in the decoy slot's copy, and records `device_refreshed` for
  another device. The decoy vault writes nothing.
- A third device still holds the old pin: it refreshes at its own next
  unlock with that device, in either role.
- A device with a new P-256 key is not refreshed: that is Add device.

## The emergency key

A fourth key share, id `4`, kept offline either as a QR code under a
passphrase the user picks, or as a picture with no passphrase (SPEC 6.18,
"The picture"). With it, any one device of the vault opens the vault and
can then add new devices; on its own it opens nothing. Windows and Linux
take part in an export as a guest only: they do not host one or open a
vault with the key.

### Exporting (all your devices)

The devices of the vault are the roster's ids that are in
`KeyShare.members()`, without 4. Three-device vault: `[1,2,3]`, two guests.
Two-device vault (SPEC 6.21): its two ids, one guest. Below, "both guests"
and `[1,2,3]` mean every guest and the devices' ids (`participants`); the
members dealt to are `emergencyMembers(participants)`.

- `emergency_deal` also carries `"participants":[...]` (absent: `[1,2,3]`);
  a guest uses it for `ReshareSession` and `emergencyFinalize`, and sends
  shares for every other participant and for 4.
- In a two-device vault the host's screens end with the check of "Setup
  with two devices", and the host saves the "key not checked" flag at the
  new epoch with its share until the check passes.

The host (any device, unlocked, id `h`; Settings, Export emergency key)
asks which form: **Picture** (no passphrase) or **QR code**, for which it
asks for the passphrase twice. `sealEmergencyKey` refuses one shorter than
`minPassphraseLength()` (8) or equal to the vault's name (after
`normalizeVaultName`); the app checks the same before it starts. Then the
other devices scan, one after the other, as for a rename. Each
connection is an ordinary `unlock` session (QR with the vault name; the
guest asks for its approval once after the scan and finds its vault for
that name; peers pinned).

Per guest, after the session opens:

1. H→G `{"t":"emergency_request","challenge":"<b64 Vault.unlockChallenge()>","host":"<host device name>"}`
   where `unlock_request` would come (a guest accepts it there, like
   `rename_request` and `add_request`). The guest MUST check the challenge
   as for an unlock, shows "Making an emergency key" and answers
   G→H `{"t":"emergency_ready"}`. The host takes the guest's id from its
   pinned identity; the second guest must be a different device from the
   first.

When both guests are ready (ids `a` and `b`; all three deal, participants
`[1,2,3]`):

2. H→both `{"t":"emergency_deal","public_shares":"<b64 host's KeyShare.publicShares()>"}`.
   Each guest checks that it equals its own `publicShares()`, creates
   `ReshareSession(share, [1,2,3])` and answers
   G→H `{"t":"dealing","dealing":"<b64>","shares":{"<id>":"<b64 shareFor(id)>",...}}`
   with the shares for the other two devices and for `4` (not its own).
3. The host makes its own `ReshareSession(share, [1,2,3])`. H→each guest
   `{"t":"dealings","dealings":{"1":"<b64>","2":"...","3":"..."},"shares":{"<from>":"<b64>",...}}`,
   `shares` being the two shares for that guest from the other two
   dealers. Each guest calls `emergencyFinalize(me, public_shares,
   [1,2,3], dealings in id order, shares with its own shareFor(me))` and
   answers G→H `{"t":"ready","vault_key":"<b64 vaultPublicKey()>"}`. The
   host checks both against its vault key, and computes its own new share
   and the emergency share with `emergencyFinalize(h, ...)` and
   `emergencyFinalize(4, ...)`.
4. H→both `{"t":"emergency_commit"}`, or for a picture
   `{"t":"emergency_commit","sealed_key":"<b64>"}`: the host made a
   `HiddenPicture()` and `sealed_key` is `picture.seal(emergency share)`
   (docs/SPEC.md 6.18, "The hidden picture key"). Each guest, for a
   picture, takes `share.withSealedKey(sealed_key)`; it saves its new share
   in its vault's slot and its decoy vault's slot (roster unchanged),
   keeping its old share as `prev` with every other device in `pending`
   ("Vaults on a device", **Previous share**), and answers
   `{"t":"saved","partial":"<b64>"}`. The host saves its own new share the
   same way (with the sealed key for a picture) as soon as it has sent
   `emergency_commit`, without waiting, with both guests in `pending`.
   Each `saved` removes that guest from the host's `pending`; after both
   the host's `prev` is dropped. If `emergency_commit` could be sent to
   no guest, the run ends as cancelled with nothing saved. A guest whose
   `saved` does not come (an `error`, a lost connection, or 15 s without
   it: `savedTimeoutMs`, on Apple `KeyChangeWait.saved`, counted once for
   all guests, with Cancel ignored) has not confirmed, on every
   platform. That no longer ends the run: the guest stays in the host's
   `pending`, and the host ends its connection with
   `{"t":"error","reason":"not confirmed"}`.
5. H→each guest that said `saved`: `{"t":"done","key":{"qr":"<the QR text>"},"partial":"<b64>"}`, or
   for a picture `{"t":"done","picture_key":"<b64 HiddenPicture.bytes()>","partial":"<b64>"}`,
   with `"all":false` added when a guest did not confirm (absent: every
   device saved). A guest that gets `done` without `"all":false` drops its
   `prev`. One that gets `"all":false` shows the key as ever and keeps its
   `prev` and `pending` as they are (the message does not say who did not
   confirm); one that never gets `done` keeps them too: every platform
   stops waiting after 30 s (twice the host's wait, Cancel ignored),
   with "No answer", and the device is left locked. A guest from before
   `all` drops its `prev` on any `done`.
   The host returns the key whoever confirmed. When a guest did not, its
   key screen shows one line more, on the host only: "<device> did not
   confirm the new code. Bring it back with Add device" (QR) or "<device>
   did not confirm the new key. Bring it back with Add device" (picture);
   <device> is the guest's name as the host knows it, or "Other device".
   When neither guest confirmed, the line names both, in id order, and
   says "them": "<a> and <b> did not confirm the new code. Bring them
   back with Add device" (picture: "the new key"), on every platform.
   For a QR, connections close. The host (which locked as the run began,
   its share changing) and every guest that said `saved` open the vault
   ("Ending unlocked"): the host with the partial of a guest that saved,
   each such guest with the host's. A guest that did not confirm gets no
   `done`, so no partial, and stays locked. The host
   shows `sealEmergencyKey(emergency share, passphrase, vault name)` as a
   QR, or for a picture the picture choice ("The picture" below). Each
   guest shows the QR text as it came, or for a picture the same picture
   choice with `HiddenPicture.fromBytes(picture_key)`; for a picture the
   connections stay open ("The picture on every device" below). Done on
   the key screens goes to the vault list. A `done` with neither (an older
   host), or one that does not read, ends in "Emergency key made", locked:
   the guest has saved already. In the decoy vault
   the host hands over its decoy QR in the same form, and for a picture
   sends 65 random bytes (first byte 1) as `sealed_key` and its decoy
   picture key as `picture_key`, so every device's screens and messages
   match.

The host holds the emergency share and its own new share, and sees the
guests' new shares on the way through: it holds two shares of the new set
in any case, since it shows the key.

Rules:

- Nothing is written before `emergency_commit`. Cancel, an `error` or a
  lost connection before it leaves every device as it was; the old
  emergency key, if any, still works.
- The host saves at the commit, not after the `saved`: it and every guest
  that got `emergency_commit` hold shares of the new set, whatever is lost
  after that. A guest that never got the commit still holds its old
  share: it unlocks with each of the others by their previous share
  ("Unlock and link", steps 3 and 4; `"all":false` made the other guest
  keep its own), and rejoins with Add device ("Adding a device",
  **Rejoin**), nothing deleted.
- Every export moves the shares to the next epoch with a new polynomial,
  so the previous emergency key stops working with every device that no
  longer keeps its previous share. So does Add device. Nothing else
  changes: `P`, the entry key, the roster and every record stay.
- While a device keeps its previous share, the previous emergency key
  still combines with it, and for a picture the previous share still
  carries the old sealed key. The host keeps it until every guest's
  `saved` (or an unlock with that guest at the new epoch), a guest until
  a `done` without `"all":false` (or such an unlock with every other
  device). If a pending device
  never comes back, it is kept until the next key change replaces it.
- **In the decoy vault** the same screens and messages run (the guests are
  in their decoy too, having found it for the QR's name). Guests do not
  save but still answer `saved`; the host saves nothing, computes no
  emergency share, and shows `decoyEmergencyKey(epoch + 1, passphrase,
  name)`: the same kind of text under the same passphrase, holding a share
  of nothing; or for a picture `HiddenPicture.decoy()`, a key that seals
  nothing; its check passes when the key read back `isKeyOf` it. The real
  vault's emergency key, if there is one, is untouched.
- Nothing on any screen says whether a vault has an emergency key.

### The picture on every device

After a `done` with `picture_key` (an export with a picture, or a
two-device setup), every device that took part holds the same picture key
in memory and offers the picture choice; the user makes the picture on
whichever device they like. The host's connections stay open, star-shaped:
a guest talks only to the host, and the host passes each guest's message
on to every other guest.

- `{"t":"picture_made","by":"<device name>"}`: sent once by a device when
  a picture is first made there (`hide` returned). The host sends its own
  to every guest; a guest sends its own to the host, which passes it on
  unchanged. A device that gets it while it has made no picture and is
  hiding none leaves the picture choice (or, in setup, the form choice)
  for "Picture key made on <by>" / "Receiving the picture" and waits for
  `picture` below; it keeps its picture key only to check what arrives.
  One that made a picture already, or is hiding one, keeps its own and
  ignores `picture`: two pictures of one key both open the vault.
- `{"t":"picture","by":"<device name>","n":<1,2,...>,"seq":<0,1,2,...>,"last":<bool>,"data":"<b64 piece>"}`:
  the finished picture, sent by the device that made it right after its
  `picture_made`, and again each time it makes another (**Choose another
  picture**: `n` + 1). It goes as a JPEG at quality 0.9 (a fifth of the
  PNG or less, so far quicker over relayed links; the key survives it, as
  it survives any such copy, and the receiver checks it does); a receiver
  saves it as it came, a JPEG (`Picture.jpg` / `picture.jpg`), and the
  maker its lossless PNG. An older sender's PNG is saved as a PNG. The file is cut into pieces of at most 262144
  bytes, sent in `seq` order with `last` on the final one; the pieces of
  one `n` are never mixed with another's. The host passes each piece on
  to every other guest as it comes, as for `picture_made`. Other messages
  may come between pieces; a device keeps reading while it sends. A
  receiver drops a picture whose pieces skip or repeat a `seq`, or that
  grows past 16 MiB, and keeps only the highest `n` it has whole. A whole
  picture is decoded as for reading ("The picture"), and shown only if
  `EmergencyKey.fromPicture` reads it and the key `isKeyOf` this device's
  picture key: then the device shows it as its own key screen (the
  picture, its warning, **Save image**, **Save to Files**, Print where
  the platform has it, and **Done** or **Check key**), with "Made on
  <by>" and no **Choose another picture**, and drops its picture key; a
  later `n` replaces it. A picture that does not check, or none by the
  time the connection closes, leaves "Picture key made on <by>" with no
  picture.
- `{"t":"key_checked","by":"<device name>"}`: sent, the same way, when a
  check of a picture key passes on a device (a two-device vault's check:
  the setup's on either device, an export's on the device that made the
  picture). Each device that keeps the "key not checked" flag clears it
  and, if its key screens are still up, shows the check's tick ("Checked
  on <by>").
- `{"t":"picture_got","by":"<device name>","n":<n>}`: sent by a device
  once picture `n` came whole and checked (when it shows it). A guest sends
  it to the host; the host does not pass it on.
- `{"t":"picture_everywhere","by":"<host name>","n":<n>}`: the host's, to
  every guest, once every device has picture `n`: the host has it (made
  it here, as its latest, or shows it, with no later `n` from the maker
  begun), and every guest still connected has either sent `picture_got`
  with that `n` or later, or made a picture of its own (`picture_made`).
  The host counts again whenever one of these changes, a guest's
  connection closing included, and sends it once per `n`, rising.
- **Done waits for every device.** Leaving the key screens closes the
  connections a picture may still be going over, so a picture key screen
  shows no **Done** or **Check key**, but "Waiting for every device to get
  this picture", until the device has `picture_everywhere` with the `n` it
  shows (the host: until its own count says so), or its connections are
  closed (nothing more can come). "Picture key made on <by>" / "Receiving
  the picture" has no **Done** or **Check key** either while the picture
  may still come.
- After `picture_made`, a device whose key screens end with a check (both
  devices of a two-device setup; a two-device export's host, and its
  guest if the guest made the picture) goes on to the check as usual: the
  check reads the key back from the saved picture, so it needs no picture
  key in memory.
- **Live only.** A received picture is the key too: it is held in memory
  only, written to a file only by **Save to Files** or the share sheet
  (whose temporary file Android deletes as for the maker's), and dropped
  with the key screens, like the picture key.
- A device drops its picture key when its key screens end
  (Done, the check's tick, Cancel, locking, the app closing) or its
  connection closes. The host closes every connection when its own key
  screens end; a guest closes its connection when its own end. A guest
  whose connection closes while it shows the picture choice, with no
  picture made, shows "No picture was made here" / "Make it on <host
  name>, or export the emergency key again" (setup: "Make it on your
  other device") with Done. Nothing is saved or sent after a connection
  closes; a `key_checked` that could not be sent leaves the other
  device's "not saved" line until its own check or **Saved on my other
  device**.
- A device that does not know these messages closes its connection after
  `done`, so they are not sent to it (a send that fails is ignored).
- **In the decoy vault** the same messages run, `picture` included (a
  picture of the decoy key); the decoy picture key is
  `HiddenPicture.decoy()` and its check passes by `isKeyOf`, as above.

### The picture

- The picture is the user's: **Upload a picture** (Photos or Files; a
  drop on the Mac) decoded as for reading below, or one of the gallery's
  `emergencyGalleryCount()` pictures, `emergencyGalleryPicture(index, w,
  h)` (thumbnails small; the chosen one at 2048 x 1536). The app calls
  `HiddenPicture.hide(rgba, width, height)` off the main thread (seconds):
  it returns the picture with the key hidden in it, 2048 on its long side
  (`MarkedPicture`), or `Other` when no strength survives a print ("This
  picture can't hold the key. Try another, or pick one below"). **Choose
  another picture** hides the same key in another. The app turns it into a PNG with the platform's encoder
  and keeps only the image and colour chunks (`IHDR`, `PLTE`, `IDAT`,
  `IEND`, `sRGB`, `iCCP`, `gAMA`, `cHRM`): ImageIO on Apple adds an
  `eXIf` chunk on its own, which is dropped. No text, time, location or
  software tag; the file name offered is a plain `Picture.png` /
  `picture.png`.
- Save image hands the PNG to the share sheet (Save Image, Save to Files,
  Print, ...). Apple shares it from memory; Android writes it to the app's
  cache for the share sheet and deletes it when the screen goes, as for
  the QR.
- Reading: the app decodes any image file (PNG, JPEG, HEIC, a screenshot)
  with the platform's decoder, upright, to sRGB, drawn over white, at most
  4096 pixels on the long side, and passes the RGBA to
  `EmergencyKey.fromPicture(rgba, width, height)`. In memory; no copy of
  the picked file is kept. Where a QR code's saved image is also accepted,
  the app looks for the QR first (quick) and searches for the picture key
  only in an image with none: the search takes about a second, far longer
  in a debug core.

### Recovering (one device and the key)

On the locked home, **Scan** reads the key: text for which
`isEmergencyKey` is true. **Choose image** (Apple: Photos or Files;
Android: the system photo picker) reads a picture:
`EmergencyKey.fromPicture`, before anything else; an image that holds no
key, or is not an image, is "This picture doesn't open a vault" and
nothing more happens. For a QR the device asks for the passphrase and the
vault name on one screen, for a picture only the vault name, then:

1. `EmergencyKey.open(text, passphrase)`; a failure is "Wrong passphrase"
   (before any approval: no device key is used). A picture was already
   read; there is no passphrase.
2. One approval; find the vault for the name (the real vault, or the decoy
   for any other name, see "The decoy vault"). A device with neither says
   "No vault on this device".
3. `key.shareFor(stored.share)`; `StaleShare` is "This key no longer opens
   the vault" (it was replaced, or is another vault's). The same answer for
   any name. A previous share ("Vaults on a device") is never tried.
4. Unlock with the two shares on this device alone:
   `Vault.unlock(publicShares, [share.partialUnlock(challenge),
   emergency.partialUnlock(challenge)])`. The device is unlocked with no
   link, keeps the emergency share in memory until it locks, and runs as
   after any unlock (inbox, reconcile, quick store, decoy upkeep). Its
   list's footer says "Opened with your key" with **Add device**.

### A one-device vault

SPEC 6.27. Its normal unlock is the recovery above, steps 1
to 4, with the same footer ("Opened with your key", **Add device**) at
every unlock: `shareFor` returns
id 4 or 5, whichever matches. Unlock on the locked home (name first, then
the approval, then the scanner) runs the same steps. The key's share stays
in memory until lock.

- **Make a new code and key**: on this device alone, `ReshareSession(share, [1, k])`
  and `ReshareSession(key, [1, k])` deal to `[1, 4, 5]`
  (`newKeysFinalize` for each, checked against the vault key), in memory;
  show a new code and key and check each as at setup; only then save share 1
  (`reshared`), which makes the old code and key stale, and open the vault
  again with share 1 and the new code's share (the vault locked when this
  began); no previous share is kept. Leaving before that saves nothing. The
  decoy vault shows keys at its epoch + 1, saves nothing, and opens again
  with the key it was opened with.
- **Add device**: "Add device with the emergency key" below, with
  participants `[1, k]`; the new device takes 2. When `k` is 5 (opened with
  the picture key) the `roster` carries `"key_id":5`, and the new device
  uses it as the other participant (absent: 4). The `roster` also carries
  `"one_device":true` (then `h` is 1, `l` is 2 and `devices` has those two
  only), and the new set is `[1, 2, 4]`: H and N call
  `addDeviceFinalize` instead of `reshareFinalize`, and H also calls it
  for 4, in memory, checked against the vault key. H saves with the "key
  not checked" flag (`reshared(keyUnchecked)`), as N does, and its `done`
  carries `"key":"<base64 KeyShare>"`. N checks it is id 4 at its new
  share's epoch with the same vault key and keeps it in memory (one that
  does not read is not shown; the vault is saved already). Both then show
  the key screens, as at the end of "Setup with two devices".
- **Restore on a new device**: a backup of version 2 and its code and key, in
  either order: `restoreUnlock(head, keyA, keyB)` returns `RestoredPair`
  (`key` 4, `spare` 5, `vault`, `unlocked`) or fails ("these keys weren't
  made together", "another vault, or it was changed", "a version of Vulti
  this one can't read", "not a Vulti backup"). Then `unlocked.openBackup(vault, head)` and its
  log into an empty log, as in "Backup and export"; a local reshare from
  `[4, 5]` to `[1, 4, 5]` (`ReshareSession` for each key,
  `newKeysFinalize` for 1, 4 and 5); the decoy the log names (or a new
  one), all in memory. The key screens show and check the new keys; only
  then is the vault saved as id 1, with this device's roster. It opens,
  and the backup's blobs are restored into it.

### Add device with the emergency key

Unlocked this way, Add device needs no other device: the emergency key is
the second participant (`s = 4`), in the host's memory. Step 1 of "Adding
a device" is skipped: the host shows the reshare QR at once. The new
device takes `l`, the lower of the two ids that are not `h`. Then, from
step 2:

- The `roster` message carries `"emergency":true`; `devices` is the old
  roster with `l` now the new device's key (the third id keeps its lost
  device's key until it is replaced in turn).
- No peer link (step 4 is skipped).
- Step 5: H→N `{"t":"dealings","dealings":{"<h>":...,"4":...}}`, from
  `ReshareSession(share, [h, 4])` and `ReshareSession(emergency, [h, 4])`.
- Step 6: H→N `{"t":"share","from":h,...}` and `{"t":"share","from":4,...}`.
- Step 7: N calls `reshareFinalize(l, public_shares, [h, 4], dealings,
  shares)`. Steps 8 to 10 are as usual (there is no survivor to commit,
  and the host keeps no previous share): the host opens the vault with the
  new device's partial, the new device with the host's.

The new set is ids 1, 2 and 3 (a one-device vault: 1, 2 and a new key,
above), so the emergency key is spent and the third id's old share is dead. Add the third device with the normal Add
device (the host and the new device), then export a new emergency key. In
the decoy vault the run ends with "Could not add the device", as always.

## Files

A file in the vault is an entry with `file` set (a `FileRef`) plus a
**blob**: the file encrypted under its own key, named by its **blob id**
(`fileBlobId`, the hex SHA-256 of the blob). The entry is in the vault log
like any other and syncs with it. The blob is not in the log.

- **Blob store.** One `blobs` directory per device, outside the slots; each
  blob is a file named by its blob id. The directory is shared by all vaults
  on the device and a blob does not say which vault it belongs to. Phones
  keep it in the app's own container, not the shared one. Before using a
  blob id from another device as a file name, check `isFileBlobId`. The
  blobs of files someone shared with this device are not kept here but in
  `member/blobs/` ("Sharing", "Files for a member").
- **Adding a file** (unlocked only). `sealFile(bytes)`; write the blob to
  the blob store; only then save the entry: `host`, `username` and
  `password` empty, `quick = false`, `file = FileRef(label, name, mime,
  size, blob: blobId, key)`. Refuse a file over `maxFileSize()` (16 MiB)
  before reading it into memory where the platform gives its size.
- **Editing** changes `file.label` and `notes` only. The blob, name, size
  and key never change.
- **Photos** are files. Before `sealFile`, every photo (camera, photo
  library, Continuity Camera) is re-encoded as a JPEG without metadata:
  turned upright, at most 4096 px on its longest side, quality 0.85, then
  every APP1 to APP15 segment (EXIF, GPS, XMP, IPTC, MPF) and comment
  removed, keeping APP0 and an ICC profile (SPEC.md 6.10). Saved as
  `name` "Photo <yyyy-MM-dd HHmmss>.jpg" (later ones of one pick
  "…-2.jpg", "…-3.jpg"), `mime` "image/jpeg". Photos are read and
  re-encoded in memory; nothing is written outside the blob store.
- **Deleting** saves the entry again with `deleted = true` and `file` left
  in place.
- **After every reconcile** (`VaultContents`): delete from the blob store
  every id in `goneBlobs`; the ids in `blobs` that are not in the blob
  store are *missing* and are asked for over the link (below). An entry
  whose blob is missing is shown as not on this device yet.
- **Opening**: `openFile(entry.file, blob)`. It fails unless the blob is
  exactly the one the entry names. A member opens a file shared with it the
  same way, with `FoundLogin.fileRef` in place of `entry.file`.
- **Delete vault** also deletes the blobs in that vault's last `blobs`
  list.

## Items

A payment card, an ID, a Wi-Fi network, a secure note or an SSH key is an
entry with `item` set to an `Item(kind, title, fields)`. Nothing else about
the entry changes: it is sealed, synced, reconciled, edited and deleted like
a login, and needs no new message.

- **Kinds and fields** come from `itemKinds()`: every platform builds its
  forms, details, filter and secrets from it, so they agree. `kind` is one
  of:

  | kind | name | fields (key: label; **secret**) |
  |---|---|---|
  | `card` | Card | `issuer` (bank or issuer), `network` (a choice: Visa, Mastercard, Amex, Discover, UnionPay, JCB, Diners Club), `cardholder`, **`number`**, `expiry` (MM/YY), **`cvv`**, **`pin`** |
  | `identity` | ID | `document` (Passport, driver's licence...), `name`, `birth`, `number`, `issuer` (issuer or country), `issued`, `expires` (dates YYYY-MM-DD, `ItemField.date`: a date picker) |
  | `wifi` | Wi-Fi | `ssid` (network name), **`password`** (none: an open network) |
  | `note` | Secure note | none: the text is the entry's `notes` |
  | `ssh` | SSH key | **`private_key`** (several lines), `public_key` (several lines), **`passphrase`** |

  `title` is a note's title; the forms ask no other kind for one and save
  it empty, so an older item's title goes at its next save. A row shows
  `itemTitle(item)`: the title, else a name from the item's own fields (a
  card "ANZ Visa •• 4242", the network read from the number when none is
  picked; an ID "AJ Passport AUS"; an SSH key its public key's comment or
  "ed25519 key"; else the first non-secret field with a value), else the
  kind's name. Every kind also has the entry's `notes`.
- **Writing one** (unlocked only): `host`, `username` and `password` empty,
  `quick = false`, no `file`, no `totp`; `createdAt = updatedAt = now`. Leave
  out empty fields.
- **Editing** replaces the kind's own fields, the title and the notes. Keep
  every field whose key the kind does not list, and keep an item of a kind
  this version does not know unchanged (such an item can be shown by title
  and notes, and deleted, but not edited).
- **Photos** (cards and IDs): the item field `photos` lists the entry
  ids of photo file entries taken when it was scanned, comma separated,
  oldest first (`itemPhotos` / `itemWithPhotos`). It is not one of the
  kind's fields: no form shows it, search does not read it, and an older
  app keeps it as any unknown field. The photos are ordinary file entries
  (folder "Scans"), saved before the item that names them. Deleting the
  item deletes them too; an id whose entry is gone is skipped. The decoy
  copy of an item never carries it.
- **Deleting**: the usual deletion marker, with `item = null`.
- **Secrets** (the fields marked secret) are masked until revealed, copied
  as secrets (cleared from the clipboard after 60 s where the platform
  allows) and never searched. Search uses `itemSearchText(item)`: the
  title, the kind's name and the non-secret fields.
- **Wi-Fi**: `wifiQr(item)` gives the join code
  `WIFI:T:WPA;S:<ssid>;P:<password>;;` with `\ ; , : "` escaped, or
  `WIFI:T:nopass;S:<ssid>;;` for one with no password (an open network).
  No network type is kept: a password means WPA (WPA2 and WPA3 join from
  it). An older item's `security` field is kept as any unknown field and
  not read.
- **Not while locked.** Items never go into the quick store
  (`QuickStore.rebuild` skips them), are never offered by Get, Fill or a
  locked Add, and a locked device's proposal that carries an `item` is
  dropped at reconcile.
- **Not shared**, but for a secure note marked one by one: `sharedLogins`
  returns no other item, whatever `all` and `ids` say (see "Sharing").
- **The decoy.** An item can be in the decoy like a login: its id goes into
  `DecoyState.ids` and `mirror` copies it, item included.

## Backup and export

Unlocked only, on the vault that is open (`docs/SPEC.md` 6.17). The decoy
vault backs up and exports what it holds, through the same calls, and its
files look the same as a real vault's.

- **Backup file** (`.vultibackup`): `"VULTIBAK"` | version (u32 BE) |
  head length (u32 BE) | head | the blobs, one after another, in the
  header's order. The head of version 2 (SPEC 6.17, 6.27), which every
  vault writes, is a public length (u32 BE), the public part `{p3,
  wrapped_m}` and the sealed header. Readers take version 2 only; any
  other is refused as "a version of Vulti this one can't read". `backupPreambleLength()` is 16; `backupHeaderLength(preamble)` checks
  the magic and version and returns the head length; the preamble and head
  together are what `openBackup` and `restoreUnlock` take.
- **Writing**: `unlocked.backupHeader(vault, share, log, blobs, withFiles,
  now)` (`share` is the device's: it gives the public part's `p`)
  with `blobs` the `BackupBlob(id, size)` of each blob in `VaultContents.blobs`
  that the blob store holds (none when files are left out); write its result,
  then each blob's bytes in that order. A blob that is missing is left out
  and counted. Write straight to the place the user picked (save panel,
  share sheet, Android "save as"); never to a temporary file.
- **Restoring**: read the preamble and header; `unlocked.openBackup(vault,
  head)` returns `OpenedBackup(createdAt, withFiles, blobs, log)` or fails
  ("another vault, or it was changed" / "not a Vulti backup" / "newer
  version"). Then, as for a sync from another device:
  `log.apply(vault, opened.log.deltaFor(log.summary()))`, reconcile, and
  save. Newest-authenticated-wins and deletion markers mean a backup never
  undoes a newer edit or brings back a deleted entry. Then read the blobs in
  order; keep one only if `fileBlobId(bytes)` equals its id and the
  reconciled `blobs` list names it and the store lacks it. A cut-short file
  keeps what was restored and says the files are damaged.
- A backup made before devices were replaced opens after the reshare (the
  entry key stays). A backup of another vault, the decoy's in the real
  vault or the real one's in the decoy is refused: there is no way to
  restore into a different vault.
- **CSV export**: `loginsCsv(entries)` over the reconciled entries: header
  `Title,URL,Username,Password,Notes,OTPAuth`, CRLF, logins only (not
  deleted, not a file). Saved only after a plain-text warning, then the
  app offers to delete the file, as after a CSV import.

## Sharing

The vault's **owner** (the person whose devices hold the vault) marks
what is shared and names **members**: other people's phones, or other
accounts on the owner's computer. Anything can be shared: logins, secure
notes, cards, IDs, Wi-Fi networks, SSH keys and files, entry by entry or a
whole kind at once. There is one shared set: every member gets the same.
A member's device gets what is shared, builds its own quick store from it
under its own device key, and can then Get it (and Fill logins), propose
changes to logins and notes and Add new logins. Cards, IDs, Wi-Fi
networks, SSH keys and files are view only for a member. A member never
has a key share: it cannot unlock, list or delete, and it never sees
anything that is not shared.

### State

`VaultContents.shared` is the vault's `SharedState`: `all` (share every
login), `kinds` (the other kinds shared whole: any of `"note"`, `"card"`,
`"identity"`, `"wifi"`, `"ssh"`, `"file"`, in any order; a string this
version does not know is kept as it is and shares nothing), `ids` (the
entries marked as shared, of any kind), `members` and `codes`
(once Share 2FA codes; kept for older records and ignored: members never
get one-time codes, SPEC.md 6.23). `kinds` is the record's last field and
empty by default, so a state built without it shares no kind. It is stored
in the vault's log by saving `sharedEntry(state)` like an edited entry
(`updatedAt = max(now, old + 1)`), so it syncs between the owner's devices.
`reconcile` never returns it among `entries`. A vault that has never shared
has `shared == null`; treat that as `all = false`, no kinds, no ids, no
members, and create it (`createdAt = now`) on the first change.

**Default, then per member.** `all`, `kinds` and `ids` are the default:
what every member gets unless it has its own choice. A member with `own`
on gets `own_all`, `own_kinds` and `own_ids` instead, the same three parts
for it alone. Every app reads what one member gets with
`memberShare(state, memberId)` and gives that, never `state`, to
`sharedLogins`, `sharedBlobs` and `sharedDigest` for anything about that
member: its package, the files it may fetch, its `synced` and `sent`
(Up to date). `shareOwnChoice(state, id, on)` switches a member's own
choice on (starting as a copy of the default) or off;
`setMemberShare(state, id, share)` writes a changed `memberShare` back as
its own choice. A member's saves are shared with it
(`shareMemberSaves(state, memberId, acceptedIds)`): into its own choice
when it has one, else the default, as before. A save whose member is not
known (a locked device carrying it) goes to the default.

Two of the owner's devices may change the state before they have synced.
Neither change is lost: the record keeps, for each part, the time it last
changed (`all`; `codes`; each kind ever switched, on or off; each id ever
marked, shared or not; each member added or removed), and `reconcile`
merges the versions it finds, part by part, the later change winning. A
tie goes to not shared. A member's own choice is merged the same way,
part by part (its switch, its `all`, each kind and each id), apart from the
member itself. A device from before kinds drops them from a
record it rewrites, so the kind switches hold only once all of the owner's
devices have this version; a device from before per-member choices drops
them the same way. For this to work:

- Always start from `VaultContents.shared` and keep its `base` field as
  it is (it is the record the state was read from; `sharedEntry` compares
  the state with it to see what changed). Never build a state from
  scratch for a vault that has one.
- Set `updatedAt = max(now, old + 1)` **before** calling `sharedEntry`:
  that is the time recorded for what changed.
- `reconcile` may add a record to the log (the merged state), so persist
  the log after every reconcile, as always. Two devices that merge the
  same versions each write once and then agree.
- A removed member stays removed even if another device, not yet knowing,
  saved the state with that member in it. Adding the member again (a new
  change) brings it back.

- **The kinds.** `shareKinds()` gives the kinds that can be shared, in the
  order the Sharing pane lists them, each as `ShareKind(kind, name,
  plural)`: `login` "Login" / "Logins", `note` "Secure note" / "Notes",
  `card` "Card" / "Cards", `identity` "ID" / "IDs", `wifi` "Wi-Fi" /
  "Wi-Fi", `ssh` "SSH key" / "SSH keys", `file` "File" / "Files". The
  switch for `login` is `state.all`; the switch for every other kind is
  that kind's string being in `state.kinds`.
- **Which entries can be shared.** `shareableKinds(contents.entries)` is a
  map from entry id to its kind (one of the seven above) for every entry
  that can be shared. An entry that is not in the map can never be shared
  and gets no Share control: a deleted or retired entry, a login without a
  password (a passkey or a one-time code alone), an item of a kind this
  version does not know, and a file that is a photo of a card or an ID (its
  entry id is in some item's photos, which is why the function takes all
  the entries). Give it `contents.entries` whole, never a filtered list.
  Nor is any file whose `folder` is "Scans" or under it: a photo is saved
  there before the item that names it, and must not go out in between.
- **What is shared** is always `sharedLogins(state, contents.entries)`,
  sorted by id. An entry is in it when it can be shared and either its id
  is in `ids` or its kind's switch is on. Each comes cut down to what a
  member may have:
  - a login: `id`, `host`, `username`, `password`, `notes` and
    `ownerCode` (it has a one-time code, which the member never gets). No
    code, no login page, no password history. A login with a code and no
    password is not shared;
  - a secure note: `id`, `notes` (its text) and `item` (kind `"note"`, its
    title, no fields, no folder);
  - a card: `id` and `item` (kind `"card"`, `title` the card's name as
    `itemTitle` gives it on the owner's device, and only the fields
    `cardholder`, `number` and `expiry`). Never `cvv` or `pin`, no `totp`;
  - an ID, a Wi-Fi network, an SSH key: `id` and `item` with its title and
    only the fields a locked Get shows: `document`, `name`, `number`,
    `issuer`, `issued`, `expires` for an ID; `ssid` and `password` for
    Wi-Fi; `public_key` for an SSH key (never `private_key` or
    `passphrase`);
  - a file: `id` and `file` = `FileRef(label, name, mime, size, blob,
    key)` with `folder` empty, and nothing else. Never a photo of a card
    or an ID, even when that card or ID is shared.

  An item goes without its entry's `notes` (but a note), its folder and
  its `photos` field. Nothing deleted goes, and nothing retired: a retired
  login is left out of a member's package the same way a retired card or
  file is. Every platform MUST use this function and never build the list
  itself.
- **Counts for the pane.** For a kind `k`: `m` is the number of ids whose
  value in `shareableKinds(contents.entries)` is `k`; `n` is how many of
  those ids are in `sharedLogins(state, contents.entries)`. The row reads
  "`n` of `m` shared", or "None yet" when `m` is 0. The total shared is
  the length of `sharedLogins(...)`.
- **Everything** is on exactly when `all` is true and each of `"note"`,
  `"card"`, `"identity"`, `"wifi"`, `"ssh"`, `"file"` is in `kinds`.
  Turning it on sets `all = true` and adds the six that are missing;
  turning it off sets `all = false` and removes those six. Strings in
  `kinds` that are none of the six stay. `ids` is never touched by a kind
  switch, so the per-entry choices come back when a switch goes off.
- **A shared file's blob** is given to members too: `sharedBlobs(state,
  contents.entries)` is the sorted list of the blob ids of the files in
  `sharedLogins(...)`, each once. It is the ONLY set of blobs an owner
  device may ever give a member ("Files for a member").
- **In the package** a note is a login note with `title` set (its text in
  `notes`; host, username and password empty). A card, ID, Wi-Fi network
  or SSH key is a login note with `item` set (`{"kind","title","fields"}`)
  and a file one with `file` set (`{"label","name","mime","size","blob",
  "key"}`); both have host, username, password and notes empty and NO
  `title`. The package's `v` stays 1. A member app from before notes keeps
  only logins with a password; a member app from before items and files
  turns any `title` into a note, puts into its quick store only what has a
  password, and lists only what has a site or is a note, so it leaves
  items and files out without failing (checked against that version's
  `openSharePackage`, `QuickStore.rebuild` and "with me" list). Over the
  cap, logins' notes go first, then the shared notes; items and files
  always go. `openSharePackage` leaves out a file whose `blob` fails
  `isFileBlobId`.
- **A member's note Edit** is a locked save with `item` (kind "note", the
  new title), `notes` (the new text), `editOf` the note's entry id
  (`FoundLogin.id`, which a member's Get carries for a shared note) and
  `changes` "title" and/or "notes". `memberSaveAllowed` takes it in only
  while that note is shared: its id is in `ids`, or `kinds` has `"note"`.
  Reconcile matches it to the note by id and
  makes a `PendingSave` with `item` set and `matches` that note. Update sets
  the title (the note keeps its folder) and text it names; Keep both adds
  it as a new note.
- **View only.** A member's app offers no Edit for a shared card, ID,
  Wi-Fi network, SSH key or file, and `memberSaveAllowed` refuses an Edit
  that names anything but a shared note or a login, and any save that adds
  an item or a file. A member's Add to the owner stays what it was: a login.
- **Marking** an entry adds its id to `ids`; unmarking removes it. `ids`
  may name entries that do not exist; never prune it. Offer it for every
  entry in `shareableKinds(...)`, of any kind. While the entry's kind
  switch is on the entry is shared whatever `ids` says: show its control
  on and disabled, and leave `ids` alone.
- A **member** is `SharedMember(id, name, kind, key, identity, uid,
  addedAt, agent, ask, openIds)`: `id` is 16 random bytes as lowercase hex; `kind` is `"phone"`
  or `"mac"`; `key` is the public half (X9.63) of the member device's quick
  device key; `identity` is a phone's identity key (empty for `"mac"`);
  `uid` is a Mac account's user id (0 for `"phone"`).
  `agent` is true for a member whose `share_hello` said `"agent":true`
  (vulti-agent sends it). `ask` is **Ask first** (SPEC.md 6.33), only for
  an `agent` member: true for a new one, false for one from before this.
  `openIds` are the logins that stay **Always available** under Ask first.
  `ask` and each id in `openIds` are merged part by part like a member's
  own choice, the later change winning. A device from before this drops
  them from a record it rewrites (the member is then Always available
  again until a device of this version saves it).
- **Tracking.** Each member also carries what the owner knows about its
  device: `lastSeen` (Unix seconds when the member's device last took a
  package; 0 = never), `synced` (the `sharedDigest` of the logins it is
  known to hold; empty = nothing yet) and `syncedVersion` (that package's
  `version`). `sharedDigest(state, contents.entries)` changes exactly when
  what members are given changes. A member is **up to date** when `synced`
  equals the current digest. For `"mac"` members there are also `sent` and
  `sentSeq`: the digest and `seq` of the package last written for it.
- **Each owner device writes the tracking to its own record**, never to
  the sharing record: `shareStatusEntry(ShareStatus(device: <its id>,
  members: [MemberStatus(member, lastSeen, synced, sent, sentSeq,
  syncedVersion)], ...))`, saved like any edited entry. Two devices noting
  the same member at once would otherwise each rewrite the whole sharing
  record from their own view, and one that had not yet synced a change to
  what is shared would undo it. `reconcile` merges every device's record
  into `contents.shared.members`: the latest `lastSeen`; `synced` from the
  highest `syncedVersion`, then the latest `lastSeen` (the member keeps the
  newest content, whoever reached it last); `sent` from the highest
  `sentSeq`; between equal ones, the record written last.
  `contents.shareStatus` lists the records, so a device updates its own.
  Save only when one of these values really changes.
- **The decoy vault** has all of this too, on what the decoy holds, with
  its own state in its own log. Nothing may differ on screen. Files cannot
  be in the decoy, so its Files row reads "None yet".

### The package

What a member receives is `sealSharePackage(member.key, SharePackage(vault:
Vault.toBytes(), roster: <the identity keys of the vault's roster>, from: <owner's
device or account name>, member: member.id, seq: <now, Unix seconds; above the `seq` its `share_hello` gave (at most an hour ahead), so a package made in the same second still counts>,
logins: sharedLogins(...), version: <VaultLog.version() of the owner device's log>,
noteKeys: <this device's quick key and the main vault's other devices' (peers.json), at most 8>))`.
`noteKeys` lets a member's locked saves say what they are to a locked owner
device ("A member, while locked"). An unlocked host remembers each guest's
quick key from its `device_hello` among those peers, so the packages it makes
carry the vault's devices it has met either way.
`version` counts every record the device's log holds plus every record it
knows was retired: it only grows, and two owner devices that hold the same
records give the same number, so it orders content, not sending times. A
package without `version` counts as 0. A login's password history is never in it
(`sharedLogins` clears it; the package carries the current password only).
**Ask first.** For a member with `ask` on, every login in it whose id is
not in `openIds` goes cut down further by `askFirstLogins(logins,
openIds, health)`: `password` and `notes` empty, `ask = true`, and
`health` when its password wants changing, as Password health counts it
on the device making the package (APP-UI.md "Password health"):
`{"why":["breached"|"reused"|"weak"|"old",...],"reused":<other logins in
the vault with the same password>,"group":<n>,"weak":"<the reason
line>","changed":<Unix seconds the password last changed, 0 if
unknown>}`. `group` is the same small number for this member's logins
that share one password, numbered afresh in each package; 0 when the
password is not shared with another of its logins. `ownerCode` stays.
Nothing else about the password is in it. A member app from before this
keeps only logins with a password, so it leaves these out.
The opened package's `logins` are the entries of `sharedLogins(...)` with
`quick = true` and both dates set to `seq`: a login, a note (`item` of
kind "note"), another item (`item`) or a file (`file`, with its key), each
with its `id`. Hand them on exactly as opened, to `QuickStore.rebuild` and
`quickFindInEntries` only: `quick = true` on an item or a file is what
tells the core that the entry came from a share package, so that its
store keeps the entry's id and a file's key. Never change `quick` on
them, and never put them in a vault log.
Only the member's device opens it:
`openSharePackage(deviceKey, ownPublicKey, sealed)`, one device-key
operation, so under a user approval.

A member device, on a package it accepts:

1. Checks `package.member` is its own member id (when it has one) and that
   the package is newer than the one it last stored: a greater
   `package.version`, or the same `version` and a greater `package.seq`.
   Otherwise it keeps what it has. So when two owner devices both send one,
   a device that has not yet synced a change cannot undo the other's.
   It refuses a package whose `vault` is its own main vault ("This is your
   own vault"). `package.roster` names one to three devices, by ids 1 to 3:
   a vault may be on one device alone, and how few there are says nothing
   about who sent the package.
2. Keeps what it is given in its own place, beside any vault of the
   device's own (a `member` folder next to the main vault's files): `package.vault` (the public `Vault` bytes
   that Add seals with), a **shared quick store** rebuilt from
   `package.logins` with `QuickStore.rebuild` under the same approval, and
   the sealed package itself (the unlocked vault opens it to list the
   shared sites, and then the shared notes, items and files by title).
   It then deletes every file in `member/blobs/` whose name is not the
   `file.blob` of some entry in `package.logins` ("Files for a member").
3. Stores its **membership** there too (never in a slot): `{"v":1,"member":"<id>","from":"<package.from>","seq":<seq>,"key":"<b64 own public key>","roster":{"1":"<b64>",...},"owner":<owner's uid, Mac only>,"mark":"<vault mark>","version":<version, left out when 0>}`.
   The **vault mark** is the first 8 bytes of SHA-256(`Vault.toBytes()`) as
   16 lowercase hex characters.
4. Replaces the owner keys it holds with `package.noteKeys` (the member's
   `peers.json`, or its own file on Android and desktop; none: removed). Each
   locked save to the shared logins then gets its note sealed to each of
   them, as a vault's own devices seal theirs to their peers.

A device is a member exactly when it has a membership. Then:

- **Get and Fill** search the device's own quick store and the shared one,
  under the same one approval.
- A Get result from the shared quick store has `FoundLogin.shared` set (the
  app sets it; the core returns false).
- **Shared items and files in Get.** The shared quick store answers
  `findWithFiles` (and `quickFindInEntries` on `package.logins`) for a
  shared card, ID, Wi-Fi network, SSH key, note and file exactly as a
  vault's own store does for its own: a card by a word of its name or
  "card" (`FoundLogin.card`, with `totp == null`: a member has no piece of
  the CVV, so no Show CVV), the other items by title or their kind's word
  (`FoundLogin.item`), a file by its label (`FoundLogin.file`, its file
  name). From a shared store every item and file also has `FoundLogin.id`
  (its entry id; a login's stays empty), and a file has
  `FoundLogin.fileRef`: its whole `FileRef`, key included. `fileRef` is
  `null` in every other case: a vault's own quick store and a device
  package hold a file's label and name only, as before, so "Unlock to
  open" still stands for the device's own files.
- **Opening a shared file**: `openFile(found.fileRef, bytes)`, where
  `bytes` is the member's copy of the blob `found.fileRef.blob` ("Files
  for a member"), under the approval of the Get that found it. With no
  copy, or one that fails `openFile`: "Not on this device yet".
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
  own devices (its identity is in the vault's roster) that still holds it
  (its `share_hello` `holds` is this vault's mark, or `holds_also` has it) is refused by the host
  with `share_denied`, before anything is asked; so is one that sends no
  `holds` (a version before this). One that deleted the vault is asked
  about like a new phone. **Leaving** removes
  the membership, the shared vault, the shared quick store, the package,
  every file in `member/blobs/` and
  the shared vault's inbox items; the device's own vault and its own blob
  store are untouched.

### Files for a member

A shared file is two things for a member, as for the owner: its
reference, which is in the package (with the key), and its blob, which
travels apart. These rules are the whole of how a blob reaches a member.

- **Which blobs.** An owner device gives a member only blobs whose id is
  in `sharedBlobs(state, contents.entries)` of the state and entries it
  has **now**, and only while it is **unlocked** with that vault. A locked
  owner device never gives a member a blob, and never answers a member's
  `blob_want` with a `blob`. A member is never given a blob over an
  `unlock` link or by the rule "Blobs over the link" ("for a blob it
  holds"): on a session with a member the test is `sharedBlobs`, not the
  blob store.
- **Where a member keeps them.** `member/blobs/<blob id>`, in the `member`
  folder beside its membership: one file per blob, named by its id (check
  `isFileBlobId` before using an id as a file name). Never in the device's
  own blob store (`blobs/`), whether or not the device has a vault of its
  own, and the device's own vault never reads or deletes there. Phones
  keep it in the app's own container, like the blob store.
- **Phones** (the `share` session and automatic sync, below): the host's
  `share_package` carries `"blobs":[...]`, and the member asks for the ones
  it does not hold with `blob_want` on that same session. It takes at most
  the first 4096 ids of `blobs`, and a host answers at most 4096 ids of one
  `blob_want`.
- **Accounts on one computer**: the owner writes the blobs into the shared
  folder and the member reads them in place ("Mac accounts: the shared
  folder").
- **Dropping.** When a member accepts (opens) a package it deletes every
  file in `member/blobs/` that no file in that package names. Leaving, and
  being removed (`share_removed`, a `.removed` file), delete them all.
- **A missing blob.** The file is still found by Get (its reference is in
  the package). Opening it says "Not on this device yet" until a session
  with an unlocked owner device that holds the blob brings it.
- An owner device that does not hold a shared blob itself (the file was
  added on another device and has not come over the link yet) answers
  `blob_none` and writes nothing to the shared folder for it; the member
  gets it from another owner device, or later.

### The owner taking in a member's saves

For each delivered save (the bytes of `Vault.sealEntry`, at most 65536
bytes), first `UnlockedVault.memberSaveAllowed(save, contents.entries,
state)`: false drops it. That is a save that does not open, a file, a
passkey or an item (but an Edit of a shared note is kept), or one whose
login (site and `editOf`, or else username) is an existing login that is
not shared (always true while `state.all`). A member never sees such a
login, so only a forged save names one. For each save that is kept:
`VaultLog.add` it and, unless `state.all`, add `unlocked.acceptedIdOf(save)` to
`state.ids` and save the state; then reconcile. A save for a new login
becomes an entry and is shared at once. A save that would change a shared
login is a pending save like any other.

### Phones: the `share` session

The owner's device must be unlocked. It shows `SessionInitiator(.share).qr()`
with its tailcat address when it has one ("Over tailcat", "In a QR":
`qrWithTailcat` under the fixed word `share`), else exactly that offer.
The vault's name is never in it. A scanner whose `splitQr` gives an offer
of purpose `share` starts this flow with the address; one whose `splitQr`
fails tries `readOffer` on the whole text, and purpose `share` starts it
on the local network only. Transport, `hello` and `finish` are as for every session.

- **Pinning.** Host and guest both pass `allowedPeers = null`: the code
  carries only the host's P-256 key. A member knows the host only when the
  session's whole peer identity (P-256 and ML-DSA keys) is one of its stored
  `roster`'s. A member whose roster does not hold it (a device added, or
  one whose key changed, since its last package) is treated as unknown. Such a member was given this code on
  purpose, as a new guest is; the package's roster MUST still hold the
  host's identity, and its saves wait for a device its roster holds (it
  sends `saves` and `notes` empty). Such a host cannot end or move its
  membership: the member takes neither `share_removed` nor a package for
  another vault from it, and fails with "unknown device", changing nothing.
  Without this a member whose roster went stale could never get the newer
  one.
- The guest asks for biometrics / device passcode once ("Get shared
  logins?"). The only thing that needs it is opening the package and
  rebuilding the quick store in step 4, and the owner may take a while to
  answer in step 2. So a guest whose approval only lasts a short time
  (Android) asks when the package arrives, not after the scan; either way
  the package MUST be opened under an approval that is still valid, asking
  again if it is not. The host waits up to 120 s for `share_done`.

1. G→H `{"t":"share_hello","name":"<guest device name>","key":"<b64 X9.63 of the guest's device key>","member":"<member id, or empty>","mark":"<vault mark of the guest's membership, or empty>","holds":"<vault mark of the guest's own main vault, or empty>","seq":<stored seq, or 0>,"saves":["<b64 save>",...],"notes":[{"<key id>":"<b64 note>"},...]}` (`notes` beside `saves`: each save's notes sealed to the owner's devices, `{}` for none; an older member sends none). `holds` is the mark of the vault of the home in front. A guest with two homes adds `"holds_also":["<mark>"]`: the marks of the vaults in its other homes that the host is a device of (the host reads at most 4). It is left out when there is none, so a host is never told of a vault it is not in.
   vulti-agent adds `"agent":true` (an owner device marks the member a bot, `SharedMember.agent`; SPEC.md 6.33).
   `saves` is the guest's inbox, at most 256 items; a non-member, or a member reaching a device its roster does not hold, sends none.
2. If `member` is not empty and `mark` is not the vault mark of the vault
   the host has unlocked (for example the host is in its decoy vault, the
   guest is a member of the other one, or of another vault on the same
   device), the guest is treated as **`member` empty** below: the owner is
   asked "Share with <name>?". Its `saves` are ignored and no member of
   either vault is removed. Don't: the guest keeps its membership and
   everything it holds, and shows "Not shared". Share: the guest **moves**
   (step 4). Otherwise the host looks for a member whose `id` is `member`:
   - **Found**, with `identity` equal to `SecureSession.peerIdentity()`:
     take in the saves (above), then go to step 3. No question is asked. If
     the message's `key` differs (the same device made a new device key, as
     Android does when its quick key moves out of StrongBox), the member's
     `key` becomes the new one and the package is sealed to it.
   - **`member` empty**: show "Share with <name>?" with **Share** and
     **Don't**. Don't: H→G `{"t":"share_denied"}`, close. Share: add
     `SharedMember(new id, name, "phone", key, peerIdentity, 0, now)` to the
     state (a member with the same `identity` is replaced), save it, go to
     step 3. Any `saves` are ignored.
   - **Not a member, and the sharing record does not say it was removed**
     (`memberRemoved` is false): this device may not have synced since the
     member was added. H→G `{"t":"share_denied"}`, close: the guest keeps
     everything it holds and shows "Not shared".
   - **Anything else** (an id the record says was removed, or one whose
     identity differs): H→G `{"t":"share_removed"}`, close. The guest leaves
     (see "Leaving") and shows "No longer shared".
3. H→G `{"t":"share_package","package":"<b64 sealSharePackage(...)>","blobs":["<blob id>",...]}`.
   `blobs` is `sharedBlobs(state, contents.entries)` for the state and
   entries the package was built from: in the clear inside the session,
   outside the seal, so a member that only stores the package (automatic
   sync) still learns which blobs to ask for. It is `[]` when no file is
   shared. A host from before this sends no `blobs`; a guest from before
   this ignores it. The same message carries the host's tailcat address
   (`tc`, `tc_at`) and the vault's other devices' addresses it knows
   (`tcs`, `tcs_at`), as automatic sync's first message does, so a member
   that just joined can dial every owner device, not only the one whose
   share code it took. A guest from before this ignores those fields.
4. The guest opens and accepts the package (above) and deletes the inbox
   items it sent. Then it fetches the shared files' blobs: for the ids in
   `blobs` that pass `isFileBlobId` and that it does not hold in
   `member/blobs/`, G→H `{"t":"blob_want","ids":[...]}` (at most 64 ids a
   message, several messages for more, each id at most once a session).
   The host answers each id in the order asked, exactly as in "Blobs over
   the link" (`blob` pieces of at most 262144 bytes with `seq` and `last`,
   or `blob_none`), with one difference: it sends a blob only if the id is
   in `sharedBlobs(...)` of its current state and entries and it is
   unlocked; for any other id (not shared, not held, not a blob id) it
   sends `{"t":"blob_none","id":"<blob id>"}`. The guest keeps a blob, as
   `member/blobs/<id>`, only if it asked for that id on this session, the
   pieces came with `seq` 0, 1, 2, ... without a gap, the total is at most
   `maxBlobSize()` and `fileBlobId(all pieces) == id`; anything else is
   dropped without ending the session. When every id it asked for has
   either arrived whole, failed that check or been answered `blob_none`
   (at once when it asked for none), the guest answers
   `{"t":"share_done"}`. The host goes on reading while it sends pieces,
   and each `blob_want` it receives and each `blob` piece it sends starts
   its 120 s wait for `share_done` again, like `share_progress`. A host
   from before this answers no `blob_want`: a guest that got no `blobs`
   field asks for nothing and sends `share_done` as before. While it locks each site to
   its key it MAY send G→H `{"t":"share_progress","done":<n>,"total":<sites>}`
   first (Android: at most about eight a second, always 0 and the last;
   Apple devices: 0 and the last), for the owner's picture, before it asks
   for blobs. The host shows
   it, and each one starts the 120 s wait for `share_done` again; a host
   that does not know it ignores it. A member whose package is for
   another vault than its membership's (its mark differs) **moves**: it
   leaves (see "Leaving"; its saves for the old vault go with it), then
   accepts the package as a new member and shows "Shared by <name>". Both close. On `share_done`
   the host sets the member's `lastSeen = now`, `synced` to the
   `sharedDigest` the package was built from and `syncedVersion` to its
   `version`, in its own status record, and shows
   "Shared with <name>". Without `share_done` neither value changes.
   `synced` says the member holds the package, not every blob: a blob the
   host did not hold was answered `blob_none` and comes at a later session.

A phone member also gets changes, and delivers its saves, automatically
whenever it and an unlocked device of the owner have the app open, on the
same network or on any other over tailcat (see "Automatic sync" and its
**Any network**); scanning the share QR again still works.

### Mac accounts: the shared folder

Other accounts on the owner's Mac are reached through
`/Users/Shared/Vulti`. Everything in it is public or sealed. Every
directory the app creates there gets mode 0777 and every file 0644, set
explicitly after creating it; files there are written without any
data-protection option. Because any account can write there, **who owns a
file** (its user id from `lstat`) is the only thing trusted about it: a
file is used only if it is a regular file, not a link, at most 1 MiB, and
owned by the account it must come from. The one kind of file that may be
larger is a shared file's blob (below): at most `maxBlobSize()`, with the
same other checks.

- `people/<uid>.json`, owned by `<uid>`: a **card**,
  `{"v":1,"uid":<uid>,"name":"<account's full name>","key":"<b64 X9.63 of that account's device key>"}`.
  The app writes its account's card at launch when the account has no vault
  of its own, and keeps it current. `name` is that account's own word, so an
  owner's app shows the name the system has for `<uid>` instead, and leaves
  out an account the system doesn't know. On Linux that is the login name with
  the full name after it, as an account may set its own full name there.
  (26.9 and before showed `name`.)
- `shares/<uid>/<vault mark>.bin`, owned by the owner's account: the
  package for the member account `<uid>`.
- `shares/<uid>/<vault mark>.removed`, owned by the owner's account, empty:
  the member was removed.
- `shares/<uid>/<vault mark>.seen`, owned by the member account `<uid>`:
  `{"v":1,"seq":<seq of the package it last accepted>,"at":<Unix seconds>}`.
- `shares/<uid>/<vault mark>.blobs/<blob id>`, owned by the owner's
  account: the blob of a file shared with the member account `<uid>`
  ("Files for a member"), the bytes of the owner's own blob unchanged. The
  directory is made like every other (0777), each file 0644. Any account
  on the computer can read these files and see their sizes; without the
  key, which is in the sealed package, they are ciphertext.
- `inbox/<vault mark>/<random>.bin`, owned by a member's account: one save.
  Beside it, written first, `<same random>.notes`: `{"<key id>":"<b64 note>"}`,
  its notes sealed to the owner's devices (`noteKeys`), when it has any. They
  go with the save.

**Owner (Mac, unlocked).** Sharing lists the accounts that have a valid
card and are not members. Choosing one adds
`SharedMember(new id, card.name, "mac", card.key, <empty>, card.uid, now)`.
On every unlock and after every change to the contents or the state, for
each `"mac"` member: if its package file is missing or the current
`sharedDigest` differs from the member's `sent`, write the package and set
`sent` to that digest and `sentSeq` to the package's `seq`; and remove any
`.removed` file. At the same times, **before** writing the package, bring
the member's `<vault mark>.blobs/` directory in line with
`sharedBlobs(state, contents.entries)`: write each of those blobs that
the owner's blob store holds and that is not there yet (to a temporary
name in that directory, then renamed to `<blob id>`), and delete every
other file in the directory. A blob the owner's device does not hold yet
is written at a later one of these times, once it has it. At the same times, and when the app comes to the front
while unlocked, read the member's `.seen` file: if its `seq` equals
`sentSeq`, set `synced = sent`; set `lastSeen` to its `at` if that is later
(never later than now). When a member is removed: delete its package and
its `<vault mark>.blobs/` directory and write the `.removed` file. On every unlock, and when the app comes to the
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
Get's own approval (the home Get answers first, as for a device package,
"Automatic sync" step 4). Every time the account accepts a
package it writes its `.seen` file. A `.removed` file owned by `owner`
makes the account leave and show "No longer shared". A missing package
changes nothing. Every Add also writes the save to `inbox/<mark>/`.

A member account does not copy a shared file's blob: it reads
`shares/<own uid>/<mark>.blobs/<blob id>` in place when the file is
opened. That file counts only if it is a regular file, not a link, owned
by `owner`, at most `maxBlobSize()` bytes, its name is the `blob` of a
file in the package the account last accepted, and `fileBlobId(its
bytes)` equals that name; then `openFile(found.fileRef, bytes)`. Anything
else, or no such file: "Not on this device yet". The account has no
`member/blobs/` of its own and nothing to delete there.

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
  window shown or not), and an owner device that is **locked** while the
  app is in the foreground and it has a main vault and the roster kept
  beside it ("Two locked devices" below). It advertises `_vulti._tcp` with the TXT record
  `auto=1` and an instance name of 16 random lowercase hex characters, new
  each time it starts advertising. The record carries nothing else: no
  device name, no vault name, no key. It stops advertising when it goes
  to the background, and starts again with a new instance name when it
  locks or unlocks.
  It listens on a port of its own, apart from any QR session's: on this
  port the host speaks first (`offer`), on a QR session's port the guest
  does (`hello`).
- **Guest**: every device with the app in the foreground that has a main
  vault (locked or not) or a membership. It browses for `_vulti._tcp`
  instances with `auto=1` and connects to each one it sees, once per
  appearance. A member never advertises, so on a network only an owner
  device can be seen at all.
- Two devices of the same vault that are both unlocked, or both locked,
  both host and both browse; the one with the **lower device id**
  connects at once, the higher one only after 3 s and only if no link (or
  locked session) between them exists by then. It does not hold back when
  a priority message waits on either side ("Two queues"): its own, or the
  host's, which then says `"now":1` in its `offer`. Between a locked and an
  unlocked device it is the locked one that connects: a locked host
  answers an unlocked guest with `sync_none`, and an unlocked host never
  refuses a locked guest.
- A QR session (`pair`, `unlock`, `reshare`, `share`) on screen always
  comes first: a device may delay or refuse an automatic connection while
  it hosts one, never the other way round.
- A guest tries a host it can still see again: after 5 s when the host
  closed before its offer (busy with a QR session), after 30 s when the
  host refused the handshake (an owner device that has not yet learned of
  this member, or a decoy vault's host). Nothing is shown either way.

### Coming back after a session ends

A host advertises under one name while it runs, so a browser reports it
once. A guest therefore looks again by itself while the host stays
visible: after a connection or handshake that failed, at 5 s, doubling to
at most 60 s; and at one of its own hosts every 30 s (Apple) or, when a
session with it ends, after 5 s if the session held for 30 s, else
doubling to at most 60 s (Android, Windows, Linux). A connection to a host
it already has a session or link with is closed at once (one per pair). A
host that is not one of the device's own is not tried again. So a session
dropped by a network change, a sleep or an error is back within a minute,
with no lock, unlock or restart.

The listening and the browsing come back too. Apple: a listener or
browser that fails is replaced (after 5 s, the first three times, then
60 s; the count starts over at a sync). Android, Windows and Linux: a
host or a browse that could not start is tried again while it is wanted.
Windows and Linux: the mDNS responder is bound to one address, so the
app looks at the computer's address every 10 s and, when it changed
(another network, Wi-Fi up after the app started, a wake), makes a new
responder, registers what it advertised again and browses again, each
instance seen before reported gone first.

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
   - The host: `P` = the other devices of the unlocked vault's roster,
     plus the `identity` of every `"phone"` member of its `SharedState`.
     A locked host: the roster kept beside its main vault, minus its own
     key, plus the identity of every member kept beside it ("A member,
     while locked").
   A handshake that fails closes the connection with nothing shown. (A
   real-vault member reaching a host in its decoy ends here, since the
   decoy's members do not include it; to the guest that looks the same as
   `sync_none`.)
3. G→H `{"t":"sync_hello","mark":"<vault mark of its main vault or membership>","device":<its device id, or 0 for a member>,"unlocked":<bool>,"member":"<member id, or empty>"}`.
4. If `mark` is not the vault mark of H's unlocked vault (the host is in its
   decoy, or the guest belongs to the other vault), or H is locked and `mark`
   is not its main vault's or the guest is unlocked or not an owner device
   of the roster, H→G `{"t":"sync_none"}`
   and both close. **The guest shows nothing and changes nothing**, exactly
   as after a sync with nothing new. A guest MUST NOT tell this case apart
   on screen from an ordinary sync.
5. Otherwise, by what the guest is:
   - **An owner device that is unlocked** (both unlocked, same vault): the
     session becomes a **link**, as after an unlock (step 6 of "Unlock and
     link" and everything after it: summary, delta, `changed`, blobs,
     pings, `bye`).
   - **An owner device that is locked**: see "A locked device of the
     vault", or, when H is locked too, "Two locked devices".
   - **A member**: see "A member".

### A locked device of the vault

A locked device cannot open its vault's slot (that needs the user), so it
cannot merge records. What it can use at once is its quick store, so the
host sends it what Get needs, and the log itself catches up at the
device's next unlock.

1. G→H `{"t":"device_hello","key":"<b64 X9.63 of its quick device key>","seq":<seq of the last device package a Get used, or 0>,"saves":["<b64 inbox item>",...],"blobs":["<blob id or empty>",...],"notes":[{"<key id>":"<b64 sealed note>",...},...],"done":["<inbox item hash>",...],"keys":["<b64 X9.63>",...],"name":"<its device name>","seen":<Unix seconds>,"mine":["<entry id>",...]}`.
   `saves` is its inbox (at most 256 items, and no more than fit a third
   of a frame with their notes; the rest follow in `device_more`), its
   own saves and those another locked device gave it. `blobs` runs beside `saves`: for a file
   save, the id of its blob, else `""`. `ids` runs beside `saves` too: for
   a login save, the id it will have in the vault (`acceptedSaveId`, from
   its site and username; SPEC.md 5, reconcile), as the device that made it
   said, else `""`. A device that keeps a copy keeps it beside the copy, in
   `mine` and in what it passes on (`inbox` carries it too), since it cannot
   open the save to work it out. Missing means none. `done` is its list of saves known
   to be in the vault ("Two locked devices"); an unlocked host ignores it,
   and `name`, `notes` and `keys` too. A device from before this sends none of the three;
   missing means empty. `seen` and `mine` (SPEC.md 6.26): when it last
   saved its main vault, and the ids its locked saves since will have (at
   most 256); left out when not known. The copies it holds of other
   devices' and members' saves count among them: each is in `mine` from
   when it is kept. With them `"have":["<tag>",...],"from":<Unix seconds>`
   when known: what it had when its vault was last open (SPEC.md 6.26, at
   most 512 tags). `asks` and `relay`: "Changes by way of a locked
   device".
2. H takes in the saves (`VaultLog.add`, then reconcile, as when an inbox
   is merged on unlock) and the guest deletes them once H answers. If the
   take-in itself fails (the vault locked meanwhile, or its save failed),
   H closes the session without answering, here and after a
   `device_more`, and for a member's `share_hello` sends no package: the
   guest keeps its saves for the next session. H takes saves in only
   after its vault's first reconcile (with a link, after the peer's first
   delta), waiting for it, so a change to a login is never judged before
   that login has arrived.
   **Which batch an answer is for.** The hello carries `"batch":1` and
   each `device_more` the next number. Every `device_package` and
   `device_same` carries `"took":<the batch H last took in>`. The guest
   lets a batch go only on an answer whose `took` is its number or more:
   H sends a package at every change, and one already on its way must not
   pass for the answer to a batch H has not seen. A host from before this
   sends no `took`, and its answer is taken as before. A save
   already in the vault, or already retired there, is skipped without
   failing the others. The guest adds the hash of each save it deleted
   this way to its `done` list.
   Then H asks for the blobs the reconcile left missing with `blob_want`,
   exactly as on a link ("Blobs over the link"); the guest answers from
   its blob store with `blob` pieces or `blob_none`. A guest from before
   this answers neither, and the file shows as not on the device yet, as
   before.
3. H→G `{"t":"device_package","package":"<b64 sealDevicePackage(key, DevicePackage(mark, seq: now, entries, recent))>","members":[...],"membersGone":{...}}`,
   where `entries` is what H's own quick store is rebuilt from for this
   vault, in the vault's Recent order (`sealDevicePackage` keeps only what
   the quick store uses: the opened entries have no ids or dates and go to
   `QuickStore.rebuild` only, never into a log), `recent` the ids of the
   entries in H's Recent (its own and the vault's merged), each such login
   marked in the package, and `seq` is above the guest's `seq` (as for share packages).
   The guest rebuilds with the marks (`DevicePackage.recent` as opened:
   those entries get ids of their own), so its locked Get lists and marks
   the logins opened on any device as H's does. A package from before
   this has no marks.
   If the guest's `seq` is the seq of the package H last sent it and
   nothing in `entries` or `recent` changed since, H sends
   `{"t":"device_same"}` instead; a change of Recent alone sends a new
   package. (A guest cannot read the seq of a package still waiting
   sealed, so a host may resend one it already sent.) When the hello had
   `seen`, both carry `"news":<n>`, the count of `changed_since(entries,
   seen, mine)` over the vault plus the pending saves whose `saved_at`
   is after `seen` and whose `record` is not in `mine` (SPEC.md 6.26); when
   the hello had `from`, the entries and pending saves changed after
   `from` whose tag is not in `have`, less `mine`, so a change made before
   `seen` that the guest never had is counted. The
   guest keeps it for its locked home. With `news` both carry
   `"changes":["<b64 sealUnsyncedNote(key, note)>",...]`: what those
   changes are, then what was used on the other devices since `seen`
   (SPEC.md 6.26), at most 30 and 20, each newest first, sealed to the
   `key` of the hello. The guest keeps them beside its roster in place of
   the ones it had (at most 50, each at most 4096 characters), for the
   `seen` its hello said. While connected, a host whose count or list
   changes with nothing else (a pending save came, a login was used) sends
   `device_same` with the new `news` and `changes`, and a guest that
   already answered once does not answer it again. Both also carry `members`, the vault's phone members
   (`{"id","identity","key"}`, public keys only, at most 64), which the
   guest keeps beside its roster ("A member, while locked").
4. The guest stores the sealed package beside its main vault, replacing
   the one it had, and answers `{"t":"device_done"}` (after `device_same` too). The **next Get** (or
   Fill, or locked save) opens it and rebuilds the quick store with
   `QuickStore.rebuild` under that Get's own approval, then deletes it.
   Fill and a locked save rebuild before the lookup. The home screen's Get
   answers first, from the opened entries (`quick_find_in_entries`, the
   same answer as the rebuilt store, with no key operation), and rebuilds
   after, under the same approval: a rebuild is about two key operations
   per site, seconds in a big vault. Anything else that reads or writes
   the store meanwhile waits for that rebuild. A package whose `mark` is not the main vault's, or
   whose `seq` is not above the last one used, is deleted without a
   rebuild. An unlock of the main vault deletes any waiting package.
5. H records `noteSynced(device, name, now)`, with its own watermark
   (SPEC.md 6.36) (Settings shows it as the
   device's last sync), keeps the connection open, and sends a new
   `device_package` whenever `entries` changes, until either side locks,
   goes to the background or leaves the network. Pings as on a link.
6. **Saves made while connected.** A locked save the guest makes (or a
   copy another locked device gives it) after its `device_hello` goes on
   the same session: on its inbox check (about every 5 s), once H has
   answered and its last batch was answered, it sends
   `{"t":"device_more",...}` with the fields of an `inbox` message
   (`saves`, `blobs`, `notes`, `members`, `keys`, `name`; `done` empty)
   for the saves not yet sent on this session. H takes them in as in
   step 2 and answers as in step 3 (`device_package`, or `device_same`
   when nothing in it changed), and the guest lets them go as after its
   hello. A host from before this ignores the message; the saves go at
   the next session.

The guest shows only its usual "Synced <time>" line; it asks for no
approval during the session.

A device package is sealed to the device's key but not signed. What vouches
for it is that it arrived inside a session pinned to the vault's roster;
it is stored with the app's own files, like the quick store it replaces, so
anyone able to plant it could equally replace the quick store. It carries
what the quick store holds after an unlock, passkey private keys included,
and its size, like a share package's, roughly shows how many logins there
are.

### Two locked devices

Two locked devices of the same vault cannot add anything to it, but they
can carry each other's saves, so a save reaches the vault at whichever
device next unlocks or next meets an unlocked one. Each keeps a copy;
nothing is lost if either goes away.

- **Item hash.** An inbox item (mark and sealed entry, as stored) is named
  by the hex of the first 16 bytes of its SHA-256. Two copies of a save
  have the same hash, on any device.
- **Done list.** Each owner device keeps, beside its main vault and never
  synced into it, the hashes of saves known to be in the vault: those it
  added at an unlock, those an unlocked host took from it (step 2 above),
  and those a locked peer lists as done. At most 4096, the oldest dropped.
  A save whose hash is on it is deleted from the inbox and never taken in
  again. It goes with the main vault.
- **Peer keys.** Each owner device remembers the quick device keys of the
  vault's other devices that a locked session told it (`keys` below),
  beside its main vault in `peers.json` (`{"v":1,"keys":["<b64>",...]}`,
  oldest first, at most 8, never its own). They go with the main vault.
- **Peer notes.** A locked save of the main vault seals its unsynced note
  (APP-UI "Locked home") to the device's own key as before and also to each
  peer key, kept beside the item as `<item>.notes`:
  `{"<key id>":"<b64 sealUnsyncedNote(peer key, the same note)>",...}`.
  A key id is the hex of the first 8 bytes of SHA-256 of the key's X9.63
  bytes. They travel with the save as `notes` (an object per save, `{}`
  when none; at most 16 entries of at most 4096 characters) and go
  wherever the item goes. So another device lists the save just as the
  device that made it does. A save made before the two devices first met
  has no note for the other, which lists it as "Saved on <name>".

1. G, locked, sends `sync_hello` (`"unlocked":false`) and `device_hello`
   as for an unlocked host.
2. H, locked, deletes from its inbox the saves in G's `done` and adds
   them to its own done list, then keeps a copy of every save in G's
   `saves` that it has neither (by hash) nor on its done list, with its
   blob id and `notes` beside it. First it remembers G's `keys` (G's own
   key and those G knows), minus its own. A kept copy's note is the
   entry in its `notes` under H's own key id, as G sealed it; without one,
   H writes one of its own, sealed to its own
   quick device key: `UnsyncedNote(site: <G's name from device_hello, or
   "another device" when empty>, username: "", kind: "carried", at: now)`
   (a locked device knows no other device's name but this one).
   H→G `{"t":"inbox","saves":[...],"blobs":[...],"notes":[...],"ids":[...],"done":[...],"keys":[...],"name":"<H's device name>"}`
   with its own inbox, blob ids, notes, done list and keys (its own, then
   its peer keys) in the same form, and its `tc` as on any host's first
   message.
3. G does the same with H's `inbox`.
4. Each side then asks with `blob_want` for the blob ids of the copies it
   kept that are not in its blob store, and answers the other's
   `blob_want` from its blob store, as on a link. A blob is kept only if
   it was asked for and its hash is its id.
5. While both stay open, either side sends a new `inbox` (only what is
   new since its last one: saves the other did not get yet, and new done
   hashes) when its inbox or done list changes, checked at most every few
   seconds. An inbox bigger than one message (256 saves, or a third of a
   frame) goes a message at a time: what the other side has is left out
   before the limits, so every save gets its turn. Pings and `bye` as for a locked device of the vault. Neither
   side's own saves are deleted by this session: only an unlock or an
   unlocked host takes them in.
6. A side that could not write a copy it wanted (its storage refused)
   ends the session, a host after its own `inbox` has gone. The other
   side counts what it sent as held there for as long as a session
   lasts, so only a new session offers that copy again ("Coming back
   after a session ends").

Such a session shows no "Synced <time>" on either device: nothing reached
a vault. Only the unsynced count follows what each now holds (APP-UI).

The store marks a copy as carried, in the clear beside the item (with its
blob id), so no key is needed to tell copies apart. A copy is not a save
of this device for the daily reminder: it counts only this device's own. The locked home lists a copy
with a peer note as the saving device does, one without as "Saved on <name>", without a site (APP-UI). A copy cannot be found by
Get: it is sealed to the vault, and the device that made it is the only
one whose quick store has it.

### Changes by way of a locked device

A locked device that only meets other locked ones gets the vault's records
from them ("Records while locked"), but records are ciphertext: it cannot
count or list what changed. An unlocked device can, for the device's
`seen` and `mine` (SPEC.md 6.26). So locked devices pass those up to an
unlocked one and its answer back down.

- **Ask.** `{"key":"<b64 X9.63 quick device key>","seen":<Unix seconds>,"mine":["<id>",...],"have":["<tag>",...],"from":<Unix seconds>}`:
  what a locked device last saw and had, as its `device_hello` says it
  (`mine` its newest 512; `have` and `from` left out when not known, and
  dropped when `from` is after `seen`). A device keeps the asks of the vault's other
  locked devices beside its main vault, going with it (at most 8, the
  oldest dropped; never its own). One the device said itself (its
  `device_hello`, or `seen` and `mine` in its `inbox`) replaces the one
  kept; one passed on replaces it only with a later `seen`, or the same
  `seen` and more ids, or the same `seen` and a `from` where the one kept
  has none.
- **List.** `{"to":"<key id>","seen":<the ask's>,"at":<Unix seconds>,"news":<n>,"changes":["<b64 sealUnsyncedNote(that key, note)>",...],"ats":[<Unix seconds>,...],"n":<count>}`:
  an unlocked device's answer to an ask, `news` and `changes` exactly as
  it would send that device in a `device_package`, made at `at` by its
  own clock. `ats` runs beside `changes`: when each note's change or use
  happened; the first `n` notes are changes, the rest uses. With them the
  device the list is for can use one made for an earlier `seen`, with no
  key: it keeps the notes whose time is after its `seen` now, and counts
  those among the first `n`. A list with no `ats` (a device from before),
  or with a count that differs from `changes`, is only for the exact
  `seen` it names; except one with `news` 0 and no `changes`, which says
  nothing changed since its `seen` and so nothing since any later one. A device keeps the lists it carries with the asks (at
  most 8, the newest `at` of each `to`; one whose `seen` is after the
  `seen` of the ask kept for that device is dropped, and not kept).

Where they go:

1. `device_hello` and `inbox` carry `"asks":[<ask>,...]`, the asks kept,
   and `"relay":[<list>,...]`, the lists carried. `inbox` also carries the
   sender's own `"seen"` and `"mine"`, with `"have"` and `"from"` when known (its key is the first of `keys`).
   After the first message of a session each goes again only when it
   changed. `device_more` carries `asks` when they changed since the
   hello, with no saves if none are new; a host from before ignores it.
2. An unlocked host answers every ask but the guest's own: its
   `device_package` and `device_same` carry `"relay":[<list>,...]`, and,
   with `changes`, `"at":<Unix seconds>` for the guest's own list. A
   change in any of those lists sends a new `device_same`, as a change in
   the guest's own does.
3. A device takes a list whose `to` is its own key id as its count and
   notes when `seen` is its `seen` now, or earlier with `ats` (then less
   what it has seen since) or with nothing in it, and `at` is after the `at` of what it keeps;
   any other list it carries. A list dated more than an hour
   ahead of its own clock is dropped. What an unlocked host says to the
   device itself is always taken, and its `at` kept if later (a host from
   before sends none: the device's own clock).
4. The unlock that moves `seen` on drops the count, the notes and their
   `at`, as before; the device's next `device_hello` or `inbox` says its
   new `seen`. A list for the old one stays where it is carried until a
   newer one replaces it: with `ats` it still tells the device what it
   has not seen.

### Lists kept for the other devices

A list above is made only while a locked device is in a session with an
unlocked one, or by way of a device that was. So that a locked device
hears what changed with no device unlocked at all, an unlocked device
makes the lists ahead and keeps them:

- While its main vault is unlocked, on every change to it and once more
  as it locks, a device makes a list for each ask it holds, and for each
  quick device key it knows with no ask: for those `seen` is 30 days
  back, cut to the day, and `mine` is empty. It keeps them with the lists
  it carries, under the same rules.
- An unlocked host keeps the asks a session tells it (the guest's own
  from its `device_hello`, and `asks`) as a locked device does.
- After it locks, the device hands the lists over in `inbox` and
  `device_hello` (`relay`) like any it carries. The device a list is for
  takes it by rule 3; `ats` leaves out what it has seen since.

Nothing new is told: a list is sealed to the device it is for, and the
device holding it sees a count and how many notes, as with any carried
list.

### Uses told by a locked device

A login used on a locked device (copied or revealed from a locked Get, or
filled) goes into its activity box, sealed to the vault ("Locked uses"):
only an unlocked device can read that, so with every device locked the
others would not hear of it. The device therefore also tells them itself:

- **Use.** `{"to":"<key id>","at":<Unix seconds>,"note":"<b64 sealUnsyncedNote(that key, note)>"}`:
  the note is `{site, username, kind "used", at, by}`, sealed to the quick
  key of the device it is for; `by` is the name of the device that used
  it (Apple: the name the app last kept in its shared container, so the
  AutoFill extensions say it too; empty before the app first ran). At a use while locked, a device makes one
  for each quick device key it knows of the vault, and keeps them with
  the asks and lists (at most 64, the newest; none older than 30 days).
- `device_hello` and `inbox` carry `"uses":[<use>,...]`: every use held.
  After the first message of a session they go again only when they
  changed. A device holds the uses a session brings for other devices
  and passes them on the same way; an unlocked host ignores them (it
  reads the activity box, and its lists say the use).
- A device takes a use whose `to` is its own key id when `at` is after
  its `seen` and not more than an hour ahead of its clock: at most 20,
  the newest, kept beside the main vault. They count as notes for the
  locked home's line and are opened with the list: under "Used", each
  login once at its newest use, left out when the list has it as a
  change. The unlock that moves `seen` on leaves them out.

A device in between learns that a device used something and when, never
what.

A list is sealed to the key it is for and not signed, like a device
package: what vouches for it is that every session it crossed is pinned to
the vault's roster. A device in between reads `to`, `seen`, `at`, `news`
and how many notes there are, never a site or username. Any number of
locked devices may stand in between; each hop is a session of its own.
A device from before this sends and keeps neither, and shows "Updates from
your other devices" as before (APP-UI).

### Records while locked

Every change reaches every device of the vault, locked or not, by any path
between them: a device keeps sending what another lacks for as long as it
is online. A locked device cannot open its slot, but the log is only
ciphertext, hashes and signatures, so it keeps two plain copies beside its
main vault, outside the slot:

- **Log copy** (`main.log`): `VaultLog.toBytes()` of the main vault's log,
  written whenever the main vault's slot is saved (an empty log when the
  vault is set up). It says nothing the vault's slot file does not, except
  how many records there are and their sizes, which the device package and
  the quick store already show roughly. The decoy vault never has one.
- **Inbox log** (`inbox.log`): the records of the main vault that came
  while locked, `VaultLog.toBytes()`. Added to with `VaultLog.apply`, which
  checks every retirement's signature against the vault's public key, as
  on a link; a part with a bad one is dropped whole. At an unlock of the
  main vault it is merged into the slot's log (`apply` of its delta for
  the slot's summary) before the first reconcile, with the locked saves,
  and then deleted: only once the slot is saved, and only if it is still
  the log that was merged. Records that come in the locked role once the
  main vault is open (a session still open during the unlock, or ended
  just after it) do not wait for the next unlock: the open vault takes
  the inbox log in the same way (`apply` of its delta for the vault's
  summary, a reconcile, the links told) as each part arrives and after
  each of its changes, and deletes it under the same two conditions.
  Otherwise the vault would show saves the other devices had already
  settled until it was locked and unlocked again. When a merge fails the
  inbox log stays for the next change or unlock, which merges it again;
  what the vault has is skipped there, and the devices that sent the
  records send them again meanwhile. One that cannot be read at all
  holds nothing and is deleted.

What a device **holds** is the log copy with the inbox log merged in
(unlocked: the session's log). On every session between two of the
vault's own devices that is not a link (a locked device with an unlocked
host, either side; two locked devices, either side), each side sends

`{"t":"log_summary","summary":"<b64 VaultLog.summary() of what it holds>"}`

after its first message (the guest after `device_hello`, a locked host
after its `inbox`, an unlocked host as it starts), and again whenever
that changes (unlocked: at every reconcile; locked: checked every few
seconds). The other side answers with what that summary lacks:

`{"t":"records","delta":"<b64 delta part>"}`, one per part of
`deltaPartsFor(summary, MAX_FRAME / 2)`.

A summary lists every id the log ever held (230 KB for a vault of 1,300
records), and after an unlock it changes many times. So a `log_summary`
also carries `"more":1` (this side reads `log_more`), and to a side whose
`log_summary` said so, a change is sent as

`{"t":"log_more","summary":"<b64 summary of only the ids that are new>"}`

instead: the ids its records and its retirements gained since the last
`log_summary` or `log_more` it sent on this session. The receiver adds
them to what that side said before and answers with what the whole now
lacks, sending nothing when that is nothing; a `log_more` with no
`log_summary` before it is left alone. A summary that lost an id (another
log) is sent whole, as is every summary to a side that did not say
`"more":1` (a device from before this).

A locked side keeps what is new to it in its inbox log; an unlocked host
applies it to its log (as a link's delta, waiting until its first
reconcile when the session is not ready yet) and its links pass it on. A
device whose log copy was never written sends no `log_summary` until its
next unlock writes one, so it is not sent the whole vault.

So a change made on an unlocked device reaches a device that was away when
any device that holds it, locked or not, next meets it; and a locked
device's next unlock has it at once, with or without the device that made
it.

### A member, while locked

A member's saves reach a locked owner device too, which carries them to an
unlocked one:

- **Kept members.** An unlocked main vault writes its phone members (id,
  identity key, device key, and `"bot":true` for a bot; never a name) into the roster copy beside the
  main vault (`"members"`), and an unlocked host sends them to a locked
  guest with every `device_package` / `device_same`. Each also has `"at"`,
  when it was added or its key last changed, and beside the list goes
  `"membersGone":{"<member id>":<when>}`, the members the owner removed (the
  latest 256), both from the sharing record. An unlocked host may not know
  yet of a member added or removed on another device, so a locked guest does
  not put the heard list in place of its own: it joins the two, for each
  member whichever is later (`join_member_lists`). An older list then neither
  brings a removed member back nor drops a new one. A list without
  `membersGone` (26.9 and earlier) takes the place of the kept one, but
  brings back nobody the kept one knows was removed. The device's own vault,
  once unlocked, writes the list anew. A locked host pins
  them with its roster. A Mac account member goes through the shared
  folder as before and is not kept.
- **A locked host.** After `sync_hello` from a kept member (`mark` the main
  vault's, `member` its id), it takes `share_hello` (the `key` must be the
  kept one, else `sync_none`), keeps each save in `saves` that is neither
  in its inbox (by item hash) nor on its done list as a carried copy
  marked with the member's id (in the item's meta, `"member":"<id>"`). Its
  note is the one in the hello's `notes` sealed to this device's key, so the
  locked home shows the site, username and add or edit; without one, "Saved
  on <the hello's name>". The rest of that save's notes go on with the copy
  as its peer notes, to the vault's other devices. It answers
  `{"t":"share_held"}` and closes, unless the hello carried asks for a
  code ("A member asking for a code") or for logins ("A member asking for
  logins", "A locked owner device"). It never sends a package, and never
  a blob: a `blob_want` from a member gets `blob_none` for each id.
- **Carrying.** A member's copy travels between locked devices like any
  carried save, with `members` beside `saves` in `device_hello` and
  `inbox` (the member id, or `""` for the vault's own devices).
- **Taking in.** An unlocked host takes a guest's saves marked with a
  member through the member checks ("The owner taking in a member's
  saves": `memberSaveAllowed`, then the shared ids), each by what that
  member gets, the others as before. A save of a member the owner removed
  (`memberRemoved`) is dropped: the locked device had not heard. One whose
  member is not known here (it may be new) goes by the default.
  At an unlock the device's own member copies wait for the session's first
  reconcile and are then taken in the same way, and settled (done list).
- **The member** keeps every save until an unlocked owner device takes it
  (its `share_package`, as before). `share_held` only ends the session; it
  sends them again at its next session with any owner device.
- **Any network.** A member keeps its owner devices' tailcat addresses in
  its membership (`"tcs"`, by device id): the share code's, those on the
  `share_package` that answered the join, and the `tc` an owner device
  sends on its first message (every host does, to a member too). Beside
  that `tc` the host sends the vault's other devices' addresses it knows
  (`tcs`, unlocked: the slot's; locked: the copy beside the roster),
  stamped as in "Gossip, newest first", and the member keeps the newest
  for each device in its roster. It dials them like an owner device dials
  its peers (`autoDialMs`), one session per owner device. So vulti-agent,
  always on, reaches every owner device, not only the one whose share
  code it took, whenever that device has Vulti open, on any network.

### Two queues

What a person is waiting on must not wait for sync. Every channel has two
queues of messages to send:

- **Priority**: a one-time code's or a CVV's piece and its acknowledgement
  (`code_piece`, `code_piece_ack`), a member's ask for a code and its
  answers (`code_ask`, `code_give`, `code_declined`, `code_ask_end`,
  `code_ask_done`, `code_ask_fwd`), and the ask to open the camera
  (`scan_ask`, `scan_ask_end`).
- **Sync**: everything else.

One frame is with the network at a time. When it has left, the next is the
oldest priority message, and a sync message only when no priority message
waits. A message is sealed as it leaves its queue, so frames are still
sealed in the order they are sent, and nothing changes for the receiver:
a priority message waits for one frame at most, never for a vault's worth
of records.

The same order holds around a session:

- A device with a priority message to send dials every device of the vault
  it has no session with at once (and looks again for it on the local
  network), not at the next round.
- A host with one waiting says `"now":1` in its `offer`; a guest that reads
  it, or has one waiting itself, does not hold back 3 s for the other side
  to connect first.
- When a session opens, a host sends what waits before its own first
  messages (the package, the inbox, `log_summary`); a guest right after
  `sync_hello` and `device_hello`, which say what the session is.

### One-time code pieces

By default a locked device needs a second device to show a one-time
code. A full session can show it locally (SPEC 6.23).
A device package carries the receiving device's piece of each code (its
roster id in `piece`), never the whole code, unless the login keeps its
code on one device (`alone`).

After a Get or a fill that found logins with a piece (on the home screen,
from the browser extension, or from the system's AutoFill), the device sends, on every automatic session it
has open with another device of its own vault (a locked device with an
unlocked host, either side; two locked devices, either side; a link
between two unlocked devices), for at most 3 of them; when the Get found
several logins, only for the one the user then opens from the list (or
the browser extension fills; Android's AutoFill cannot tell which login
was picked, so it sends for each it offered, at most 3):

`{"t":"code_piece","id":"<UUID>","host":"<site>","username":"<username>","totp":{"secret":"<base32 piece>","piece":<1-255>,"issuer":"...","account":"...","digits":<6-8>,"period":<seconds>,"algorithm":"SHA1"|"SHA256"|"SHA512"}}`

A card's CVV (SPEC.md 6.24) uses the same message with `"fixed":true` in
`totp` and the card's `itemTitle` ("ANZ Visa •• 4242") as `host`, its cardholder as
`username`; the joined secret is the CVV itself, not a TOTP key.
Never on a member's session, and never a whole code (a member can receive current and next codes after approval, see "A member asking for a code"). The receiver drops
anything malformed (no site, a piece out of 1 to 255, digits out of 6 to
8, a secret empty or over 256 characters), keeps the piece in memory only
for ten minutes, and shows "site · username · 2FA" with **Show code**
(APP-UI) ahead of anything else: over any screen, or, where a form or
another sheet is open, as soon as it closes.

**Until each device has shown it.** The receiver acknowledges a piece only
once it was shown there (Show code gave the code) or set aside (Done, or
another login's ask took its place):
`{"t":"code_piece_ack","id":"<id>","device":<its roster id>}`, on every
session and link it has open then, and again on any session the piece
comes over later. The sender keeps each piece in memory for ten minutes
from the Get with the roster's other device ids, and sends it again on
every session with one of them that starts in that time (after that
session's first message), until every one of them has acknowledged it; so
a device that was locked or had Vulti closed gets it when Vulti opens there
and syncs, and one device showing it does not stop it for the others. An
acknowledgement without `device` ends it for all. A piece whose `id` already came shows nothing again: before it was
shown it is not answered, after, it is only acknowledged again.

**The code sent back.** A `code_piece` may carry `"back":true`: a code
field waits on the sender (the AutoFill sheet on Mac or iPhone, or the
browser extension's fill). The receiver then offers **Send code** and **Deny**.
Send code (the one user check and join of Show code; an unlocked device
uses the vault's code) answers, on every session and link open with the
vault's own devices and again on each that opens in the next 60 s:

`{"t":"code_piece_code","id":"<the piece's id>","code":"<6-8 digits>","until":<Unix seconds, the end of its period>,"period":<seconds>,"next":"<the next period's code>"}`

Deny answers `{"t":"code_piece_code","id":"<id>","declined":true}` the
same way. The sender takes one only for an id it sent with `back` in the
last ten minutes (kept apart from the acknowledgements, which come just
before it), keeps the first code it gets, and uses `code` while it has
more than 3 s left, then `next`. Never a secret.

**Shown on both.** After a Get in the app the piece carries `"both":true`
instead: no field waits, but the code shows on both devices. The receiver
shows **Show code** (a CVV: **Show CVV**) and **Done** as for any piece; Show
code shows it there and answers with the same `code_piece_code` (a CVV:
`{"t":"code_piece_code","id":"<the piece's id>","code":"<the CVV, 1-16 characters>"}`,
with no end), on the one session or link the piece last came over, before
its acknowledgement, and on no other. If that session was cut, the piece
comes again on the next one (it is not acknowledged) and is answered there.
Done answers nothing. The sender takes one only for the id of a piece it sent
so in the last ten minutes, keeps the first, in memory only, and shows it in
its latest Get of that login or card: a code until its next one ends, a CVV
while the ten minutes last. An older app ignores `both`: the code shows only
there. Show code on a piece with `back` answers it as Send code does.

A device that does not know `back` shows the code to be typed; one that
does not know `code_piece_code` ignores it.

**From an AutoFill extension** (iOS, macOS: another process, without the
app's sessions): after a fill, the extension adds the pieces to
`codes-out.json` in the shared container (`[{"id","host","username",
"totp","at"}]`, at most 3 per fill and 10 in all, none older than ten
minutes; `"back":true` on a piece whose code the extension's sheet waits
for) and posts a Darwin notification named for the app group. A code that
comes back for such a piece the app leaves in `codes-in.json`
(`{"v":1,"codes":[{"id","code","next"?,"until","declined"?}]}`, the newest
ten, none older than a minute past its period), which the Mac sheet reads
until it has it. The app
takes the file at launch, when it comes to the front and on that
notification, sends what it holds as above (with those ids) and removes
it. A suspended iPhone app is not woken: the piece goes when Vulti next
comes to the front, within the ten minutes. Android's AutoFill runs in the
app's process and sends at once.
Show code takes one user check, reads its own piece for that
login from its quick store and joins the two (`totp_join`); an unlocked
device uses the vault's code. A device that does not know these messages
ignores them and never shows the ask.

### A member asking for a code

A member never holds a one-time code's secret or a piece of it (SPEC.md
6.23). It can ask the owner's devices for the current code of a shared
login whose package says the owner keeps one (`owner_code`), and the owner
answers on a device of their own (SPEC.md 6.29).

**The ask.** The member (its app, its browser extension or vulti-agent)
makes `{"id":"<UUID>","host":"<site>","username":"<username>","agent":"<name>"}`
(`agent` only from vulti-agent: the name it joined with). It is open for
2 minutes or until answered. It goes:

- in `share_hello`, as `"asks":[...]`, on every session with an owner
  device that starts while it is open (the member dials every owner device
  it knows at once when it asks);
- as `{"t":"code_ask", ...the ask}` on every member session already open
  then (an unlocked owner keeps one open).

**An owner device** takes an ask only from a current member (unlocked: in
`SharedState.members`, the pin and key as for `share_hello`; locked: a kept
member) for a login it can tell is shared with a code: unlocked, from
`sharedLogins`; locked, from the roster copy's `"codeLogins"` (hex
SHA-256 of `host + "\u0000" + username` for each shared login with a code,
written with `"members"` while unlocked, and sent with `"members"` beside
each `device_package` / `device_same`; never a site in the clear).

`host` is compared whole, subdomain included, as one username can be on two
subdomains of a site (`code_site`): the login of exactly that host; with
none, for a bare site (`google.com`, all a member's Get knows) the site's
only shared login of that username, or none if there are several; for a
subdomain, the login saved for the whole site. Never another subdomain's.
For the bare site, `"codeLogins"` also has the hash of
`"*." + site + "\u0000" + username` for each login on a subdomain that is
its site's only one of that username. What is shown and answered is that
login: a locked device takes the code from its quick store by the same
rule, and says it has none when it cannot tell which. At
most one open ask per member and login, and 10 per member an hour; others
are dropped with no answer. A locked host that took an ask answers
`{"t":"share_held","asks":["<id>",...]}` and keeps the session open until
it has answered them all or 2 minutes pass, instead of closing; the member
keeps a session open while the host holds one of its open asks, or one it
sent there since as `code_ask`. A session that ends with such a `code_ask`
still open (the host had just answered the last ask it held, and closed)
is started again at once, so its `share_hello` carries the ask.

**Passed on to the owner's other devices.** An owner device that takes
an ask from the member itself sends
`{"t":"code_ask_fwd","id","host","username","agent"?,"member":"<name>","left":<seconds>}`
(`left`: the seconds the ask has left, at most 120) on every session and
link with the vault's own devices (the ones code pieces use), and again on
each such session or link that opens while the ask is still open and not
answered, with `left` counted down; it also connects again at once to each
device of the vault it sees with no session open. So whichever of the
owner's devices is picked up next shows the ask, even one the member could
not reach. A device that gets it takes it for `left` seconds only if it
knows the login as shared with a code (as for an ask from the member:
unlocked, `sharedLogins`; locked, `"codeLogins"`), and never twice (the
same `id` from the member too is the same ask). Its Send code and Decline
go as below; the device that holds the member's session passes the answer
on. When the member ends an ask there (`code_ask_end`), that device sends
`{"t":"code_ask_done","id"}` (no code, no `declined`) to the vault's own
devices, and they drop it. An older device ignores `code_ask_fwd`.

A device keeps the answer to an ask for 2 minutes and sends it when the
member brings that `id` again. That holds too when the member has not
brought it there yet: the ask was answered there, or heard answered
(`code_ask_done`), while only another device of the vault had passed it
on. The first member to bring the `id` then is the one that gets the answer.
It goes only for the same login (`host` by the rule above, and `username`), and only if the login is
still shared with that member (a locked device can tell only that it is
shared). A device the ask itself never reached keeps a decline, not a code.

The device shows the ask first, over anything, until answered: "<member>
asks for the 2FA code · site · username" (with "<member>'s agent (<agent>)"
for one from vulti-agent), **Send code** and **Decline**.

**Send code** takes one user check, then:

- **Unlocked, or a code kept on one device** (`alone`): the device works
  out the code itself.
- **Locked:** the device sends its piece as a `code_piece` (as in
  "One-time code pieces", its bookkeeping and resending too) with
  `"ask":{"id","member","agent"}`, and connects again at once to each
  device of the vault it sees with no session open, so each gets it now. A device of the vault that gets it shows
  "Send <member> the 2FA code? · site · username" with **Send code** and
  **Decline**; its Send code (one user check) joins its own piece with the
  one that came (`totp_join`), as for Show code. A device that has the
  same ask from the member and gets the piece before answering does the
  same: the first Send code there sends the piece, the second makes the
  code. So a locked owner always needs two of their devices.

The device that made the code sends `{"t":"code_give","id":"<id>","code":"<digits>","until":<Unix seconds>,"period":<seconds>,"next":"<digits>"}`:
the current code, the end of its period, and always `next`, the
following period's code, good until `until + period`. The member shows
both and uses the one still good when it is typed in. (An older device
sent `next` only with under 5 seconds left.) It goes on
the member session that holds the ask, and records `code_given` (site,
the member's name) in the activity log. It also sends
`{"t":"code_ask_done","id":"<id>","code","until","period","next"}` on every session
and link with the vault's own devices, and again on each such session or
link that opens within 2 minutes (the ask's lifetime), so a device that
was in the background drops it too; a device that gets it and holds a
session with that member for the ask sends the member the same
`code_give`, and every device drops the ask and its prompt (taking the
same `code_ask_done` again changes nothing). **Decline**
sends `{"t":"code_declined","id":"<id>"}` to the member, and
`code_ask_done` with `"declined":true` to the vault's devices, sent again
the same way.

**The member** takes the first `code_give` or `code_declined` for an open
ask and ignores the rest; it sends `{"t":"code_ask_end","id"}` on its other
owner sessions, and a device that gets it drops the ask. The code is kept
in memory only, until `until` (or the next period's end with `next`).
An ask with no answer after 2 minutes ends as "no answer".
While it waits, the member dials and checks its sessions as for an ask for
logins (below).

Unknown messages are ignored, so an older owner device just never shows
the ask, and an older member never sends one.

### A member asking for logins

The wire side of Ask first (SPEC.md 6.33). It runs beside "A member asking
for a code" on the same member sessions.

**The ask.** vulti-agent makes
`{"id":"<UUID>","logins":["<entry id>",...],"purpose":"use"|"change","reason":"<at most 200 characters>","agent":"<name>"}`,
1 to 50 ids of ask-first logins and secret keys from its package, open for 10 minutes or
until answered. It goes in `share_hello` as `"login_asks":[...]` on every
session with an owner device that starts while it is open, and as
`{"t":"login_ask", ...the ask}` on every member session open then. One
open ask per member; a new one replaces it (`login_ask_end` for the old).
While an ask of its own waits (this one, or one for a code), a member dials
the owner devices it has no session with every 10 seconds, not every 60, so
one that was just unlocked shows the ask.
An app closed without a word leaves its session open on the member, with
nothing behind it. So a member also checks each open one: with the ask, and
after 10 seconds with nothing received while the ask waits, it sends
`blob_want` for an id no file has (64 zeros). Every host answers `blob_none`
at once, locked or not. With nothing received for 6 seconds after a check,
the member ends the session and dials again.

**An owner device** that is unlocked takes it only from a current
member that is a bot, and keeps only ids that member gets and has ask
first (`memberLogins(...).askFirst`: its ask-first logins when `ask` is on,
and its shared secret keys either way); none left: dropped. At most 10 per
member an hour. A locked one: "A locked owner device" below. It shows the ask as it shows a
code ask, until answered: "<member> wants <n> logins" (purpose use) or
"<member> wants to change <n> passwords" (change), the reason under it in
quotes as the bot's words, then one row per login (site, username; for
change its health line) with a box, all ticked, and **For** 1 day
(selected), 1 week, 1 month (30 days) or 1 year (365 days). **Allow** (one user check) and **Decline**.

**Allow.** The device reads the ticked logins from the unlocked vault and
seals them to the member's key:
`sealLoginGrant(member.key, LoginGrant(id: <ask id>, member: <member id>,
until: <Unix seconds>, purpose, logins: [grantItem(entry)]))`: a login's
`GrantLogin(id, host, username, password, notes)`, a secret key's
`GrantLogin(id, kind: "secret", title, keyType, password: <its secret>,
passphrase, public)`; and sends
`{"t":"login_grant","id":"<ask id>","grant":"<b64 sealed>"}` on the
member's session that brought the ask (if it has ended, on the next one
that member opens within the ask's 10 minutes). For each login allowed that
has a code the owner keeps (`ownerCode`, when the prompt showed it and
still), that message also carries its codes of the next five minutes:
`"codes":[{"id":"<entry id>","until":<Unix seconds>,"period":<seconds>,"codes":["<6-8 digits>",...]}]`,
and `"now":<Unix seconds>`, that device's time as it sends the message (each
time it sends it). The first is good until `until`, each one after it `period` seconds more, at
least 2 and at most 20 for a login. `code_given` is recorded for each. They
go to the member only: `login_ask_done` has none, nor does a `login_grant`
sent again with new values. An older member ignores `codes`; an older owner
device sends none. It sends
`{"t":"login_ask_done","id","member":"<member id>","at":<Unix seconds allowed>,"until":<Unix seconds>,"logins":["<id>",...],"keys":<how many are secret keys>,"purpose","grant":"<b64 sealed>"}`
on every session and link with the vault's own devices, again on each that
opens before `until`; a device that gets it drops the ask and its prompt
and keeps the grant's ids, end and purpose (no passwords) to show it, to
end it and, for a change, to answer that member's code asks. `grant` is
the same sealed grant, which it cannot read: a device holding the
member's session for the ask passes it on as `login_grant` (an Apple
device sends no `grant` and ignores it). **Decline** sends
`{"t":"login_declined","id"}` to the member and `login_ask_done` with
`"declined":true` to the vault's devices. Activity: `login_ask` (the
member, the count), `login_allowed` (the member, the count, the minutes)
or `login_declined` (the member).

The device also keeps the grant in the vault's sharing record
(`SharedMember.grants`: `MemberGrant(id, ids, keys, purpose, at, until,
ended)`, no passwords), which syncs as the rest of it does: a device that
unlocks takes the running ones from there, so they outlast a restart. Two
versions merge to every grant of both; one ended in either is ended; one
past `until` goes with the next change.

**A locked owner device** answers for quick access logins only.

- **What it keeps.** An unlocked device seals its bots to the device's quick
  key: `sealLockedBots(key, lockedBots(state, entries))`, one
  `LockedBot(id, name, key, logins)` per current bot with ask-first logins
  in quick access, those logins as in a grant. It is `locked-bots.bin`
  beside the vault's files, written again when it changes and removed when
  there are none or the vault is.
- **`device_bots`.** An unlocked host sends a locked guest of the vault
  `{"t":"device_bots","bots":"<b64 sealed to the guest's key, or \"\" for none>"}`
  before each `device_package`. A `device_package` on a session that
  brought none means the host has none to give (or is older): the guest
  removes its file.
- **Taking an ask.** Only while it has a `locked-bots.bin`, only from a kept member with `"bot":true` ("A member,
  while locked"), at most 10 an hour. The device shows it only for the vault
  in front and while no vault is open, with no name, site or count. It
  sends the bot nothing about it, and holds back `share_held` until the ask
  is answered or ends.
- **Review** opens `locked-bots.bin` with one user check
  (`openLockedBots`) and shows those asked for that are in it, and how many
  are not. It is dropped after 120 seconds, on an answer, when closed, when
  the app leaves the screen, at an unlock and when another vault comes to
  the front.
- **Allow** checks that the member and its key are still the kept ones,
  sends the same `login_grant` with the ticked logins and never `codes`,
  then `share_held`. **Decline** sends `login_declined`. Asked again with
  the same id, it gives the same answer.
- **The next unlock** puts the grants (`locked-grants.json`: ids, purpose
  and times, no passwords) in `SharedMember.grants` and the activity (at
  the time of the Allow, not of the unlock), once each. An ask still open then goes to the unlocked prompt.

**New values.** On each session with a bot, after the package, and whenever
the vault changes, an unlocked owner device builds what each running grant
gives now (`runningGrants(state, entries, memberId, now)`: its entries still
ask first for the member) and sends `login_grant` again, same `id` and
`until`, when that differs from what the session last sent.

**The member** opens the first `login_grant` for its open ask with its
device key, checks `member`, `id` and that every login is one it asked for,
and keeps it until `until`: over a restart too, stored only sealed to its
own device key. `codes` of the grant's own logins it keeps in memory only,
while it holds the grant and until they run out, each `until` moved by
its own time less `now` (a server's clock may be wrong); it uses the one good now
and sends a `code_ask` when none is left (or only the last, with 10
seconds or less). It takes them from the grant's first message that has them,
as one with the same grant and no codes may come just before. An ask that ran out unanswered still takes its grant. A
`login_grant` for a grant it holds, with the same `member` and `until`,
replaces the values of the logins it holds and adds none. It sends
`{"t":"login_ask_end","id"}` on its other owner sessions. A
package in which a login is no longer shared or is Always available, and
leaving drop it at once.

**End access.** Any owner device: `{"t":"login_end","id"}` on its
sessions with that member, kept and sent again on each that member opens
before `until`, and `{"t":"login_end","id","member","until"}` on every
session and link with the vault's own devices, each of which does the
same, once per `id`; and `ended` in the sharing record (a device that was
locked sets it when it unlocks); activity `login_ended`. Activity events of these
kinds carry the member's name in `name`, the count in `count`, the
minutes of a grant as text in `site` (`login_allowed`) and the site
(`login_used`); each app writes their lines itself. The
member drops that grant. A member reached by no one keeps it until
`until`.

**Uses.** The member counts each Get of a granted login and sends
`"login_used":[{"id","at":<Unix seconds>},...]` (at most 200, the newest)
in its next `share_hello` or `{"t":"login_used","used":[...]}` on an open
session; an owner device records `login_used` (site, the member's name),
once per login and hour.

**Change.** In the first 8 hours of a change grant (from `at`), an unlocked owner device answers a
code ask from that member for one of its logins with Send code at once,
no prompt (activity as for any code given); later, or locked, it asks as
usual.

Unknown messages are ignored: an older owner device never shows the ask;
an older member never makes one.

### Opening the camera on the other devices

When a device shows a code that another of the vault's own devices must
scan, the others open their camera by themselves, so nobody has to go
looking for Scan. The codes: **Unlock** (a locked device's code, and the
code an unlocked device hosts from its link status), **Rename vault**,
**Add device** (the first code, the one the other device that has the
vault scans; not the new device's, nor with the emergency key) and
**Export emergency key**.

- When the first such code of a run shows, the device sends
  `{"t":"scan_ask","id":"<UUID>","for":"unlock"|"rename"|"add"|"export","by":"<device name>","left":<seconds>}`
  (`left`: at most 120) on every session and link with the vault's own
  devices (the ones code pieces use), and again on each such session or
  link that opens while the run lasts, with `left` counted down; it also
  connects again at once to each device of the vault it sees with no
  session open. It goes before anything that locks the vault or pauses
  automatic sync for the run; sessions already open go on.
- **On a connection of its own.** Sessions may be closed (a locked
  device's ends after its sync) and the device showing the code takes no
  new automatic sessions while it runs, so it also connects, as an
  automatic guest, to every `auto=1` host it sees, and to each one that
  appears while the ask is open: steps 1 and 2 of "Opening an automatic
  session", pinned to the vault's own devices (its roster minus itself,
  locked or not), whatever the pause, the lower-id wait or the sessions
  open; then `scan_ask` (with `left` counted down), or later
  `scan_ask_end`, as its first message instead of `sync_hello`, and it
  closes. A host, locked or unlocked, that gets one of the two as the
  first message from one of the vault's own devices (not a member) takes
  it as from a session and closes; anything else as before. An older host
  closes at the unknown first message.
- **A code piece the same way.** The AutoFill code sheet (iPhone) has no
  session and its app is asleep, so it sends this device's piece of a
  code (`code_piece`, as on a session, with the id it left in the shared
  container for the app) as the first message of such a connection, over
  tailcat and iroh to each own device's kept address, all at once, once.
  It dials with a network identity of its own and proves the device with
  the device identity the app copies to the keychain its extensions
  share. A host takes it as from a session (it shows once per id; no
  acknowledgement goes back), and the app sends the same id again as
  usual when it next opens, which a device that showed it drops.
  With `"back":true` (a code field waits in the sheet) the connection is
  not closed: the host keeps it for two minutes or until the sheet closes
  it, and its `code_piece_code` (Send code or Deny, above) goes over it
  as well as over the sessions; one already given for that id goes at
  once. The sheet reads nothing else from it, takes the first code from
  any of its connections (a Deny only if no code comes), and closes them
  all. A host that does not know this closes after the piece, and the
  sheet says no code came. Every app keeps the connection so.
- **Over tailcat and iroh too.** A network may keep devices apart (only
  relayed links get through), so the device also dials each of the
  vault's own devices at the tailcat address it keeps for it (the same
  addresses and port automatic sync dials; with iroh on, the same dial
  goes over iroh), with the same scan-only exchange; one dial per device
  at a time, again every 10 s until that device took the ask, while it is
  open. `scan_ask_end` goes once to each of them the same way. A device
  that gets the ask both ways takes it once.
- When the run ends (every device scanned and it finished, Cancel, an
  error, locking), it sends `{"t":"scan_ask_end","id":"<id>"}` the same
  way and stops sending the ask.
- A device takes each `id` once, and not one with 1 s or less `left`. If
  the app is in the foreground and at rest, it opens the camera as its
  own **Scan** does: on the locked home screen with nothing open or typed,
  at once; on the vault list with nothing open, it first locks the vault
  as **Lock** does (an open vault does not take a vault's code). Busy
  (another screen, a sheet or form, a flow, just unlocked), it keeps the
  ask and opens the camera as soon as it is at rest, while the code may
  still be shown (`left`), unless `scan_ask_end` came first. It does not
  take an ask (it may come late, by a relay dial or a resend) if this
  device read a code since that code went up (`left` tells when), nor, on
  the list, if its vault was opened since: that scan or that unlock was
  what it asked for, and the vault is not locked again for it. A sync going
  on does not count as busy. On `scan_ask_end`,
  a camera it opened for that `id`, with nothing scanned, closes.
- An ask is over on a device once that device's own camera has read a
  code: a kept ask is dropped, and an ask whose `scan_ask_end` came
  first (it was still on its way by a slower path) is not taken. So a
  device that just unlocked by scanning the code is not locked again for
  the ask of that same code.
- The scan itself is unchanged: the user still points the camera at the
  code and approves as usual. Unknown messages are ignored, so an older
  device just does not open its camera.

### SSH asks

An SSH key two devices sign with (SPEC.md 6.31): the device `ssh` runs on
asks, another of the vault's devices answers. The messages go over every
session and link between two of the owner's devices, the ones code pieces
use, locked or not; never to a member.

```
asker -> all   {"t":"ssh_ask","id":"<UUID>","key_id":"<32 hex>","data":<b64>,
                "commitment":<b64>,"from":<device id>,"name":"<device name>","program":"<name>"}
other -> all   {"t":"ssh_signed","id":"<UUID>","device":<device id>,"answer":<b64>}
other -> all   {"t":"ssh_declined","id":"<UUID>","device":<device id>}
asker -> all   {"t":"ssh_done","id":"<UUID>"}
```

- `data` is the bytes to sign, at most 16 KiB; `commitment` is the
  asker's FROST commitment (`SshSignSession.commitment`); `answer` is
  what `SshShare.cosign` returns (`{"v3":{"c","s"}}`: the other device's
  commitment and signature share, hex). `name` and `program` are shown
  only, each cut to 64 characters.
- The asker makes the ask after its own user check, sends it on every
  open session and on each one that opens while it waits, and waits 60
  seconds. The first `ssh_signed` or `ssh_declined` ends the wait; then
  it sends `ssh_done`, and every device showing the ask puts it away. It
  has one ask open per key.
- A device that gets `ssh_ask` drops it unanswered unless `key_id` is a
  key in its own list (`ssh-keys.json`) and `sshDescribe` accepts `data`
  for that key. An id seen in the last 60 seconds shows nothing again.
  Otherwise it shows the ask, or answers at once under an allowance for
  that `key_id` and `from`.
- No message carries a share or a nonce. The asker checks the finished
  signature before using it, so a wrong `answer` only fails the ask.

Unknown messages are ignored, so an older device never shows an ask.

The item fields: `signer` is `two` or `device:<id>`; `key_id` is the 16
bytes as hex. Both, with `public_key`, are kept in the quick view of an
SSH item (device packages), so a locked device's list follows.

### A member

For a locked owner device as host, see "A member, while locked". With an
unlocked one: the same as steps 1, 3 and 4 of the `share` session (`share_hello`,
`share_package`, `share_done`), sent inside this session, with two
differences: a host never asks a question (a guest whose `member` the sharing
record says was removed (`memberRemoved`), or whose identity differs, gets
`share_removed` as before; one the record has never held, or whose key
differs, gets `sync_none`, keeps everything and tries again, because this
host may not have synced since another owner device added or changed it; a
guest takes `share_removed` only while its membership is still the one its
`share_hello` named, since it may have been removed and added again
meanwhile), and the guest **stores** the sealed package instead of opening it.
`share_package` here also carries, outside the seal, the package's
`"version"` and `"seq"`: the guest stores the package only if it is newer
(as in step 1 of "The package") than both the one waiting and the one in
use, and keeps it as `"VWS1"`, version and seq (8 bytes each, big-endian),
then the sealed package. The Get checks the package's own `version` and
`seq` again. `share_package` carries `blobs` here too, and the guest asks
for the ones it does not hold in `member/blobs/` with `blob_want` on this
session, the host answering by the `sharedBlobs` rule, all as in step 4 of
the `share` session; it does so whether or not it stored the package (the
package may be one it already has, with a blob still missing), and sends
`share_done` once those ids are settled. It cannot yet tell which stored
blobs the new package no longer names: the Get that opens the package
deletes them.
The next Get opens it and rebuilds the quick store under its own approval,
as for a Mac account member. On `share_done` the host updates `lastSeen`
and `synced` as for a scanned share. The host keeps the connection open and
sends a new `share_package` whenever `sharedDigest` changes (a file newly
shared changes it, so its blob id comes in that message's `blobs`). A host in its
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

## Co-signers

SPEC.md 6.35. A co-signer is a device that holds a key share at an id
from 6 to 15 and never the vault. Nothing here changes a message older
builds know: a device that does not know co-signers ignores the new
fields, and refuses the co-signer's handshake (it is not in its pins).

### What each side keeps

- **An owner device**, beside its main vault (`roster.json`, and in the
  slot at its next unlock): `"cosigners"`, a list of
  `{"id":6,"pin":"<b64 identity key>","key":"<b64 X9.63 P-256 device key>","name":"<name it gave>","at":<Unix s>,"gone":<bool>}`,
  and `"cosign_parts"`, the parts waiting for a co-signer after a key
  change (below). It never keeps a co-signer in `roster`, so nothing that
  walks the roster (pins of the vault's devices, code-piece
  acknowledgements, Add device, the emergency key) ever sees one.
- **The co-signer**, in a co-signer slot sealed under its device key
  (as a vault's slot is), one per vault it helps:
  `{"v":1,"id":6,"share":"<b64 KeyShare.toBytes()>","owners":{"1":"<b64 pin>",...},"names":{"1":"<device name>",...},"challenges":["<b64>",...],"pieces":{"<entry id>":{<totp>},...},"addrs":{...},"tcs":{...}}`.
  Its share is under the platform's "device unlocked" access class
  (SPEC.md 6.35); the rest under its device key like any slot.

**Gossip.** Over a link between two unlocked devices, each sends, after
its first message and again whenever its list changes,
`{"t":"cosigners","list":"<b64>","proof":"<b64>"}`: `list` is the JSON
`{"cosigners":[...],"cosign_parts":{...}}` as kept, and
`proof = cosign_proof(SHA-256("vulti/cosigners/v1" || list))`. The other
drops one whose proof `cosign_proof_ok` refuses: a link may have opened on
the other's word that it is unlocked, and a record from a locked device
could add a co-signer of a thief's. Each entry replaces the kept one with
the same `id` when its `at` is newer (or the same with a later `epoch`);
`gone` marks a removed one, kept so an older copy does not bring it back.
A device whose list this changed tells its other links. Two locked devices
say nothing of co-signers. The decoy vault sends none and takes none.

### Adding one (`cosign` QR session)

The owner's host, with its vault open, shows a QR of purpose `cosign` (or
sends it to its watch). Two owner members take part: the host, and the
first it has of these:

- **the emergency key** it holds in memory (a one-device vault being set
  up or opened with its code; any vault opened with the key): both parts
  are made here;
- **a linked device**, over the link that is open between two unlocked
  devices, with nothing for its user to do;
- **the other device after a scan**, as for an unlock.

1. **Over a link** (H, O), each message with `"run":"<uuid>"`:
   - H→O `{"t":"cosign_request","run","id":<new id>,"seed":"<b64 new_enroll_seed()>"}`
   - O→H `{"t":"cosign_ready","run","nonce":"<b64 32 random bytes>"}`. No
     answer in 3 s (an older device): the next link, then the scan.
   - once the co-signer has said hello (2):
     H→O `{"t":"cosign_key","run","key":"<b64>","pin":"<b64 G's identity>","name":"<name>","proof":"<b64>"}`,
     `proof = cosign_proof(nonce || id || H's id || seed || key || pin)`
     (one byte for each id)
   - O→H `{"t":"cosign_part","run","part":"<b64>"}`: one part for one
     request, and only if `cosign_proof_ok`. O never helps in the decoy
     vault or in a vault that is not its main one.
   - at the end H→O `{"t":"cosign_done","run","cosigner":{...}}`, or
     `cosign_end` when the run failed. O refuses with `cosign_none`, and the
     link stays open.

   **After a scan**, on their `unlock` session: H→O
   `{"t":"cosign_request","challenge":"<b64>","id","seed"}`; O checks the
   challenge as for an unlock and answers `cosign_ready` (the scan is the
   approval) or `denied`; then `cosign_key` (no `proof`), `cosign_part` and
   `cosign_done` as above, without `run`.

   A part is `seal_enroll_part(enroll_part(share, [host, other], id, seed), key)`.
   O keeps the co-signer only with that `id`, `key` and `pin`.
2. The co-signer scans the QR (`readOffer(qr).purpose == cosign`), shows
   "Be a co-signer for <host name>?" and, at **Be a co-signer**, answers
   the handshake unpinned (`allowedPeers` null, as a new device does).
   G→H `{"t":"cosign_hello","key":"<b64 its device key X9.63>","name":"<name>"}`.
3. H→G `{"t":"cosign_enroll","id":<id>,"public":"<b64 publicShares()>","parts":["<b64 sealed>","<b64 sealed>"],"challenges":["<b64>",...],"owners":{"<id>":"<b64 pin>",...},"names":{...},"addrs":{...},"tcs":{...},"pieces":[...],"vault_key":"<b64 vaultPublicKey()>","mark":"<vault mark>"}`.
   `mark` is the real vault's, which the vault's asks will name; an older
   host sends none, and the co-signer then keeps the first it hears.
   `challenges` are the real vault's and the decoy's unlock challenges in
   random order; `pieces` as in "Code pieces" below.
4. The co-signer opens both parts (`open_enroll_part`), makes its share
   (`enroll_cosigner`), checks `vaultPublicKey()` against `vault_key` and
   the QR, saves its slot, then G→H `{"t":"cosign_saved"}`; or
   `{"t":"error","reason":"..."}`.
5. Each owner device adds the co-signer to `cosigners` (`at` now) and
   gossips it. An older entry of the same device, under another id, becomes
   `gone`. The host and the other device do so at `cosign_saved`.

Nothing locks and no share changes: the epoch stays.

### The co-signer's sessions

A co-signer never hosts. While Vulti is in the foreground and its device
is unlocked, it browses `_vulti._tcp` (`auto=1`) and dials every owner
device it keeps an address for, every 60 s, exactly as an owner guest
does ("Opening an automatic session"), pinned to `owners`. Its hello:

`{"t":"sync_hello","mark":"<vault mark>","device":<its id>,"unlocked":false,"member":"","cosigner":true}`

An owner host (locked or unlocked) whose `cosigners` has that id, with
that pin and not `gone`, keeps the session open with pings and answers
nothing else; any other host answers `sync_none`. An owner host adds the
pins of its co-signers to its `allowedPeers`. On that session:

- **Unlock.** O→C `{"t":"cosign_unlock","id":"<uuid>","challenge":"<b64>","epoch":<n>,"mark":"<vault mark>"}`.
  A co-signer of two vaults finds the vault by the challenge. `mark` is
  always the home's real vault's, also when the challenge is the decoy's
  ("Homes"). When it is the mark of another vault the co-signer helps,
  the answer is `cosign_none` / `"challenge"`; one it does not know, or
  none, changes nothing.
  The co-signer checks: the challenge is one of `challenges`; Vulti is in
  the foreground; the share opens (its device is unlocked); the nearby
  check passes (below). Then C→O
  `{"t":"cosign_partial","id":"<uuid>","partial":"<b64 cosign_unlock(...)>","near":"uwb"|"ble"}`,
  else `{"t":"cosign_none","id":"<uuid>","reason":"epoch"|"locked"|"far"|"challenge"}`.
  The owner device combines it with its own partial
  (`Vault.unlock(share_with_cosigner(share, id).publicShares(), [own, theirs])`)
  and sends nothing back. It asks every co-signer session it has at once,
  takes the first partial and waits at most 3 s, then shows its QR.
- **Code.** O→C `{"t":"cosign_code","id":"<uuid>","entry":"<entry id>"}`;
  C→O `{"t":"cosign_piece","id":"<uuid>","totp":{<as code_piece>},"near":"uwb"|"ble"}`
  or `cosign_none`. The owner device joins it with its own piece
  (`totp_join`) and shows or fills the code. At most 3 s, then the code
  ask of "One-time code pieces".
- **Pieces.** An unlocked owner device sends, on such a session,
  `{"t":"cosign_pieces","pieces":[{"entry":"<id>","totp":{...}},...],"mark":"<vault mark>","vault_key":"<b64 vaultPublicKey()>"}`
  (`cosigner_pieces(entries, id)`, all of them, at most 4096) whenever
  they differ from what it last sent this co-signer. The co-signer
  replaces what it keeps for that vault, never another's. No condition
  but online. The vault is the one with `vault_key`, and `mark` is that
  vault's from then on; a `vault_key` it does not help is ignored. With no
  `vault_key` (an older owner) it is the vault with `mark`, or the only one.
- **The nearby check** runs on the same session, before each answer:
  C→O `{"t":"near_start","id":"<uuid>","uwb":"<b64 ranging token>","ble":"<b64 16 random bytes>"}`
  (`uwb` left out by a co-signer without UWB), then O→C
  `{"t":"near_started","id":"<uuid>","uwb":"<b64 ranging token>"}` (`uwb`
  left out unless both have it). With both tokens each ranges with the
  other's (Nearby Interaction: a new session and token for each check; the
  token is the `NIDiscoveryToken`, securely archived), and only that
  counts: 3 m or less. Otherwise O advertises `ble` as a 128-bit service
  UUID and C scans for it: heard at -65 dBm or more. All within 2.2 s of
  `near_start`. Only the co-signer decides; the owner device takes `near`
  as said.
- **Leaving.** C→O `{"t":"cosign_left","mark":"<vault mark>","marks":["<vault mark>",...]}`:
  its user stopped it being a co-signer and its share is deleted. `mark`
  is the newest mark it knew the vault by, `marks` every one it kept. The
  owner device marks it `gone` in the vault that any of them names. With
  neither (an older co-signer), in the only vault it helped there. A
  session still opening at that moment sends it as its first message.

### A watch and its phone

A watch has no camera and no network of its own to rely on: its phone
carries what it needs over the system's link between the two
(WatchConnectivity's `sendMessageData`) or, on Android, over a Bluetooth
socket of their own ("On Android" below).
The sessions are the ordinary ones, end to end: only the bytes go another
way. The link says nothing about being near (above).

**Messages.** Each is one byte of kind, 16 bytes of stream id, then a body:

| Kind | | Body |
|---|---|---|
| 1 offer | phone→watch | JSON `{"offer":"<what a QR would show>","from":"<phone's name>"}`; stream id zeros |
| 2 here | watch→phone | empty: the watch app is in front |
| 3 open | watch→phone | empty: a new stream |
| 4 data | both | a count (4 bytes, big-endian, from 0 for each stream and direction), then the next bytes |
| 5 close | both | empty |
| 6 declined | watch→phone | empty: Cancel on "Be a co-signer" |

A message is sent once the one before has arrived, and is at most the
link's limit (60,000 bytes on both). A stream is a connection as in
"Opening a session": the watch sends `hello` on it, the phone answers
`finish`. A data message out of count ends its stream.

- **Joining.** Once the second member is ready, the phone sends the
  `cosign` offer in place of its QR, and again at each `here` until it is
  answered. The watch asks its user first, then goes on as in "Adding one".
- **Helping.** With both apps in front, the phone sends a `sync` offer
  whose `allowedPeers` are its co-signers' pins, and the watch answers it
  only when the offer's identity is one of its `owners`, pinned to them.
  There is no `sync_hello`: the session goes straight to "The co-signer's
  sessions". It ends when either app leaves the front or the link drops.
  An offer not answered in 8 seconds, and a session that ends while both
  apps are still in front, are followed by another offer a second later.
  The first one after joining runs the nearby check once with nothing
  asked, so that both systems ask for the radios then, not at an unlock.
- **Which code.** A locked Get gives a device its own piece and not the
  entry's id. While unlocked the phone keeps, beside the roster,
  `"cosign_codes":{"<hex, 16 bytes of SHA-256("vulti/cosign-piece/v1" || piece number || piece secret)>":"<entry id>"}`,
  and asks for the id its piece names.

**On Android** the link is an RFCOMM socket between two devices the system
has paired (bonded, so authenticated and encrypted by Bluetooth too), with
no Google Play services. The watch app listens while it is in front, under
the service UUID `6f0b6c0e-3d0a-4f39-9a55-7c1f6a2f9e41`; the phone app
connects while it is in front and has a co-signer or is adding one, and
tries again every second (every five after the first minute). Each message
is its length (4 bytes, big-endian, 1 to 60,000), then its bytes. There is
no `here`: a connection says it. The phone looks for paired devices whose
Bluetooth class is wearable or uncategorized. Whether every Wear OS watch
is bonded for classic Bluetooth and reports such a class is
**[unverified]**.

### After a key change

A reshare (Add device, Export emergency key, new keys) leaves every
co-signer's share at the old epoch. Its two participants then, before
they end, run step 1 above for each co-signer that is not `gone` (a new
`seed` each), sealed to that co-signer's kept `key`, and each keeps
`cosign_parts`:
`{"<id>":{"epoch":<new epoch>,"public":"<b64 publicShares()>","parts":["<b64 sealed>","<b64 sealed>"],"vault_key":"<b64>","owners":{...},"names":{...}}}`
and gossips it. A newer epoch replaces an older one.

The first owner device to meet that co-signer sends
`{"t":"cosign_enroll", ...}` with that entry's fields and the challenges
and pieces; the co-signer accepts it, with no question, only from one of
its `owners`, for the same `vault_key` and a greater epoch than its
share's, and only once both parts open. It answers `cosign_saved`, or
`{"t":"cosign_refused","reason":"..."}` and keeps the session open, and
each owner device drops that entry at the next gossip that carries the
co-signer's new epoch (`"cosigners"` entries carry `"epoch"`).

A co-signer at an old epoch answers `cosign_unlock` with
`cosign_none` / `"epoch"`.

### A refreshed owner device

A co-signer refuses the handshake of an owner device whose ML-DSA key
changed (Refreshing a device's key). The owner device then sends, on its
next session with the co-signer after the co-signer dialed it unpinned
(the co-signer dials unpinned when its pinned handshake with a known
P-256 key failed, and checks after the handshake as an unlock host does):
C→O `{"t":"cosign_prove","nonce":"<b64 32 random bytes>"}`,
O→C `{"t":"cosign_holds","proof":"<b64 prove_holds_share(share, nonce || pin)>"}`.
The co-signer checks it (`verify_holds_share`, the proved id equal to the
roster id with that P-256 key) and pins the new key. Anything else closes
the session.

## Recent

Recent (`docs/APP-UI.md` "Long lists") lists what was opened on any device
of the vault.

- **Here at once.** An open updates this device's own list (entry id to Unix
  seconds, at most 20) in the slot's state.
- **Its record.** After an open, unlocked, the device writes
  `recentEntry(device: <its id>, uses: <its list merged with
  VaultContents.lastUsed>, at: <now, and later than its last one>)`, sealed
  and saved like any edited entry, so it syncs. The record keeps the newest
  500 uses, one per entry. It writes only when it has a use the vault lacks
  or has older, and not for a reopen of the entry first in
  `VaultContents.recent` within an hour of its last use. One record per
  device (`vulti-recent-<id>`), the newest winning; `reconcile` keeps it out
  of `entries`.
- **The list.** `VaultContents.recent` is every device's record merged: each
  live entry at its newest open, newest first, at most 20. A change is a
  use too, wherever it was made (on another device, while locked, by a
  member, accepted from a pending save): an entry counts at its
  `updated_at` when that is after its `created_at` (an edit), and at its
  `created_at` when it was added on its own, that is, when at most 5 live
  entries share that creation second; entries added together, as an
  import adds them, count only once edited. The app shows the
  newer of that and its own list for each id.
- **Last used.** `VaultContents.lastUsed` is the same merge without the cap
  of 20: each live entry's last use on any device, for the detail's "Last
  used" (`docs/APP-UI.md`). The app takes the newer of that and its own list.
- **Locked uses.** A login used while locked (copied or revealed from a
  locked Get, or filled when only one login was offered) is also recorded
  in the device's activity box as a `used` event (site, username), sealed
  to the vault. Any unlocked device that reads that box ("Activity while
  locked") puts the login's matching entries (same site key and username,
  not deleted) into its Recent at that time and writes its record, so a
  use on a locked device is in every device's Recent before that device
  unlocks. `used` is never shown as activity.
- **The decoy vault** has its own records in its own log, like everything
  else in it.
- **Use history** (SPEC.md 6.28). With its Recent record, a device writes
  `usesEntry(device, usage: VaultContents.usage, own: <its Recent uses>,
  at)` when its own counts changed: one record per device
  (`vulti-uses-<id>`), uses per day for two years, at most one an hour
  for an entry. `reconcile` keeps it out of `entries`; `VaultContents.usage`
  holds every device's. `entryUsage(usage, id, now)` merges them for a
  detail, `usageLine` words it, and `passwordHealth(..., usage)` uses
  them for "unused" and the order.
- **Retired and second factor** (SPEC.md 6.28): `Entry.retiredAt` (0 =
  not retired) and `Entry.secondFactor` (`method`, `detail`) are ordinary
  entry fields. A retired entry is left out of Recent, the quick store and
  health; the apps filter it from the list but under Retired.

## Activity

What happened with the vault, on each device, for Settings, Activity
(`docs/APP-UI.md`). The core does the sealing, padding and merging
(`docs/SPEC.md` 6.19); the apps record events and call it at fixed points.

- **The box.** Beside the main vault's files the device keeps one more file,
  `activity.bin`: `ActivityBox.toBytes()`, always `activityBoxSize()` bytes.
  Write a new `ActivityBox()` when a vault becomes the main vault, so the
  file is there from the start. Remove it with the main vault's other files
  (no main vault, Delete vault, wipe). Level it with the slots and the quick
  store at every unlock (`level`).
- **Recording while locked** (no key, no approval):
  `box.record(mainVault, kind, site, name, found, now)`, then save the box.
  The kinds and when to record them:
  - After a lookup that ran: `get` (Get on the home screen) or `fill`
    (AutoFill, a browser's Get), with the site looked up and `found` = what
    it returned. A lookup that found nothing is recorded as `get_none`, with
    no site.
  - A lookup refused by the rate limit: `get_refused`, at most once per 10
    minutes. The rate limit's saved state remembers when one was last
    recorded.
  - A locked Add or Edit: `add` or `edit`, with its site.
  - Add device, on the devices that hold the vault, once the new share is
    saved: `device_added`.
  Recording must never fail or delay what it records, and records nothing
  for a member (its main vault is a published vault, whose owner never reads
  this device's box).
- **While unlocked**, events go into the vault's own activity record:
  `unlocked.addActivity(vault, log, deviceId, events, now)`, then reconcile
  and save as after any change. It returns false when nothing new was added.
  Events are made with `activityEvent(kind, site, name, count, at)`:
  - `unlock` with the other device's name, at every unlock (real or decoy).
  - `decoy` with the number of logins the decoy shows, after Show in decoy
    changed.
  - `shared` and `unshared` with the member's name.
  - `saves_taken` with the member's name and how many saves were taken in.
  Write them at the first reconcile, not before: the vault's activity is in
  the log the peer sends first.
- **Reading the box.** At every reconcile, if the box's bytes differ from
  what this session last read, open it with
  `unlocked.openActivityBox(box, deviceId)` and add what it returns, as
  above. Do this off the link's thread: it is one key operation per cell.
  The real and the decoy vault both do this, and neither changes the box.
- **Keeping the decoy up to date**, a fourth step after `mirror` (in the
  real vault only), whenever the decoy's vault, the vault's activity ids or
  the logins it shows have changed since this session last ran it:
  1. `unlocked.keepDecoyActivity(vault, log, decoyVault, decoyLog, deviceId,
     wanted, now)`, with `wanted` as for `mirror`. If `decoyChanged`, save
     the decoy slot. If `realChanged`, reconcile and save the real vault:
     what happened inside the decoy has come in.
  2. If the vault is the main vault: `unlocked.setActivityDecoy(box,
     decoyVault, wanted)`; save the box only if it returns true. Do this off
     the link's thread too: when the decoy changed it seals every cell again.
     A device that keeps no box (the desktop app) skips it and records nothing.
- **Activity while locked.** A box is sealed to the vault, so any unlocked
  device of the vault can read it, not only its own. Beside what shows as
  activity it carries two events that never do: `used` (a login used while
  locked: into Recent) and `alt_site` (a login filled on a site it is not
  saved for, SPEC.md 6.32: `site` is "<the login's site> <the site it was
  filled on>", `name` its username; the device that reads it adds the site
  to the login's alternate sites). An app from before `alt_site` lists it
  as one line of activity and adds nothing. On every automatic
  session between two devices of the vault that is not a link (as "Records
  while locked"), each side says which devices' boxes it holds and how new:
  `{"t":"activity_have","boxes":{"<roster id>":<seq>}}`, at the start and
  whenever that changes; the other answers with each box it holds that is
  newer and that it has not sent on this session,
  `{"t":"activity","device":<id>,"seq":<seq>,"box":"<base64 box>"}`, one
  per message. `seq` is set by the box's own device: Unix seconds, and
  above the last one, each time its box changed. A locked device lists its
  own box and those it keeps; an unlocked host lists those it keeps, and
  its own at the largest seq so it is never sent its own.
  - A locked device keeps the newest box of each other device of the
    roster beside the main vault (`activity-peers.json`:
    `{"v":1,"boxes":{"<id>":{"seq":N,"box":"<base64>"}},"own":{"seq":N,"hash":"<hex>"}}`),
    and passes them on, so a box reaches an unlocked device through any
    locked one. Removed with the main vault's other files; levelled at
    every unlock.
  - An unlocked device keeps one that comes too, and reads it into the
    vault at once: `unlocked.openActivityBox(box, <its device id>)`, the
    `used` events into Recent (above), the rest added as while unlocked.
    At every real unlock it reads the boxes it keeps the same way. Each box
    is read once while its bytes stay the same. The events keep their own
    device and id, so the box's own device, reading it at its unlock, adds
    nothing twice.
- **Showing it.** `VaultContents.activity` is the list, newest first, at
  most `activityMaxShown()`. `activityLine(event)` is the row's text; the
  device is `event.device`, shown by its name from the devices list. Events
  never appear among `entries`, and `mirror` leaves the activity records
  alone.
