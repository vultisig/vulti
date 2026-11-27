# Vulti design specification

Status: draft for owner review. Written on 2026-11-27 from the code in this
repository (workspace version 0.1.0). Where this document and the code
disagree, the code is right and this document is wrong.

Statements marked **[inferred]** were reasoned from the code or from platform
knowledge rather than read directly in the code. Statements marked
**[unverified]** are about platform behaviour that nobody has checked on a
device.

None of this code has been independently audited (`crates/vulti-core/src/lib.rs`).

**Revised after first review (same day).** Issues 1 and 2 in section 13 were
fixed in the core: records written by an unlocked session are now
authenticated, and a login saved by a locked device is only a proposal.
Sections 6.5, 6.6, 9, 11, 12 and 13 were updated to match. The Android
libraries have since been run on a Pixel 10a (section 11). The app-level wire
protocol is in `docs/APP-PROTOCOL.md`.

---

## 1. Purpose and scope

Vulti is a password manager. Its vault is protected by a key that is split
2-of-3 across three devices: a Mac, an iPhone (the companion device), and a
third backup device. Android is also a target platform.

The owner's requirements are:

1. **Full tier.** Any two of the three devices together can read everything in
   the vault (all logins and notes). A full unlock is started by scanning a QR
   code with the companion device.
2. **Quick tier.** A single device, after biometrics or the device passcode,
   can look up the username and password for one site at a time. The lookup
   is blind: whoever holds the quick store cannot tell which sites are in it.
   A lookup for a site with nothing stored returns nothing. A single device
   can never list or dump the vault.
3. **Add while locked.** A single device can add a login (site, username,
   password) without unlocking. The addition syncs to the other devices and is
   merged into the vault at the next full unlock.
4. **Lost device.** The two remaining devices run a reshare that brings in a
   new third device and makes the lost device's key share useless.
5. **Browser extensions** for fast fill and fast save.

This document covers what exists in the repository:

| Component | Path | What it is |
|---|---|---|
| Core library | `crates/vulti-core/` | All cryptography and protocol logic, in Rust. |
| Bindings | `crates/vulti-ffi/` | The Swift and Kotlin API, generated with UniFFI 0.33. |
| Dev host | `crates/vulti-host/` | A development-only native messaging host for the extension. Not the product. |
| Extension | `extension/` | A Manifest V3 browser extension. |
| Smoke tests | `bindings/swift-smoke/`, `bindings/kotlin-smoke/` | End-to-end use of the bindings from Swift and Kotlin. |
| Build scripts | `scripts/` | Bindings, iOS xcframework, Android libraries, dev host install. |

The Mac, iPhone and Android apps, the network transport, and the platform key
implementations do not exist yet (section 11).

## 2. Terms

These words are used with one meaning throughout.

- **Device**: one of the three members of a vault. Each has a **device id**,
  1, 2 or 3, which is also the x-coordinate of its key share. The bindings fix
  the vault at 2-of-3 with ids 1, 2, 3 (`crates/vulti-ffi/src/lib.rs`). The
  tests use 1 = Mac, 2 = phone, 3 = backup; nothing in the code enforces that
  assignment.
- **Key share**: a device's Shamir share `s_i` of the threshold secret.
- **Threshold key**: the vault's 2-of-3 public key `P = x·G`. The secret `x`
  is never computed anywhere.
- **Epoch**: a counter on the key shares, 0 after setup, +1 per reshare.
- **Entry key**: the scalar `e` and its public key `E = e·G`. Entries are
  sealed to `E`. `e` is wrapped (sealed) to the threshold key.
- **Retire key**: an ECDSA key derived from `e`. It signs removals from the
  vault log.
- **Entry**: one login or note (id, host, username, password, notes, quick
  flag, `updated_at`, deleted flag).
- **Record**: one sealed version of one entry, as stored in the vault log.
  Named by the SHA-256 of its ciphertext (the **record id**).
- **Vault log**: a device's set of records plus its set of signed
  retirements. Contains only ciphertext, hashes and signatures.
- **Retirement**: a record id signed with the retire key. Causes every device
  to drop that record.
- **Reconcile**: the operation an unlocked session runs to read the whole
  vault, keep the newest authenticated version of each entry, turn locked
  saves into new entries or pending saves, and retire superseded records.
- **Authenticated record**: a record carrying a MAC under the author key,
  which is derived from `e`. Only an unlocked session can write one, and only
  authenticated records can edit or delete an entry.
- **Proposal**: a record without that MAC, written by a single locked device.
- **Pending save**: a proposal that would change an existing entry. It
  changes nothing until an unlocked session accepts or rejects it.
- **Locked** / **unlocked**: a device is unlocked while it holds `e` in memory
  after a full unlock; otherwise locked.
- **Full unlock**: two devices each compute a partial unlock; one of them
  combines the partials and recovers `e`.
- **Partial unlock**: `s_i·R` for the unlock challenge `R`, with a proof.
- **Unlock challenge**: the ephemeral point `R` inside the wrapped entry key.
- **Identity key**: a device's long-term ECDSA P-256 key, used to sign
  handshakes. Meant to live in hardware.
- **Device key**: a device's ECDH P-256 key for the quick tier. Meant to live
  in hardware and require user approval on every use.
- **Quick store**: a device's local, blind table of quick-tier logins. Never
  synced.
- **Slot**: one row of the quick store: a tag and an encrypted blob.
- **Registrable domain**: the host reduced by the Public Suffix List
  (`login.bank.co.uk` → `bank.co.uk`). Computed by `normalize_host`.
- **Session**: an encrypted, mutually authenticated channel between two
  devices, opened by the handshake.
- **Offer**: the initiator's first handshake message, normally shown as a QR
  code.
- **Roster**: the map from device id to identity key.
- **Approval**: the user passing biometrics or the device passcode.

## 3. What each tier can do

| Capability | One locked device | One device, quick tier, per approval | Two devices (full unlock) |
|---|---|---|---|
| Read any entry | No | No | Yes |
| List entries or sites | No | No | Yes |
| Look up logins for one registrable domain | No | Yes, one domain per approval (see 10.1) | Yes |
| Add an entry | Yes (seal to `E`) | n/a | Yes |
| Sync records with another device | Yes | n/a | Yes |
| Remove a record from the log (sign a retirement) | No | No | Yes |
| Change or delete an entry's content | Indirectly, see issue 1 | No | Yes |
| Rebuild the quick store | No | No | Yes |
| Take part in a reshare | Only as one of two participants | No | Two devices are needed |

Notes on the table:

- A quick-tier lookup returns every username/password stored for the
  registrable domain, not one login. All subdomains of a registrable domain
  share one slot (`crates/vulti-core/src/quick.rs`, `normalize_host`).
- Only entries with `quick = true` and a non-empty password are copied into
  quick stores. The `quick` flag is per entry and vault-wide: every device that
  rebuilds its quick store after a full unlock gets every quick entry,
  including the backup device (`QuickStore::rebuild`).
- Notes (entries with no valid host) are never in the quick tier.

## 4. Threat model

### 4.1 What the design is meant to resist

- **Theft or loss of one locked device.** The thief has one key share, the
  vault log (ciphertext), the public vault material, and the quick store. One
  share cannot unlock (`unlock::combine` needs `threshold` partials from
  distinct ids; tested in `tests/flow.rs` `one_device_cannot_unlock`). The
  quick store needs the device key, which needs an approval
  (`tests/flow.rs` `quick_store_is_blind_and_device_bound`). A reshare by the
  other two devices makes the stolen share useless against the new shares
  (`tests/flow.rs` `reshare_keeps_the_vault_and_kills_the_lost_share`).
- **A copy of any stored or synced file.** The vault log and the public
  material contain no plaintext. The quick store contains no host names; a
  host can only be tested by running the device key on it.
- **A network attacker or relay between devices.** Every device-to-device
  message is meant to travel inside a session. Sessions are keyed by an
  ephemeral ECDH exchange, both identity keys sign the transcript, and later
  sessions only accept pinned identity keys (`crates/vulti-core/src/pairing.rs`).
- **One compromised or buggy locked device trying to delete records on the
  others.** Retirements must carry a signature from the retire key, which only
  an unlocked session has (`crates/vulti-core/src/sync.rs`, `VaultLog::apply`;
  tested in `tests/sync.rs` `a_single_device_cannot_delete_or_replace_records`).
  This protects records, not entry contents: see issue 1.
- **A forged partial unlock.** Each partial carries a Chaum-Pedersen (DLEQ)
  proof checked against the device's verification share
  (`crates/vulti-core/src/unlock.rs`; tested in `forged_partial_is_rejected`).
- **A cheating dealer during setup or reshare.** Shares are checked against
  Feldman commitments; DKG dealers prove knowledge of their constant term;
  reshare dealers must commit to exactly their Lagrange-weighted old share
  (`crates/vulti-core/src/sharing.rs`; tested in `bad_share_is_caught_during_dkg`
  and `reshare_rejects_a_dealer_using_the_wrong_secret`).

### 4.2 What the design does not resist

- **Malware on an unlocked device.** While unlocked, `e` is in that device's
  memory (`vault::UnlockedVault`). Code running there can read the whole vault
  and keep `e`. `e` never changes (section 6.8), so a copy of `e` gives
  permanent access to every past and future entry.
- **Malware inside the app at the moment of a quick-tier approval** (section
  10.1).
- **Two compromised devices.** Two shares are the threshold.
- **A compromised device at the moment the vault is created.** `Vault.create`
  runs on one device and that device generates `e` in its memory before
  wrapping it (`VaultPublic::create`). If that device is compromised then, the
  threshold never protected anything. **[inferred]**
- **Someone who has one device and its passcode.** The quick-tier key is meant
  to accept biometrics or the device passcode. With the passcode, the holder
  can approve one lookup after another and so read every quick entry whose
  domain they can guess. **[inferred]**
- **A paired device that sets a wrong clock or forges `updated_at`.** Merge is
  last-writer-wins on device-supplied timestamps (section 6.6, issue 1).
- **A malicious app build or a compromised build machine.** Out of scope.
- **Traffic analysis.** Record counts, record sizes (issue 10), quick-store
  slot counts, and the timing of syncs are visible to whoever sees the files
  or the traffic.

## 5. Keys and key hierarchy

```text
DKG among devices 1, 2, 3
  └─ key shares s1, s2, s3 (2-of-3 Shamir; one per device, in the keychain)
       │  any two devices each send a partial s_i·R with a DLEQ proof;
       │  the partials combine (Lagrange) into x·R. x itself is never formed.
       ▼
threshold key P = x·G                       (stable across reshares)
  └─ wraps → entry key e                    ECIES to P, AAD "vulti/vault-key/v1"
              ├─ opens → every record       each sealed to E = e·G, AAD "vulti/entry/v1"
              └─ derives → retire key       ECDSA, scalar = H("vulti/retire-key/v1", e)
                             └─ signs → retirements of record ids

Per device, independent of the vault:
  identity key (ECDSA P-256, hardware)       signs handshake transcripts
  device key   (ECDH P-256, hardware, approval on every use)
                 └─ derives → quick-store slot tag + slot key, per registrable domain
```

`R` is the ephemeral point inside the wrapped entry key. It is fixed when the
vault is created and never changes (`VaultPublic::unlock_challenge`).

Why two levels: entries are sealed to the public key `E`, so any device,
locked or not, can add an entry using only public material. Reading needs `e`,
which needs a full unlock (`crates/vulti-core/src/vault.rs`).

### 5.1 Key inventory

| Key | Type | Where it is held | Secret | Source |
|---|---|---|---|---|
| Key share `s_i` | P-256 scalar | Serialised (JSON) by `KeyShare.to_bytes()`; the app is told to keep it in the keychain. Used in process memory. | Yes | `sharing.rs`, `vulti-ffi/src/lib.rs` |
| Public shares | `P`, threshold, epoch, `s_i·G` for each id | Any storage; may be synced | No | `sharing.rs` `PublicShares` |
| Threshold secret `x` | P-256 scalar | Never computed | n/a | `sharing.rs`, `unlock.rs` |
| Entry key `e` | P-256 scalar | Only in memory of an unlocked session, and briefly on the creating device | Yes | `vault.rs` |
| Entry public key `E`, wrapped `e`, retire public key | Points and a sealed blob (`VaultPublic`) | Any storage; may be synced | No | `vault.rs` |
| Retire key | ECDSA P-256, derived from `e` | Only in memory of an unlocked session | Yes | `vault.rs` `retire_key` |
| Identity key | ECDSA P-256 | Platform hardware (to be implemented) | Yes | `pairing.rs` `IdentityKey` |
| Device key | ECDH P-256 | Platform hardware with per-use approval (to be implemented) | Yes | `quick.rs` `DeviceKey` |
| Session keys | ChaCha20-Poly1305, one per direction | Memory, for the life of a session | Yes | `pairing.rs` |
| Slot key | XChaCha20-Poly1305, one per (device, registrable domain) | Derived on demand, never stored | Yes | `quick.rs` |

The P-256 choice is driven by the identity and device keys, which are meant to
be hardware keys. The key share is not a hardware key: the core multiplies by
the share scalar in ordinary memory and serialises it as JSON. Its protection
at rest is whatever the keychain item gives it. Whether that item is
device-only (not synced, not in backups) is not decided anywhere in the code
(see issue 8).

## 6. Protocols

Every message between devices is an opaque byte string. Transport (local
network, relay, Bluetooth) is the app's responsibility and is not built
(`pairing.rs` module comment). Serialised protocol objects cross the bindings
as JSON blobs; curve points that the platform must handle are X9.63
uncompressed (65 bytes) at the binding boundary (`vulti-ffi/src/lib.rs`).
Inside the core, points are SEC1 compressed (33 bytes).

### 6.1 Sealing primitive (ECIES)

Source: `crates/vulti-core/src/seal.rs`.

To seal `m` to public key `Q` with associated data `aad`:

1. Pick a random scalar `r`. `R = r·G`, `Z = r·Q`.
2. `k = HKDF-SHA256(salt = none, ikm = Z || R || Q, info = "vulti/seal/v1")`,
   32 bytes. Points are 33-byte compressed encodings.
3. `c = ChaCha20-Poly1305(k, nonce = 0^96, m, aad)`. The all-zero nonce is
   used because each key is used once (fresh `r` per seal).
4. Output `R (33 bytes) || c`.

Opening needs either the private scalar `q` (compute `Z = q·R`) or the point
`Z` itself, which is what a full unlock produces without forming the secret.

### 6.2 Pairing handshake and session

Source: `crates/vulti-core/src/pairing.rs`. Tests: `tests/pairing.rs`.

Roles: the **initiator** shows a QR code; the **responder** scans it. Each
session has a **purpose**: Pair (1), Unlock (2) or Reshare (3).

**Offer (QR).** Bytes: `0x01 (version) || purpose (1) || session_id (16) ||
initiator identity key (33) || initiator ephemeral (33) || secret (16)`,
100 bytes. QR text is `"VULTI1:"` followed by upper-case hex (207 characters,
so the QR can use alphanumeric mode).

**Response.** The responder:

1. If it has a pinned list (`allowed`), refuses an offer whose identity key is
   not in it (`UnknownDevice`).
2. Picks an ephemeral `b`, computes the transcript hash
   `th = SHA-256("vulti/handshake/v1" || offer bytes || responder identity ||
   responder ephemeral)`.
3. Derives keys: `HKDF-SHA256(salt = QR secret, ikm = x(DH(ephemerals)) || th)`,
   expanded with labels `vulti/hs/key/i2r`, `vulti/hs/key/r2i`,
   `vulti/hs/confirm/i`, `vulti/hs/confirm/r` (32 bytes each) and
   `vulti/hs/code` (4 bytes → 6-digit decimal code, `u32 mod 10^6`).
4. Sends `identity (33) || ephemeral (33) || confirm_r (32) ||
   DER ECDSA signature over ("vulti/handshake/v1" || "/responder" || th)`.

**Finish.** The initiator:

1. Refuses a responder identity not in `allowed`, if a list was given.
2. Recomputes `th` and the keys, checks `confirm_r` in constant time (proves
   the responder knew the QR secret), and verifies the responder's signature
   (proves it holds the identity key it claims).
3. Sends `confirm_i (32) || signature over ("vulti/handshake/v1" ||
   "/initiator" || th)`.

The responder checks `confirm_i` and the initiator's signature against the
identity key from the offer, and only then gets a session. The bindings make
each initiator and responder single-use (`vulti-ffi` `consumed()`).

**Trust decisions** are made by the caller:

- **First pairing** (`allowed = None`): the responder trusts the identity key
  in the QR it physically scanned; the initiator trusts whoever knew the QR
  secret. Both screens then show the 6-digit code and the user confirms they
  match before the app pins the peer.
- **Every later session**: both sides pass the pinned identity keys; anything
  else is refused before vault material moves.
- An offer may be relayed over the network instead of a QR (for example phone
  to backup via the Mac during setup). The relay then knows the QR secret, so
  this is only meant to be used with pinned identities on both sides.

**Session.** Two ChaCha20-Poly1305 keys, one per direction. Nonce = 4 zero
bytes || 64-bit big-endian message counter. AAD = session id. Messages must
arrive in order; replayed, reordered, dropped or reflected messages fail to
open (tested in `replayed_reordered_and_reflected_messages_fail`).

What is tested: two-way session, replay/reorder/reflection, QR round trip and
garbage rejection, pinned-only refusal on both sides, impersonation without
the private key, a responder who did not see the QR, tampering with each part
of the response, cross-session replay of a response, and changing the purpose
in transit (`tests/pairing.rs`).

The core does not check that a session's purpose matches what it is later
used for; the app must (issue 13).

### 6.3 Setup: pairing, roster, DKG, vault creation

Sources: `sharing.rs`, `vault.rs`, `pairing.rs` (`Roster`),
`vulti-ffi/src/lib.rs` (`SetupSession`, `Vault.create`,
`roster_fingerprint`). Test: `tests/pairing.rs`
`vault_setup_over_paired_sessions`.

Flow as exercised by the test and described in the binding comments:

1. **Pair.** The first device (Mac in the tests) pairs by QR with the phone
   and with the backup device (purpose Pair, `allowed = None`, user confirms
   the 6-digit code).
2. **Roster.** The first device builds the roster (id → identity key) and
   sends it to the other two. The phone and backup device then open a session
   with each other using the roster as their pinned list. That offer may be
   relayed through the Mac. The relay code is not built.
3. **DKG round 1.** Each device creates `SetupSession(device_id, context)`.
   `context` must be unique to this setup (the bindings suggest the random
   session id from the pairing QR). Each device picks a random degree-1
   polynomial `f_i(z) = a_i0 + a_i1·z`, publishes the **dealing**:
   commitments `C_i0 = a_i0·G`, `C_i1 = a_i1·G` and a Schnorr proof of
   knowledge of `a_i0`, with challenge
   `H("vulti/dkg-pok/v1"; context, dealer id, C_i0, R)`. Each part of the hash
   input is length-prefixed (`group.rs` `hash_to_scalar`).
4. **DKG round 2.** Each device sends `f_i(j)` privately to device `j`, over a
   session with `j`.
5. **Finalize.** Each device, given all three dealings and the three shares
   addressed to it, checks:
   - every dealing's proof of knowledge, under this `context` (a dealing
     replayed from another setup fails);
   - exactly one dealing per member, each with exactly `threshold` commitments;
   - each received share against its dealer's commitments
     (`f_i(me)·G == C_i0 + me·C_i1`).
   Its key share is `s_me = Σ f_i(me)`. The threshold key is `P = Σ C_i0`.
   Verification shares `s_j·G` for all three ids are computed from the
   commitments. Epoch is 0.
6. **Create the vault.** One device calls `Vault.create(share)`: it picks `e`,
   computes `E` and the retire public key, seals `e` to `P`
   (AAD `vulti/vault-key/v1`), zeroises `e`, and syncs the resulting public
   blob to the others.
7. **Fingerprint.** All three devices show `roster_fingerprint(roster, P)` and
   the user checks the three screens match. It is
   `SHA-256("vulti/roster/v1" || for each id in order: id || identity key ||
   P)`, first 4 bytes as a big-endian integer mod 10^8, shown as `dddd dddd`.
   It covers the identity keys and `P`. It does not cover the vault public
   blob from step 6 or the verification shares (issues 4 and 6).

Dealings themselves are not signed by identity keys; their authenticity rests
on the transport (issue 6).

### 6.4 Full unlock

Sources: `unlock.rs`, `vault.rs`, `vulti-ffi/src/lib.rs`. Tests:
`tests/flow.rs`, and the session-carried unlock in both smoke tests.

1. The device that wants to unlock (the Mac in the smoke tests) shows a QR
   with purpose Unlock. The companion scans it, reads who is asking and why
   (`read_offer`), and the handshake runs with pinned identities on both sides.
2. The companion asks its user for approval. The core does not do this: the
   binding documents that `partial_unlock` must only be called after the
   requester is authenticated and the user has approved, because answering
   lets the requester decrypt (`unlock.rs` module comment).
3. Each of the two devices computes a partial on the unlock challenge `R`:
   `point = s_i·R`, with a DLEQ proof that `log_G(s_i·G) = log_R(point)`:
   random `k`, `A1 = k·G`, `A2 = k·R`,
   `c = H("vulti/unlock-dleq/v1"; id, s_i·G, R, point, A1, A2)`,
   `s = k + c·s_i`. The partial carries `id`, `epoch`, `point`, `(A1, A2, s)`.
4. The companion sends its partial inside the session.
5. The requesting device calls `Vault.unlock(public_shares, partials)`. The
   core takes the first `threshold` partials and checks:
   - there are at least `threshold`;
   - the ids are distinct and non-zero (the same device twice is refused);
   - each partial's epoch equals the public shares' epoch (`StaleShare` in the
     bindings);
   - each DLEQ proof verifies against that id's verification share.
   It then computes `x·R = Σ λ_i · point_i` (Lagrange at zero), opens the
   wrapped entry key with it, and checks that `e·G == E` and that the derived
   retire key matches the stored retire public key.
6. The result is an unlocked session holding `e` and the retire key in memory.
   Releasing it zeroises `e` (`UnlockedVault::drop`). The app then runs
   reconcile (6.6), persists the log, and rebuilds the quick store (6.7).

The unlock challenge `R` is the same for every unlock for the life of the
vault, and a partial is not bound to a session or a time. A partial captured
once can be reused until the next reshare (issue 3).

### 6.5 Adding while locked, and sync

Sources: `vault.rs` `seal_entry`, `sync.rs`. Tests: `tests/sync.rs`.

**Record format.** What is sealed to `E` (AAD `vulti/entry/v1`) is a JSON
object `{body, auth}`: `body` is the entry as a JSON string and `auth` is
either absent or the hex HMAC-SHA-256 of `body` under the author key
(`SHA-256("vulti/author-key/v1" || e)`, `vault.rs` `author_key`). A record
whose `auth` is present but does not verify is rejected.

**Add.** To save a login while locked, the app builds an entry with the
current time as `updated_at`, seals it with `VaultPublic::seal_entry` (no
`auth`, so it is a proposal), and calls `VaultLog.add`. The entry id it
chooses is ignored later. The record id is the hex
SHA-256 of the sealed bytes. Adding a record whose id is already retired is
refused. The dev host (section 8.4) also writes the login into its quick store
in the same step.

**Sync.** Run in both directions over a session:

1. Send `summary()`: the set of record ids and the set of retired ids.
2. The peer replies with `delta_for(summary)`: every record the asker has
   neither stored nor retired, and every retirement the asker lacks (record id
   → signature).
3. `apply(vault, delta)`: every retirement signature is verified against the
   retire public key first. One bad signature rejects the whole delta and
   changes nothing (`BadRetirement`). Then retirements are recorded and their
   records dropped, and new records are added.

While all devices are locked, sync is a set union and converges (tested in
`locked_devices_sync_by_union_and_new_logins_are_accepted`). A locked device
can add junk;
it is retired at the next reconcile.

### 6.6 Reconcile (merge on unlock)

Source: `sync.rs` `UnlockedVault::reconcile` and `resolve`; `vault.rs`
`UnlockedVault::seal_entry` and `open_record`. Tests: `tests/sync.rs`.

Run after every full unlock, after syncing, and after every save, delete or
resolve while unlocked. The caller passes `now` (Unix seconds). Steps, as
coded:

1. Decrypt every record. A record that does not decrypt or parse, or whose
   `auth` tag is present but wrong, is counted in `dropped` and retired.
2. **Authenticated records.** Group by entry id. The newest version wins,
   ranked by `(updated_at, record id)`; older versions are retired. Deletion
   markers are left out of the result but the marker record stays in the log,
   so a delete still beats an older edit that arrives later.
3. **Proposals.** A proposal that is a deletion marker or has an empty
   password is counted in `dropped` and retired. The rest are grouped by
   `(normalize_host(host), username)`; a proposal whose host is not a valid
   host stands alone.
   - No live entry has that site and username: the newest proposal in the
     group becomes a new authenticated entry with `updated_at = now` and an
     id derived from the proposal's record id
     (`SHA-256("vulti/accepted/v1" || record id)`, first 16 bytes). The id is
     derived so that two devices accepting the same proposal create the same
     entry, and so that a locked device cannot pick an id that collides with
     an existing entry. The proposals in the group are retired. Counted in
     `accepted`.
   - One or more live entries match: a proposal whose password already equals
     a matching entry's password is retired. Any other is returned as a
     pending save (record id, host, username, password, the saving device's
     timestamp, and the ids of the matching entries) and left in the log.
4. Sign a retirement for every record dropped above. Return the live entries
   sorted by host, username, id, and the pending saves.

`resolve(record, resolution, now)` settles one pending save and retires it:

- `Update { entry_id }` writes a new authenticated version of that entry in
  which only the password changes; id, host, notes and the quick flag stay.
  Its `updated_at` is `max(now, current + 1)`.
- `AddAsNew` writes it as a separate entry (derived id, `updated_at = now`).
- `Reject` only retires it.

To edit while unlocked: `UnlockedVault::seal_entry` with a newer `updated_at`,
add, reconcile. To delete: the same with `deleted = true`.

Authenticated entries are never merged with each other, so two deliberate
entries for the same site and username stay separate.

What is tested: newest authenticated edit wins and old versions are retired on
other devices; reconcile is idempotent; locked saves for new logins are
accepted and two devices accepting independently agree on the ids; a locked
save for an existing login changes nothing until resolved, and resolving it
changes only the password; reject and add-as-new; a delete beats an older
offline edit but loses to a newer one; and six single-device attacks
(overwrite by guessed site and username with a far-future timestamp,
overwrite by known entry id, delete by known entry id, a retirement signed by
another vault's key, a record authenticated by another vault's key, junk)
leave the existing entry unchanged
(`a_single_device_cannot_change_or_delete_existing_entries`).

Still true after this change: a locked device can add new logins (that is
the feature), so it can plant a login for a site the vault has no entry for.
A pending save is shown to the user with a password chosen by whichever
device wrote it; the user's confirmation is the control.

### 6.7 Quick tier

Source: `crates/vulti-core/src/quick.rs`. Tests: `tests/flow.rs`
(`quick_*`, `every_quick_operation_costs_exactly_one_approval`,
`host_normalisation`), `tests/sync.rs` `quick_store_is_rebuilt_from_the_unlocked_vault`.

**Host normalisation** (`normalize_host`): trim, drop a trailing dot,
lowercase. IP literals (with or without brackets) are kept whole. Otherwise
every label must be non-empty ASCII letters, digits or hyphens, total length
≤ 253, and the result is the registrable domain from the Public Suffix List
(`psl` crate 2.1.265), or the whole host if it has none (`localhost`).
Internationalised names must already be punycode. Ports are not accepted, so
callers pass the hostname only. Every platform must use this function, because
a blind lookup cannot fuzzy-match.

**Slot derivation** (one device-key operation, so one approval):

1. `H = HashToCurve(normalised host)` with hash-to-curve
   P256_XMD:SHA-256_SSWU_RO_ and DST `vulti/quick/v1/P256_XMD:SHA-256_SSWU_RO_`.
2. `z = x-coordinate of (device key · H)`, computed by the platform key.
3. `tag = HKDF-SHA256(salt none, z, "vulti/quick/tag/v1")` (32 bytes, stored as
   hex); `slot key = HKDF-SHA256(salt none, z, "vulti/quick/key/v1")`.

The tag is a keyed function of the domain whose key never leaves hardware, so
holding the store does not let anyone test whether a domain is present.

**Slot contents.** `nonce (24) || XChaCha20-Poly1305(slot key, pad(JSON list
of {username, password}))`. Padding: 4-byte big-endian length, then zeros to a
multiple of 256 bytes. No AAD.

**Operations** (each one device-key operation):

- `get(host)`: derive the slot; return the list, or nothing if the tag is
  absent.
- `put(host, list)`: replace the slot; an empty list removes it.
- `upsert(host, credential)`: add, or replace the password for an existing
  username.
- `rebuild(entries, decoys)`: after a full unlock, start from an empty store
  and `put` every registrable domain that has live entries with `quick = true`
  and a non-empty password, then add `decoys` random slots. One device-key
  operation per domain. Starting empty is what removes deleted or un-marked
  sites, since a blind store cannot be searched.
- `add_decoys(n)`: random 32-byte tags with random 296-byte blobs, the size of
  a one-bucket real slot.

The quick store is bound to one device's key and is never synced. Remaining
leakage per the module comment: the number of slots. See also issue 9.

### 6.8 Reshare (replacing a lost device)

Sources: `sharing.rs` `reshare_deal`, `reshare_finalize`;
`vulti-ffi/src/lib.rs` `ReshareSession`, `reshare_finalize`. Tests:
`tests/flow.rs` `reshare_*`, both smoke tests.

Example: device 3 is lost; devices 1 and 2 are the participants; the
replacement device takes id 3 (the bindings fix the member set to 1, 2, 3).

1. The replacement pairs with the survivors (purpose Pair or Reshare; the
   binding comments do not specify which). The roster must be updated with the
   replacement's identity key. No code does this.
2. Each participant `p` creates `ReshareSession(current_share, [1, 2])`. It
   deals a new degree-1 polynomial whose constant term is `λ_p · s_p`, its old
   share weighted by the Lagrange coefficient over the participant set. No
   proof of knowledge is attached.
3. Each participant broadcasts its dealing and sends `g_p(j)` privately to
   each of ids 1, 2, 3 (itself included).
4. Every member of the new set calls `reshare_finalize(id, old_public_shares,
   participants, dealings, shares_for_me)`. It checks:
   - at least `threshold` participants;
   - each participant's constant commitment equals `λ_p · (s_p·G)` from the
     old verification shares, so a participant cannot deal anything other than
     its real weighted share;
   - one dealing per participant, each with `threshold` commitments, and each
     received share against its commitments;
   - the constant commitments sum to the old `P` (`GroupKeyChanged` otherwise).
   The new share is `Σ g_p(me)`. `P` is unchanged; the epoch is old + 1.
5. The replacement must get `old_public_shares` from a trusted source. The
   code comments say to check the resulting vault key "against the pairing
   QR"; the offer format has no field for it (issue 5). The roster
   fingerprint, shown on all three devices after the reshare, does cover `P`.

After the reshare:

- `P`, `E`, `e`, the wrapped entry key and every record are unchanged. Nothing
  is re-encrypted.
- A partial from the lost device's old share fails against new shares: by
  epoch, and if it lies about its epoch, by its DLEQ proof (tested).
- Old shares still combine with each other under the old public shares. The
  code does not delete the survivors' old shares; the app must (issue 7).
- The lost device keeps its quick store and its device key. Those cannot be
  revoked remotely (section 10.3).

## 7. Data formats and storage

All serialised objects are JSON via serde unless stated.

| Object | Contents | Secret | Where it lives | May be synced |
|---|---|---|---|---|
| `KeyShare` | id, share scalar, public shares | Yes | Keychain (app's choice of protection class) | No |
| `PublicShares` | epoch, threshold, `P`, verification shares | No | Any | Yes |
| `Vault` (`VaultPublic`) | `E`, wrapped `e`, retire public key | No | Any; created once, copied to all devices | Yes |
| `VaultLog` | record id → sealed record (hex); record id → retirement signature (hex, 64-byte r‖s) | No (ciphertext only) | Plain file | Yes, via summary/delta |
| Sealed record | `R (33) || ChaCha20-Poly1305 ciphertext` of the entry JSON | No | In the vault log | Yes |
| Entry JSON (inside a record) | id, host, username, password, notes, quick, updated_at, deleted | Yes | Only inside a sealed record, or in memory while unlocked | Only as ciphertext |
| `QuickStore` | tag (hex) → nonce‖ciphertext (hex) | No without the device key | Plain file on one device | No |
| Offer / QR | see 6.2 | The QR secret is meant to be seen only by the scanning device | Screen | n/a |
| Dealing | dealer id, commitments, optional proof | No | Transient | Broadcast |
| Private DKG/reshare share | one scalar | Yes | Transient, inside a session | Only to its recipient |
| Partial unlock | id, epoch, point, proof | Lets the holder of another valid partial decrypt (issue 3) | Transient, inside a session | Only to the requester |
| Roster | id → identity key | No | Not persisted by any code yet | Sent from the first device at setup |

Entry ids are chosen by the app; the dev host uses 16 random bytes as hex.
`updated_at` is Unix seconds from the device clock.

## 8. Platform integration

### 8.1 Key interfaces the apps must implement

Defined in `crates/vulti-ffi/src/lib.rs` (with core equivalents in
`quick.rs` and `pairing.rs`).

| Interface | Methods | Required behaviour (from the code comments) | Intended implementation |
|---|---|---|---|
| `DeviceKeyProvider` | `ecdh(peer X9.63) -> 32 bytes` | P-256 key agreement key that never leaves hardware and requires biometrics or the device passcode on every use. Returns the raw x-coordinate, no KDF. A key that stays unlocked for a time window "silently breaks" one site per approval. | Apple: `SecureEnclave.P256.KeyAgreement.PrivateKey` with a per-use biometric access control (per the Swift smoke test comment). Android: StrongBox or hardware Keystore key. |
| `IdentityKeyProvider` | `public_key() -> X9.63`, `sign(message) -> DER` | ECDSA P-256 over SHA-256. Should not require biometrics per use; the app asks for approval before answering a session. | Apple: `SecureEnclave.P256.Signing.PrivateKey`. Android: Keystore EC key. |

Both smoke tests implement these with software keys (CryptoKit in Swift,
`java.security` in Kotlin) and check that the core accepts their outputs.

Neither interface has a hardware implementation yet. The claim that the Secure
Enclave and Android Keystore return exactly the raw x-coordinate from key
agreement comes from code comments and the software smoke tests, not from a
device. **[unverified]**

### 8.2 Binding surface (UniFFI)

Objects: `KeyShare`, `SetupSession`, `ReshareSession`, `Vault`,
`UnlockedVault`, `VaultLog`, `QuickStore`, `SessionInitiator`,
`SessionResponder`, `SecureSession`. Functions: `normalize_host`,
`reshare_finalize`, `read_offer`, `roster_fingerprint`. Records: `Entry`,
`Credential`, `VaultContents`, `SyncResult`, `OfferInfo`, `InitiatorResult`.
Error type `VultiError` with cases `Malformed`, `NotEnoughDevices`, `BadPeer`,
`DeviceKey`, `UnknownDevice`, `HandshakeFailed`, `StaleShare`, `Other`.

The bindings hide everything else: threshold, member ids and protocol objects
are fixed or opaque. `QuickStore.get` clones the store before calling the key,
so the store is not locked while a biometric prompt is showing.

### 8.3 Browser extension

Source: `extension/`. Manifest V3; permissions `nativeMessaging`, `activeTab`,
`scripting`, `storage`. The content script runs in the top frame of `https://`
pages and `http://localhost` / `http://127.0.0.1`.

Trust rules as coded in `background.js`:

- The host sent to the app always comes from the browser (tab URL or message
  sender URL), never from page content.
- Credentials are requested only on a user action (popup button or the
  Cmd/Ctrl+Shift+L shortcut), for the active tab's top frame. One request is
  one approval in the app.
- **Fast fill.** `query {host}` to the app. With one login, fill it. With
  several, the popup sees only usernames; the passwords stay in the background
  worker's memory for up to 60 seconds while the user picks. Before filling,
  the worker re-reads the tab URL and refuses if the host changed during the
  approval. Filling is injected with `chrome.scripting.executeScript` into
  frame 0; it fills the first visible usable password field (preferring one
  not marked `new-password`) and a nearby username field.
- **Fast save.** The content script watches submit, button clicks and Enter,
  captures the username and password typed into the form, and sends them to
  the worker. The worker keeps them in `chrome.storage.session` for 5 minutes
  per tab and shows a "+" badge. Saving needs a click in the popup. The popup
  also has a manual "Add login" form.
- Messages other than "submitted" are accepted only from the extension's own
  popup page.

### 8.4 Native messaging protocol and the dev host

Source: `crates/vulti-host/src/main.rs`. Framing: 4-byte native-endian length,
then UTF-8 JSON, 1 MiB maximum.

| Request | Reply |
|---|---|
| `{"type":"status"}` | `{"ok":true,"dev":true}` (a product app would omit `dev`; the popup warns when it is set) |
| `{"type":"query","host":H}` | `{"ok":true,"credentials":[{username,password}...]}` |
| `{"type":"save","host":H,"username":U,"password":P}` | `{"ok":true}` |
| any error | `{"ok":false,"error":"..."}` |

The dev host is not the product. Its device key is a hex file
(`~/.vulti-dev/device.key`, mode 0600) with no approval and no hardware. It
creates a vault by running the DKG locally and discarding the shares, so its
vault can be written to but never unlocked. On `save` it normalises the host,
seals a new entry with `quick = true` into `log.json`, and upserts the login
into `quick.json`. `scripts/install-dev-host.sh` registers it for Chrome on
macOS only, under the name `com.vulti.host`. In the product the Mac app is
meant to play this role with the key in the Secure Enclave.

### 8.5 Platform reach of fill and save

Written from memory, not checked. **[unverified: needs verification]**

| Browser and OS | Extension possible | Route for fill/save |
|---|---|---|
| Chrome on macOS | Yes | This extension + native messaging to the Mac app |
| Safari on macOS | Yes | This extension, wrapped as a Safari web extension by Xcode, talking to the containing app |
| Safari on iOS | Yes | Same, wrapped by Xcode, talking to the iPhone app |
| Chrome on iOS | No extensions | iOS system AutoFill credential provider in the iPhone app |
| Chrome on Android | No extensions | Android autofill service in the Android app |

Whether `background.js` runs unchanged in Safari (it uses the `chrome.*`
namespace, `chrome.storage.session` and `sendNativeMessage` with a host name)
has not been checked. **[unverified]** No AutoFill provider or autofill
service code exists.

## 9. Decisions already made

| Decision | Reason |
|---|---|
| Threshold ECDH instead of threshold signing (DKLS, EdDSA or Schnorr as in Vultisig). | A vault needs decryption, not signatures. With threshold ECDH, two devices produce `x·R` and the secret `x` is never reconstructed (`unlock.rs`). |
| P-256 everywhere. | It is the only curve the Apple Secure Enclave and Android hardware keystores support (`group.rs`). This matters for the identity and device keys; the key share is handled in software (section 5.1). |
| Core in Rust. | One implementation serves Swift, Kotlin and the dev host. |
| Two-level key hierarchy: threshold key wraps the entry key; entries are sealed to the entry public key. | Lets a locked device add entries with public material only; one threshold unlock per session opens everything (`vault.rs`). |
| Removals from the vault log must be signed by the retire key, which only an unlocked session has. | So a single device can add records but cannot remove records on other devices (`sync.rs`). |
| A login saved while locked is a proposal. New site and username: it becomes an entry at the next unlock. Existing login: it is a pending save the user must accept. | Only records authenticated by an unlocked session can edit or delete, so one device on its own cannot change or remove what is in the vault (section 6.6). This replaced an earlier automatic merge. |

## 10. Limitations

### 10.1 "One site per approval" is not hardware-enforced on Apple

Rebuilding the quick store after an unlock needs one device-key operation per
site. The plan is to cover the whole rebuild with one approval by reusing one
authenticated `LAContext`, then go back to one approval per lookup
(`quick.rs` `DeviceKey` comment; `vulti-ffi` `QuickStore.rebuild` comment).
A key that can be used several times under one approval means one site per
approval is enforced by the app, not the hardware: code running inside the app
at the moment the user approves could ask for more than one site. A stolen
store file or a stolen locked device still gets nothing. The statement about
Apple's API is from memory and has not been checked on a device. Android's
per-use behaviour has not been checked either. **[unverified]**

### 10.2 An unlocked device holds the entry key

Once a device is fully unlocked, `e` is in its memory. The threshold protects
data at rest and the loss of one device. It does not protect against malware
on an unlocked machine. Because `e` is never rotated, a copied `e` stays
useful forever.

### 10.3 A lost device's quick store cannot be revoked

The lost device's quick store and device key remain usable by whoever has the
device and can pass its approval (including with its passcode). A reshare does
not affect them. Passwords that were quick-enabled on it should be rotated.
Nothing records which entries were quick-enabled on which device; since the
`quick` flag is vault-wide, in practice every quick entry is on every device
that rebuilt its quick store after its last change.

### 10.4 Merge uses device clocks; nothing is pruned

Among authenticated versions of one entry, merge is last-writer-wins by
`updated_at`, which each unlocked device sets from its own clock. A device with a fast clock wins; a save made on a device with a slow
clock can be silently replaced by an older version (its record is retired).
Retirement hashes and deletion markers are never pruned, so the log grows
forever.

### 10.5 Not audited

The protocol code (DKG, reshare, threshold unlock, handshake, sync) is
original work on standard primitives (P-256, SHA-256, HKDF, ChaCha20-Poly1305,
XChaCha20-Poly1305, ECDSA, RFC 9380 hash-to-curve) and has not been
independently audited.

### 10.6 Not built

- Any network transport or relay between devices.
- The Mac, iPhone and Android apps.
- Hardware implementations of `DeviceKeyProvider` and `IdentityKeyProvider`.
- Persistence and update of the device roster (no code stores it or replaces a
  lost device's identity key).
- Relay code for the phone-to-backup link during setup.
- Deleting old key shares after a reshare.
- An iOS AutoFill credential provider or an Android autofill service.
- A production native messaging host (the Mac app).

## 11. Build and test status

- **Rust core.** 29 integration tests: 13 in `tests/flow.rs`, 9 in
  `tests/pairing.rs`, 7 in `tests/sync.rs`. All pass. There are no unit tests
  inside `src/`.
- **Swift and Kotlin.** `scripts/build-bindings.sh` regenerates the bindings
  and runs both smoke tests on the Mac (Kotlin on the desktop JVM against the
  macOS library), using software keys. Both pass.
- **Browser extension.** Only syntax-checked. Never loaded or run in a
  browser.
- **Android device.** The test app in `android/app` runs the end-to-end
  checks on a Pixel 10a (GrapheneOS, Android 17) and passes, with the
  quick-tier key and identity key held in the StrongBox secure element. The
  keys in that test are not gated on biometrics, and all three shares live in
  one process, so it shows the code runs on the hardware, not a real
  three-device flow.
- **iOS.** `scripts/build-ios.sh` builds `bindings/ios/VultiFFI.xcframework`
  (iOS device, iOS simulator, macOS; arm64 only). The Swift smoke test links
  against the simulator slice. Nothing has run on an iPhone or a simulator.
- **Apps.** Mac, iPhone and Android companion apps are being written against
  `docs/APP-PROTOCOL.md`; none has been run on a device yet.

Properties with no test: DKG with an equivocating dealer; a replacement
device given forged old public shares; a substituted vault public blob; reuse
of a captured partial; quick-store behaviour across two
snapshots; host normalisation of internationalised names.

## 12. Decisions for the owner to confirm or change

1. **Resolved.** One paired device can no longer change or delete entries
   (issue 1, fixed).
2. **Resolved.** Entries are no longer merged automatically (issue 2, fixed).
3. **Auto-accepting new logins.** A locked save for a site and username the
   vault does not have becomes an entry without asking. Keep, or ask for
   those too?
4. **Browser saves default to quick-enabled** (dev host sets `quick = true`).
   Keep?
5. **Passcode for the quick tier.** Should the device key accept the device
   passcode, or biometrics only?
6. **Bind partial unlocks to a session.** Should a partial be bound to a fresh
   per-unlock challenge or the session id, so it cannot be reused (issue 3)?
7. **Fingerprint coverage.** Should the roster fingerprint also cover the
   vault public blob and the verification shares (issues 4, 6)?
8. **Entry key rotation.** Should a reshare (or a separate operation) rotate
   `e` and re-seal the vault, so a lost or once-compromised device's knowledge
   of `e` expires (issue 7)?
9. **Key share storage class.** Device-only, non-syncing, excluded from
   backups (issue 8)?
10. **Quick-tier scope.** One slot per registrable domain means every
    subdomain (and every port on `localhost`) shares credentials. Keep?
11. **Log growth.** Accept that retirements and deletion markers are never
    pruned, or design compaction?

## 13. Issues found while writing

None of these were fixed. Severity words are the author's judgement.

1. **FIXED. A single device could overwrite or delete entries through
   last-writer-wins.** Reconcile used to trust any decryptable record, so a
   locked or compromised device could replace a password by guessing the site
   and username, or edit or delete an entry whose id it knew. Records written
   by an unlocked session are now authenticated and locked saves are
   proposals (section 6.6). Covered by
   `a_single_device_cannot_change_or_delete_existing_entries`.
2. **FIXED. The merge was broader than "saved while locked".** It joined any
   two live entries with the same site and username, switched the quick tier
   on, and took notes from the newest version. There is no automatic merge
   any more; accepting a pending save changes only the password.
3. **Partial unlocks are not bound to a session or a fresh challenge.**
   (`unlock.rs`, `vault.rs`.) The unlock challenge is the fixed ephemeral of
   the wrapped entry key, and the DLEQ challenge hashes only id, verification
   share, `R`, point and commitments. A partial seen once can be replayed
   until the next reshare, so a device that ever received a companion's
   partial can unlock again later without that companion. Separately,
   `KeyShare.partial_unlock` in the bindings accepts any point, so the
   answering app must itself check that the requested challenge equals its own
   `Vault.unlock_challenge()`; otherwise it serves `s_i·X` for arbitrary `X`
   (a static Diffie-Hellman oracle on the share). Nothing else is currently
   sealed to `P`, so the practical effect of the second point is limited.
   **[inferred]**
4. **The roster fingerprint does not cover the vault public blob.**
   (`pairing.rs` `Roster::fingerprint`, `vulti-ffi` `roster_fingerprint`.) It
   covers identity keys and `P` only. `Vault.create` runs on one device and its
   output is copied to the others. A device given a substituted blob (an `E`
   whose secret an attacker knows, a wrapped key sealed to `P` by the attacker,
   a matching retire public key) would seal its locked adds to the attacker's
   key, and its own unlocks would succeed. Detection would only come
   indirectly, when its retirements fail on other devices. Who could
   substitute it: a relay, or the creating device (which knows `e` anyway).
   Untested. **[inferred]**
5. **"Check the vault key against the pairing QR" is not possible.**
   (`sharing.rs` `reshare_finalize` doc, `vulti-ffi` `KeyShare.vault_public_key`
   and `reshare_finalize` docs.) The offer format (`pairing.rs` `Offer`)
   carries purpose, session id, identity key, ephemeral and secret, but no
   vault key. The check that exists is the roster fingerprint after the
   reshare.
6. **DKG dealings are unsigned and their consistency across devices is not
   checked.** (`sharing.rs`.) Each device computes verification shares from
   the commitments it received. A dealer, or whoever relays dealings, can send
   different higher-order commitments to different devices while keeping the
   same constant term. `P`, and so the fingerprint, would match, but the
   verification shares would differ between devices and some unlocks would
   fail. This is a denial of service rather than a disclosure, as far as the
   author can see. Untested. **[inferred]**
7. **A reshare does not retire old shares or rotate the entry key.**
   (`sharing.rs`, `vault.rs`.) `P`, `e` and the wrapped `e` are unchanged, and
   old-epoch shares still combine with each other under the old public shares.
   No code deletes a survivor's old share. If any old share survives anywhere
   (an un-deleted keychain item, a backup, a synced keychain), it combines with
   the lost device's share. Anyone who ever obtained `e` keeps access, and
   there is no operation to change `e`.
8. **The key share is a software secret.** (`sharing.rs` `KeyShare` derives
   `Serialize` including the scalar; `vulti-ffi` says "hardware-backed
   keychain".) The share is used in process memory and stored as JSON; its
   at-rest protection is the keychain item's class. If that item is allowed to
   sync (for example via iCloud Keychain), one Apple account could hold two
   shares. **[inferred]**
9. **Quick-store decoys can be told apart with two snapshots.** (`quick.rs`.)
   A real slot's tag is a deterministic function of device key and domain, so
   it is the same after every rebuild; decoy tags are fresh random values each
   rebuild. Anyone with two copies of the store file from different times
   (backups, for example) can separate real slots from decoys and see which
   real slots changed. Also, decoys are always one 256-byte bucket, so a real
   slot with enough logins to need two buckets stands out. **[inferred]**
10. **Vault log records are not padded.** (`vault.rs` `seal_entry`.) The
    record length reveals the length of the entry JSON (host, username,
    password, notes) to anyone who holds the log or watches sync.
11. **Reconcile retires anything it cannot read.** (`sync.rs` step 1.) A record
    written by a future format (for example a new AAD version) would be retired
    by an older client, and the retirement would propagate to every device with
    a valid signature.
12. **`Session::open` increments its counter without an overflow check**,
    while `seal` uses `checked_add` (`pairing.rs`). Not reachable in practice
    (2^64 messages); noted for consistency.
13. **Session purpose is not enforced by the core.** (`pairing.rs`.) Purpose is
    bound into the keys and reported to the app, but a session opened as Pair
    could be used to carry unlock messages unless the app checks `purpose()`.
14. **Popup text is inaccurate.** (`extension/popup.js`.) "It reaches your other
    devices at the next full unlock." Records sync while locked; what waits
    for the next full unlock is reading and merging them.
15. **Fill applies a registrable domain's logins to every subdomain.**
    (`quick.rs` `normalize_host`, `extension/background.js`.) A login for
    `example.com` is offered on any `*.example.com` page, including subdomains
    that serve other parties' content when the domain is not listed in the
    Public Suffix List's private section. Ports are dropped, so all
    `localhost` ports share one slot. This is a design property to confirm
    (decision 10) more than a bug.
16. **The background worker's in-memory hold of several logins may not
    survive.** (`extension/background.js` `held`.) A Manifest V3 service
    worker can be stopped between the popup's "fill" and "fill-choice"
    messages, which would lose the held credentials and show "That took too
    long". Minor; untested because the extension has never run.
    **[inferred]**
