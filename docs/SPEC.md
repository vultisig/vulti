# Vulti design specification

This document describes the design of Vulti as it is implemented in this
repository (workspace version 0.1.0): the keys, the protocols, the storage
and their security properties. Where it and the code disagree, the code is
right and this document is wrong. The wire protocol between the apps is
`docs/APP-PROTOCOL.md`; the screens are `docs/APP-UI.md`.

Statements marked **[inferred]** were reasoned from the code or from platform
knowledge rather than read directly in the code. Statements marked
**[unverified]** are about platform behaviour that nobody has checked on a
device.

None of this code has been independently audited (10.5).

## 1. Purpose and scope

Vulti is a password manager. Its vault is protected by a key that is split
2-of-3: across three of the owner's devices, across two devices and an
offline emergency key (6.21), or across one device and two emergency keys
(6.27). The devices can be any mix of Macs, iPhones,
Android phones and Windows or Linux computers. There is no server and no
account; the devices talk to each other on the local network.

The owner's requirements are:

1. **Full tier.** Any two shares together can read everything in the vault:
   two devices, or one device and an emergency key. A full unlock between
   two devices is started by scanning a QR code shown by one with the other.
2. **Quick tier.** A single device, after biometrics or the device passcode,
   can look up the username and password for one site at a time. The lookup
   is blind: whoever holds the quick store cannot tell which sites are in it.
   A lookup for a site with nothing stored returns nothing. A single device
   can never list or dump the vault. On the device's own home screen the
   user may type a bare site name (`github`), which returns the logins of
   every site with that name; browsers and autofill only ever ask for an
   exact site.
3. **Add while locked.** A single device can add a login (site, username,
   password) without unlocking. The addition syncs to the other devices and is
   merged into the vault at the next full unlock.
4. **Lost device.** Two remaining shares (two devices, or one device and the
   emergency key) run a reshare that brings in a new device and makes the
   lost device's key share useless. A one-device vault comes back from a
   backup and its code and key (6.27).
5. **Browser extensions** for fast fill and fast save, and the platforms'
   own AutoFill.

This document covers what exists in the repository:

| Component | Path | What it is |
|---|---|---|
| Core library | `crates/vulti-core/` | All cryptography and protocol logic, in Rust. |
| Bindings | `crates/vulti-ffi/` | The Swift and Kotlin API, generated with UniFFI 0.33 into `bindings/`. |
| Browser relay | `crates/vulti-relay/` | The Windows and Linux app's native-messaging host: relays the extension's frames to the app over a local socket (8.6). |
| Dev host | `crates/vulti-host/` | A development-only native messaging host for the extension. Not the product. |
| Extension | `extension/` | A Manifest V3 browser extension for Chromium browsers and Firefox. |
| Apple apps | `apple/` | One SwiftUI codebase: the Mac app with its browser native-messaging helper, the iPhone app with AutoFill and share-sheet extensions, and a loopback test harness. See `apple/README.md`. |
| Android app | `android/` | `:vault`, the app (Jetpack Compose) with an autofill service, a passkey provider and a plain-Kotlin protocol engine; `:app`, the on-device test of the core and the keystore. See `android/README.md`. |
| Windows and Linux app | `desktop/` | Kotlin with Compose Multiplatform; compiles the Android protocol engine in place (8.6). See `desktop/README.md`. |
| Smoke tests | `bindings/swift-smoke/`, `bindings/kotlin-smoke/` | End-to-end use of the bindings from Swift and Kotlin. |
| Build scripts | `scripts/` | Bindings, iOS xcframework, Android libraries, desktop native parts, the extension, dev host install. |

The apps talk to each other over the local network only
(`docs/APP-PROTOCOL.md`). What is not built is listed in 10.6.

## 2. Terms

These words are used with one meaning throughout.

- **Device**: one of the devices of a vault, one, two or three. Each has a
  **device id**, 1, 2 or 3, which is also the x-coordinate of its key share.
  The setup host is 1 and the others 2 and 3 in the order they joined; a
  replacement takes the lost device's id. Nothing ties an id to a kind of
  device.
- **Emergency key**: a key share with id 4, kept offline (6.18); a
  one-device vault has a second, id 5 (6.27). The
  bindings fix the threshold at 2; the members are `[1, 2, 3]` (three
  devices), `[1, 2, 3, 4]` (three devices and a key), `[1, 2, 4]` (two
  devices and a key) or `[1, 4, 5]` (one device, a code and a key)
  (`crates/vulti-ffi/src/lib.rs`).
- **Key share**: a device's Shamir share `s_i` of the threshold secret.
- **Threshold key**: the vault's 2-of-3 public key `P = x·G`, on P-384. The
  secret `x` is never computed anywhere.
- **Shamir key**: `k`, a second secret shared 2-of-n beside `x`, with no
  public commitment. The vault secret is wrapped under both (5).
- **Vault secret**: `m`, 32 random bytes from which every vault key is
  derived (5).
- **Epoch**: a counter on the key shares, 0 after setup, +1 per reshare.
  A device may keep its share of the epoch before, its **previous
  share**, beside the current one until the other devices are known to
  hold theirs (6.8).
- **Entry key**: the P-384 scalar `e` and an ML-KEM-768 key, both derived
  from `m`; its public half is `(E, ek)`. Entries are sealed to it.
- **Retire key**: an ECDSA P-384 and ML-DSA-65 key pair derived from `m`.
  It signs removals from the vault log.
- **Entry**: one login or note (id, host, username, password, notes, quick
  flag, `created_at`, `updated_at`, deleted flag).
- **Record**: one sealed version of one entry, as stored in the vault log.
  Named by the SHA-256 of its ciphertext (the **record id**).
- **Vault log**: a device's set of records plus its set of signed
  retirements. Contains only ciphertext, hashes and signatures.
- **Retirement**: a record id listed in a batch signed with the retire key.
  Causes every device to drop that record.
- **Reconcile**: the operation an unlocked session runs to read the whole
  vault, keep the newest authenticated version of each entry, turn locked
  saves into new entries or pending saves, and retire superseded records.
- **Authenticated record**: a record carrying a MAC under the author key,
  which is derived from `m`. Only an unlocked session can write one, and only
  authenticated records can edit or delete an entry.
- **Proposal**: a record without that MAC, written by a single locked device.
- **Pending save**: a proposal that would change an existing entry. It
  changes nothing until an unlocked session accepts or rejects it.
- **Locked** / **unlocked**: a device is unlocked while it holds `m` (and so
  `e`) in memory after a full unlock; otherwise locked.
- **Full unlock**: two devices each compute a partial unlock; one of them
  combines the partials and recovers `m`.
- **Partial unlock**: `s_i·R` for the unlock challenge `R`, with a proof,
  sent with `k_i`.
- **Unlock challenge**: the ephemeral point `R` inside the wrapped vault
  secret.
- **Identity key**: a device's long-term signing key: ECDSA P-256, meant to
  live in hardware, and ML-DSA-65. A handshake needs both signatures.
- **Device key**: a device's ECDH P-256 key for the quick tier. Meant to live
  in hardware and require user approval on every use.
- **Quick store**: a device's local, blind table of quick-tier logins. Never
  synced.
- **Slot**: one row of the quick store: a tag and an encrypted blob. A
  **host slot** holds the logins of one registrable domain. A **name slot**
  holds the logins of every registrable domain with one site name.
- **Registrable domain**: the host reduced by the Public Suffix List
  (`login.bank.co.uk` → `bank.co.uk`). Computed by `normalize_host`.
- **Site name**: the first label of a registrable domain (`github.com` →
  `github`, `bank.co.uk` → `bank`, `localhost` → `localhost`). IP addresses
  have none. Computed by `site_name`.
- **File entry**: an entry whose `file` field is set. It has no host,
  username or password.
- **Blob**: one file, encrypted under its own random key. Stored and sent
  outside the vault log.
- **Blob id**: the hex SHA-256 of a blob. Its file name on a device and
  what a device asks another for.
- **Host** / **guest**: in the app protocol, the device showing a QR and the
  device scanning it.
- **Link**: the session two devices keep open after an unlock, over which
  they sync live until one of them locks.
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
| Look up logins by bare site name | No | Yes, one name per approval, typed on the device only | Yes |
| Add an entry | Yes (seal to `E`) | n/a | Yes |
| Read, list or open a file | No | No | Yes |
| Add a file | Yes, as a proposal; its blob stays on the device (6.10) | n/a | Yes |
| Read a card, ID, Wi-Fi network, note or SSH key | Only what the quick store keeps (6.24, 6.25) | No | Yes |
| Add a new card, ID, Wi-Fi network, note or SSH key | Yes, as a proposal; never an edit or delete of one (6.16) | n/a | Yes |
| Sign with an SSH key in the device (6.31) | No | Yes, one signature per approval, on that device only | Yes |
| Sign with an SSH key two devices sign with (6.31) | No | Half: its part of one signature per approval (or for 15 minutes); a second device must give the other | Yes, with a second device's part |
| Sync records with another device | Yes | n/a | Yes |
| Remove a record from the log (sign a retirement) | No | No | Yes |
| Change or delete an entry's content | No; it can only propose a save (6.6) | No | Yes |
| Rebuild the quick store | No | No | Yes |
| Take part in a reshare | Only as one of two participants | No | Two devices are needed |

Notes on the table:

- A quick-tier lookup returns every username/password stored for the
  registrable domain, not one login. All subdomains of a registrable domain
  share one slot (`crates/vulti-core/src/quick.rs`, `normalize_host`).
- Only entries with `quick = true` and a non-empty password, a one-time
  code or a passkey are copied into quick stores. The `quick` flag is per entry and vault-wide: every device that
  rebuilds its quick store after a full unlock gets every quick entry,
  including the backup device (`QuickStore::rebuild`). A one-time code is
  there only as that device's piece, unless it is kept on one device (6.23).
- Notes (entries with no valid host) are never in the quick tier.
- A bare-name lookup (`QuickStore::find` with no dot in the query) returns
  the logins of every registrable domain with that site name, so one approval
  can cover several sites (`google.com` and `google.de`). It matches the
  whole name only: `goog` finds nothing. Fill from a browser uses the exact
  lookup (`get`) and never falls back to a name (tested in
  `find_matches_a_bare_site_name_across_domains`). System AutoFill on iPhone
  and Mac uses it first; only when nothing matches does it list the logins
  of other sites with the same name, each with its site, for the person to
  pick (`QuickTier.fill`). A look-alike domain with the same name is offered
  that list.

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
  It still combines with a previous share for as long as a device keeps
  one (6.8).
- **A copy of any stored or synced file.** The vault log and the public
  material contain no plaintext. The quick store contains no host names; a
  host can only be tested by running the device key on it.
- **A network attacker or relay between devices.** Every device-to-device
  message is meant to travel inside a session. Sessions are keyed by an
  ephemeral P-384 ECDH exchange and an ML-KEM-768 encapsulation, both halves
  of both identity keys sign the transcript, and later sessions only accept
  pinned identity keys (`crates/vulti-core/src/pairing.rs`).
- **An attacker who can compute discrete logs on P-256, or who records
  ciphertext now to open later.** Records, backups, the vault secret's
  wrapping and the sessions each need a post-quantum half as well as a
  classical one (`docs/PQ-HYBRID.md`). The device key is the exception: it
  is P-256 only (PQ-HYBRID 4.1).
- **One compromised or buggy locked device trying to delete records on the
  others.** Retirements must carry a signature from the retire key, which only
  an unlocked session has (`crates/vulti-core/src/sync.rs`, `VaultLog::apply`;
  tested in `tests/sync.rs` `a_single_device_cannot_delete_or_replace_records`).
  Entry contents are protected separately: only authenticated records can
  edit or delete (6.6).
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
- **Two compromised devices, or one device and the emergency key.** Two
  shares are the threshold. In a one-device vault the key is used every
  day and so tends to be kept near the device (6.27).
- **Both keys of a one-device vault and a backup of it** (6.27), with no
  device.
- **A compromised device at the moment the vault is created.** The vault is
  created on one device (the setup host), which generates `e` in its memory
  before wrapping it (`VaultPublic::create`). The host then stays
  unlocked with `e` in memory until it locks. If that device is compromised then, the
  threshold never protected anything. **[inferred]**
- **Someone on the local network during setup.** Setup shows no code or
  fingerprint; it is assumed to be done in private (6.3, issue 19).
- **Someone who has one device and its passcode.** The quick-tier key is meant
  to accept biometrics or the device passcode. With the passcode, the holder
  can approve one lookup after another and so read every quick entry whose
  domain they can guess. **[inferred]**
- **An unlocked device with a wrong clock.** Among authenticated versions of
  an entry, merge is last-writer-wins on device-supplied timestamps (sections
  6.6 and 10.4). A locked device's timestamps no longer matter.
- **A malicious app build or a compromised build machine.** Out of scope.
- **Traffic analysis.** Record counts, record sizes (issue 10), quick-store
  slot counts, and the timing of syncs are visible to whoever sees the files
  or the traffic.

## 5. Keys and key hierarchy

Every vault is a version 3 vault: hybrid, with a classical and a
post-quantum half for every key that protects vault data
(`docs/PQ-HYBRID.md`, which gives the constructions in full).

```text
DKG among the members (devices 1, 2, 3; or 1, 2 and the emergency key 4;
or 1 and the keys 4 and 5)
  └─ key shares (s_i, k_i), one per member, in its vault slot:
       │  s_i  2-of-n Shamir share of x (P-384, Feldman commitments)
       │  k_i  2-of-n Shamir share of a random k (no commitments)
       │  any two members each send a partial s_i·R with a DLEQ proof, and k_i;
       │  the partials combine (Lagrange) into x·R and the k_i into k.
       │  x itself is never formed.
       ▼
threshold key P = x·G (P-384)               (stable across reshares)
  └─ wraps, under x·R and k → vault secret m          "vulti/vault-key/v3"
       └─ derives (PQ-HYBRID 5.2):
            ├─ entry key (e, dk)  P-384 + ML-KEM-768; every record is sealed to
            │                     (E, ek) with the hybrid seal, AAD "vulti/entry/v1"
            ├─ retire key         ECDSA P-384 + ML-DSA-65
            │                     └─ signs → batches of retired record ids
            ├─ author key         HMAC on records an unlocked session writes
            └─ decoy m            the decoy vault's keys, derived the same way

Per device, independent of the vault:
  identity key (ECDSA P-256, hardware, + ML-DSA-65)   signs handshake transcripts
  device key   (ECDH P-256, hardware, approval on every use)
                 └─ derives → quick-store slot tag + slot key, per registrable domain
                              and per site name
```

`R` is the ephemeral point inside the wrapped vault secret. It is fixed when
the vault is created and never changes (`VaultPublic::unlock_challenge`).

Why two levels: entries are sealed to the public entry key `(E, ek)`, so any
device, locked or not, can add an entry using only public material. Reading
needs `m`, which needs a full unlock (`crates/vulti-core/src/vault.rs`,
`vault3.rs`).

### 5.1 Key inventory

| Key | Type | Where it is held | Secret | Source |
|---|---|---|---|---|
| Key share `(s_i, k_i)` | P-384 scalar and a 32-byte scalar | Serialised (JSON) by `KeyShare.to_bytes()` into the vault's slot, sealed under a key derived with the device key (6.9), on every platform. Used in process memory. The emergency shares (ids 4 and 5) are kept offline (6.18). | Yes | `sharing.rs`, `pq_share.rs`, `vaults.rs`, `vulti-ffi/src/lib.rs` |
| Public shares | `P`, threshold, epoch, `s_i·G` for each id | Any storage; may be synced | No | `sharing.rs` `PublicShares` |
| Threshold secret `x`, Shamir key `k` | P-384 scalar; 32-byte scalar | Never stored; `k` is held in memory by the setup host and formed by an unlock | n/a | `sharing.rs`, `unlock.rs`, `pq_share.rs` |
| Vault secret `m`, and the entry key `e`, retire key and author key derived from it | 32 bytes; P-384 + ML-KEM-768; ECDSA P-384 + ML-DSA-65; HMAC key | Only in memory of an unlocked session, and briefly on the creating device | Yes | `vault3.rs` |
| Entry public key `(E, ek)`, wrapped `m`, retire public keys | `VaultPublic` | Any storage; may be synced | No | `vault.rs`, `vault3.rs` |
| Identity key | ECDSA P-256, and an ML-DSA-65 seed | P-256: Secure Enclave (Apple), StrongBox / TEE (Android) or TPM (Windows, Linux); software fallback on Apple, Windows and Linux (8.1, 8.6). ML-DSA: software, in the same protected store (PQ-HYBRID 3.2) | Yes | `pairing.rs` `IdentityKey`, `pq_identity.rs` |
| Device key | ECDH P-256 | Secure Enclave with user presence (Apple), StrongBox / TEE with a 15 s authentication window (Android), TPM with an app-kept 15 s window (Windows, Linux); software fallback on Apple, Windows and Linux (8.1, 8.6) | Yes | `quick.rs` `DeviceKey` |
| Session keys | ChaCha20-Poly1305, one per direction | Memory, for the life of a session | Yes | `pairing.rs` |
| Slot key | XChaCha20-Poly1305, one per (device, registrable domain) and one per (device, site name) | Derived on demand, never stored | Yes | `quick.rs` |

The identity and device keys are P-256 because that is the only curve the
Secure Enclave, StrongBox and TPMs offer. The device key has no
post-quantum half (PQ-HYBRID 4.1). Every key the core holds in software is
P-384. The key share is not a hardware key: the core multiplies by the
share scalar in ordinary memory and serialises it as JSON. Its protection
at rest is what the platform storage in the table gives it (see issue 8).

## 6. Protocols

Every message between devices is an opaque byte string to the core. Transport
is the app's responsibility (`pairing.rs` module comment). The apps use TCP
on the local network, found by Bonjour / DNS-SD as `_vulti._tcp`, with
length-prefixed JSON frames; the order of messages is in
`docs/APP-PROTOCOL.md`. There is no relay server and no Bluetooth transport,
so devices must be on the same Wi-Fi, or reach each other over Tailscale
(APP-PROTOCOL.md "Over Tailscale"). Serialised protocol objects cross the bindings
as JSON blobs; curve points that the platform must handle are X9.63
uncompressed (65 bytes for P-256, 97 for the P-384 vault key) at the
binding boundary (`vulti-ffi/src/lib.rs`).
Inside the core, points are SEC1 compressed (33 bytes).

### 6.1 Sealing primitives

Everything sealed to the vault (records, the backup header, activity cells)
uses the hybrid seal: P-384 ECDH and ML-KEM-768, then ChaCha20-Poly1305
(`crates/vulti-core/src/seal3.rs`, PQ-HYBRID 5.1). Opening needs both
halves; a full unlock opens it with the entry key derived from `m`.

What is sealed to a device key (share packages, 6.11; device packages,
6.26) uses P-256 ECIES, since the device key is a P-256 hardware key
(`crates/vulti-core/src/seal.rs`). To seal `m` to public key `Q` with
associated data `aad`:

1. Pick a random scalar `r`. `R = r·G`, `Z = r·Q`.
2. `k = HKDF-SHA256(salt = none, ikm = Z || R || Q, info = "vulti/seal/v1")`,
   32 bytes. Points are 33-byte compressed encodings.
3. `c = ChaCha20-Poly1305(k, nonce = 0^96, m, aad)`. The all-zero nonce is
   used because each key is used once (fresh `r` per seal).
4. Output `R (33 bytes) || c`.

Opening needs the private scalar `q` (compute `Z = q·R`), which for a device
key is one hardware operation.

### 6.2 Pairing handshake and session

Source: `crates/vulti-core/src/pairing.rs`, `pq_identity.rs`. Tests:
`tests/pairing.rs`, `tests/pairing_v3.rs`.

Roles: the **initiator** shows a QR code; the **responder** scans it. Each
session has a **purpose**: Pair (1), Unlock (2), Reshare (3), Share (4) or
Sync (5).

The handshake is hybrid (PQ-HYBRID 6): the ephemerals are P-384, the
response carries a one-time ML-KEM-768 key and the finish its ciphertext,
and each side signs with both halves of its identity key (ECDSA P-256 and
ML-DSA-65). There are still three messages.

**Offer (QR).** Bytes: `0x03 (version) || purpose (1) || session_id (16) ||
initiator identity key (33, P-256) || initiator ephemeral (49, P-384) ||
secret (16)`, 116 bytes. QR text is `"VULTI1:"` followed by upper-case hex
(239 characters, so the QR can use alphanumeric mode). The initiator's
ML-DSA key is not in the offer; it comes in the finish.

**Response.** The responder:

1. If it has a pinned list (`allowed`), refuses an offer whose identity key is
   not in it (`UnknownDevice`).
2. Picks a P-384 ephemeral and a one-time ML-KEM-768 key pair `(dk_r,
   ek_r)`, and computes the transcript hash
   `th1 = SHA-256("vulti/handshake/v3" || offer bytes || responder identity ||
   responder ephemeral || ek_r || responder ML-DSA key)`.
3. Derives a tag `HKDF-SHA256(salt = QR secret, ikm = x(DH(ephemerals)) ||
   th1, "vulti/hs2/confirm/r")`, which proves it knew the QR secret.
4. Sends `identity (33) || ephemeral (49) || ek_r (1184) || ML-DSA key
   (1952) || tag (32) || ML-DSA signature (3309) || DER ECDSA signature`,
   both signatures over `"vulti/handshake/v3" || "/responder" || th1`.

**Finish.** The initiator:

1. Refuses a responder identity not in `allowed`, if a list was given.
2. Recomputes `th1`, checks the tag in constant time, and verifies both of
   the responder's signatures.
3. Encapsulates to `ek_r`, giving `(ct, ss)`, and computes `th2 =
   SHA-256("vulti/handshake/v3" || th1 || ct || initiator ML-DSA key)`.
4. Derives the keys: `HKDF-SHA256(salt = QR secret, ikm = x(DH) || ss ||
   th2)`, expanded with labels `vulti/hs2/key/i2r`, `vulti/hs2/key/r2i`,
   `vulti/hs2/confirm/i` (32 bytes each) and `vulti/hs2/code` (4 bytes →
   6-digit decimal code, `u32 mod 10^6`).
5. Sends `ct (1088) || ML-DSA key (1952) || confirm_i (32) || ML-DSA
   signature (3309) || DER ECDSA signature`, both over
   `"vulti/handshake/v3" || "/initiator" || th2`.

The responder decapsulates, checks `confirm_i` and both of the initiator's
signatures against the identity in the offer (and its pin, if it has one),
and only then gets a session. A wrong ciphertext fails at `confirm_i`. The
bindings make each initiator and responder single-use (`vulti-ffi`
`consumed()`).

A pinned identity is the P-256 key and the ML-DSA key (2017 bytes); a pin
of any other length is refused. A peer is refused on any handshake that
does not carry valid signatures from both.

**Trust decisions** are made by the caller:

- **First pairing** (`allowed = None`): the responder trusts the identity key
  in the QR it physically scanned; the initiator trusts whoever knew the QR
  secret. The core derives a 6-digit code for the user to compare on both
  screens. The apps do not show it: protocol v2 has the guest send
  `confirmed` at once (issue 19).
- **Every later session**: both sides pass the pinned identity keys; anything
  else is refused before vault material moves.
- An offer may be relayed over the network instead of a QR (for example
  between the two guests through the host during setup, 6.3). The relay then knows the QR secret, so
  this is only meant to be used with pinned identities on both sides.

**Session.** Two ChaCha20-Poly1305 keys, one per direction. Nonce = 4 zero
bytes || 64-bit big-endian message counter. AAD = session id. Messages must
arrive in order; replayed, reordered, dropped or reflected messages fail to
open (tested in `replayed_reordered_and_reflected_messages_fail`).

What is tested: two-way session, replay/reorder/reflection, QR round trip and
garbage rejection, pinned-only refusal on both sides, impersonation without
the private key, a responder who did not see the QR, tampering with each part
of the response, cross-session replay of a response, and changing the purpose
in transit (`tests/pairing.rs`, `tests/pairing_v3.rs`).

The core does not check that a session's purpose matches what it is later
used for; the app must (issue 13). Every app reads the purpose from the offer
before answering and refuses a code of the wrong kind.

### 6.3 Setup: pairing, roster, DKG, vault creation

Sources: `sharing.rs`, `vault.rs`, `pairing.rs` (`Roster`),
`vulti-ffi/src/lib.rs` (`SetupSession`, `Vault.create`,
`roster_fingerprint`). Test: `tests/pairing.rs`
`vault_setup_over_paired_sessions`.

Flow as run by the apps (`docs/APP-PROTOCOL.md` "Setup";
`apple/Shared/Core/Setup.swift`, `android/.../engine/Engine.kt`):

1. **Pair.** The host (any device: a computer or a phone) is device 1. It
   shows one QR per other device (purpose Pair, `allowed = None`); they
   become devices 2 and 3 in the order they scan (two devices: only 2, and
   the emergency key is 4, 6.21; one device: no pairing at all, 6.27).
   Nothing is confirmed by the user.
2. **Roster.** The host builds the roster (id → identity key) and sends it
   to both guests. Device 2 then opens a session with device 3, each pinning
   the other's identity key from the roster. The handshake and everything
   sent over that session is relayed by the host inside its own sessions
   with the guests; the host forwards it without reading it.
3. **DKG round 1.** Each device creates `SetupSession(device_id, context)`.
   `context` must be unique to this setup; the apps use `setup_id`, 16 random
   bytes chosen by the host. Each device picks a random degree-1
   polynomial `f_i(z) = a_i0 + a_i1·z` over P-384, publishes the **dealing**:
   commitments `C_i0 = a_i0·G`, `C_i1 = a_i1·G` and a Schnorr proof of
   knowledge of `a_i0`, with challenge
   `H("vulti/dkg-pok/v1"; context, dealer id, C_i0, R)`. Each part of the hash
   input is length-prefixed (`group.rs` `hash_to_scalar`).
4. **DKG round 2.** Each device sends `f_i(j)` privately to device `j`, over a
   session with `j`. Device 1 also picks the Shamir key `k` and sends each
   member its share `k_j` the same way, with no commitments
   (PQ-HYBRID 5.4).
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
6. **Check the vault key.** Each guest sends the host its `P`. The host
   compares both with its own and stops the setup if they differ.
7. **Create the vault.** The host calls `create_vault_unlocked(share)`: it
   picks the vault secret `m`, derives the entry key and the retire key from
   it, wraps `m` under `x·R` and `k` (`"vulti/vault-key/v3"`, PQ-HYBRID
   5.3), and sends the resulting public blob to the guests. Unlike `Vault.create`, it keeps `e` in an unlocked session, so the
   host goes straight to its vault list without a second device (tested in
   `the_creating_device_can_open_the_vault_straight_after_setup`). The
   guests end setup locked. Every device saves its key share, roster, vault blob and
   an empty log.

**Fingerprint.** The core has `roster_fingerprint(roster, P)`:
`SHA-256("vulti/roster/v1" || for each id in order: id || identity key ||
P)`, first 4 bytes as a big-endian integer mod 10^8, shown as `dddd dddd`. It
covers the identity keys and `P`, not the vault public blob or the
verification shares (issues 4 and 6). No app shows it (issue 19).

Dealings themselves are not signed by identity keys; their authenticity rests
on the transport (issue 6).

### 6.4 Full unlock

Sources: `unlock.rs`, `vault.rs`, `vulti-ffi/src/lib.rs`. Tests:
`tests/flow.rs`, and the session-carried unlock in both smoke tests.

In the apps an unlock unlocks both devices and leaves them linked
(`docs/APP-PROTOCOL.md` "Unlock and link"). Any device can host the QR; a
host asks for approval before showing it, since finding the vault needs the
device key. Any device can scan, a computer with its camera. The guest sends its partial first, the host answers with its
own, and each side runs step 5 with both partials. The steps below describe
one side.

1. The device that wants to unlock shows a QR
   with purpose Unlock. The companion scans it, reads who is asking and why
   (`read_offer`), and the handshake runs with pinned identities on both sides.
2. The companion asks its user for approval. The core does not do this: the
   binding documents that `partial_unlock` must only be called after the
   requester is authenticated and the user has approved, because answering
   lets the requester decrypt (`unlock.rs` module comment). Every app first
   checks that the requested challenge equals their own vault's unlock
   challenge, and the user's one approval after the scan covers it
   (APP-PROTOCOL.md "After a scan").
3. Each of the two devices computes a partial on the unlock challenge `R`:
   `point = s_i·R`, with a DLEQ proof that `log_G(s_i·G) = log_R(point)`:
   random `k`, `A1 = k·G`, `A2 = k·R`,
   `c = H("vulti/unlock-dleq/v1"; id, s_i·G, R, point, A1, A2)`,
   `s = k + c·s_i`. The partial carries `id`, `epoch`, `point`, `(A1, A2, s)`.
4. The companion sends its partial and its `k_i` inside the session.
5. The requesting device calls `Vault.unlock(public_shares, partials)`. The
   core takes the first `threshold` partials and checks:
   - there are at least `threshold`;
   - the ids are distinct and non-zero (the same device twice is refused);
   - each partial's epoch equals the public shares' epoch (`StaleShare` in the
     bindings);
   - each DLEQ proof verifies against that id's verification share.
   It then computes `x·R = Σ λ_i · point_i` (Lagrange at zero) and `k` from
   the two `k_i`, opens the wrapped vault secret with both, and checks that
   the keys derived from `m` match the entry and retire public keys in the
   vault blob. A wrong `k_i` fails here.
6. The result is an unlocked session holding `m` and the keys derived from
   it in memory. Releasing it zeroises them (`UnlockedVault::drop`). The app then syncs
   with the linked device (6.5), runs reconcile (6.6), persists the log, and
   rebuilds the quick store (6.7). The link stays open, and each later change
   on either device is synced and reconciled the same way, until one device
   locks (button, idle timeout, or a phone app going to the background).

**Shares one key change apart.** A device may hold a previous share
beside its current one (6.8). The requesting device sends the epoch of
its current share with the request (`unlock_request`, `epoch`; a build
from before this sends none and ignores it). The companion answers with a
partial from its previous share when that epoch is its previous share's,
otherwise from its current share. The requesting device, when the
companion's partial is from another epoch and it holds a previous share,
combines with a partial from its previous share instead, under that
share's public shares. So two devices unlock together when one of them
missed the last key change and the other still keeps its previous share.
If neither share matches, the run fails with the reason
`keys out of step`, and each device shows a message naming the other
("<device> and this device are out of step: …", `docs/APP-UI.md` "Unlock"). The
previous share is used nowhere else: not in a recovery with the emergency key
(6.18) and not to deal in a reshare.

The unlock challenge `R` is the same for every unlock for the life of the
vault, and a partial is not bound to a session or a time. A partial captured
once can be reused until the next reshare, and after it for as long as
the device that captured it keeps its previous share (issue 3).

### 6.5 Adding while locked, and sync

Sources: `vault.rs` `seal_entry`, `sync.rs`. Tests: `tests/sync.rs`.

**Record format.** What is sealed to the entry key with the hybrid seal
(AAD `vulti/entry/v1`) is a JSON object `{body, auth}`: `body` is the entry
as a JSON string and `auth` is either absent or the hex HMAC-SHA-256 of
`body` under the author key (`HKDF(m, "vulti/author-key/v3")`,
`vault3.rs`). A record
whose `auth` is present but does not verify is rejected.

**Add.** To save a login while locked, the app builds an entry with the
current time as `updated_at`, seals it with `VaultPublic::seal_entry` (no
`auth`, so it is a proposal), and calls `VaultLog.add`. The entry id it
chooses is ignored later. The record id is the hex
SHA-256 of the sealed bytes. Adding a record whose id is already retired is
refused. The apps and the dev host (section 8.4) also `upsert` the login into
the device's own quick store in the same step, under one approval, so Get
finds it there at once. On the iPhone a save made in the AutoFill extension
is queued in the shared container and added to the log by the app later.
A file that comes from another app while locked is added the same way,
its blob kept on the device and nothing put in the quick store (6.10).

**When sync runs.** In the apps, over the link that follows an unlock (once
when the link opens, then after every change while it is open), and
automatically whenever an unlocked device and another device of the vault
have the app open on the same network (docs/APP-PROTOCOL.md "Automatic
sync"): two unlocked devices link; a locked one gets a device package for
its quick store (applied at its next Get) and hands over its inbox, and its
log catches up at its next unlock. Two locked devices of the vault carry
each other's inbox (APP-PROTOCOL "Two locked devices"): each keeps a copy
of the other's saves, file blobs included, so a save joins the vault at
whichever device next unlocks or meets an unlocked one. A copy is still a
proposal: only an unlocked session accepts it (6.6). Copies of a save that
already joined are recognised by the hash of the inbox item and dropped
(a "done list" kept beside the main vault); one that slips through is a
record whose id is already retired, which `VaultLog.add` refuses. A locked
device advertises automatic sync on the local network (only a random
instance name, as an unlocked one does), so its presence there is visible
while the app is in the foreground.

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
3. **Proposals.** A proposal that is a deletion marker, an item that is
   not new (6.16), or has an empty password, no file and no item is counted
   in `dropped` and retired. The rest are grouped by
   `(normalize_host(host), username)`; a proposal whose host is not a valid
   host stands alone.
   - No live entry has that site and username: the newest proposal in the
     group becomes a new authenticated entry. A login's id is derived from
     the login it is for: `SHA-256("vulti/accepted-login/v1" || host || 0x00
     || username)`, first 16 bytes, with the group's host and username (an
     Edit's `edit_of`). Two devices that each take in a different locked save
     for one new login (an Add on one, its "add 2FA code" Edit on another,
     before either has seen the other's) so write versions of one entry, not
     two logins. Its `updated_at` and `created_at` are the proposal's own
     (never later than `now`), so those versions agree and the newer save
     wins; over a deleted entry with that id, `updated_at` is `max(now,
     deleted + 1)`. Should a live entry for another login already have that
     id (one renamed since), and for anything that is not a login (a passkey,
     item, file or note Edit), the id is derived from the proposal's record
     id instead (`SHA-256("vulti/accepted/v1" || record id)`, first 16
     bytes), with `updated_at = now`. Either way a locked device cannot pick
     an id that collides with an existing entry. `accepted_save_id(entry,
     sealed)` gives the id ahead of time; the saving device keeps it beside
     the save and sends it with its copies (APP-PROTOCOL.md "Two locked
     devices", `ids`). The proposals in the group are retired. Counted in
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
  Its `updated_at` is `max(now, current + 1)`. The replaced password goes
  into the entry's password history (6.15).
- `AddAsNew` writes it as a separate entry (the id derived from its record
  id, `updated_at = now`).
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

A locked device can add new logins (that is the feature), so it can plant a login for a site the vault has no entry for.
A pending save is shown to the user with a password chosen by whichever
device wrote it; the user's confirmation is the control.

### 6.7 Quick tier

Source: `crates/vulti-core/src/quick.rs`. Tests: `tests/flow.rs`
(`quick_*`, `every_quick_operation_costs_exactly_one_approval`,
`find_matches_a_bare_site_name_across_domains`, `host_normalisation`),
`tests/sync.rs` `quick_store_is_rebuilt_from_the_unlocked_vault`.

**Host normalisation** (`normalize_host`): trim, drop a trailing dot,
lowercase. IP literals (with or without brackets) are kept whole. Otherwise
every label must be non-empty ASCII letters, digits or hyphens, total length
≤ 253, and the result is the registrable domain from the Public Suffix List
(`psl` crate 2.1.265), or the whole host if it has none (`localhost`).
Internationalised names must already be punycode. Ports are not accepted, so
callers pass the hostname only. Every platform must use this function, because
a blind lookup cannot fuzzy-match.

**Slot derivation** (one device-key operation per site name):

1. `H = HashToCurve(input)` with hash-to-curve
   P256_XMD:SHA-256_SSWU_RO_ and DST `vulti/quick/v1/P256_XMD:SHA-256_SSWU_RO_`.
   The input is `"name:"` followed by the site name (the first label of the
   normalised host: `google` for `google.com` and `google.de`); a colon
   cannot appear in a host, so it can never be an IP address's input. An IP
   address has no site name: its input is the address.
2. `z = x-coordinate of (device key · H)`, computed by the platform key.
3. Name slot: `tag = HKDF-SHA256(salt none, z, "vulti/quick/tag/v1")` (32
   bytes, stored as hex); `slot key = HKDF-SHA256(salt none, z,
   "vulti/quick/key/v1")`. An IP address's host slot uses the same labels.
4. Host slot `h` under that name: `tag = HKDF-SHA256(salt none, z,
   "vulti/quick/host-tag/v2:" || h)`, `slot key = HKDF-SHA256(salt none, z,
   "vulti/quick/host-key/v2:" || h)`. So one answer gives the name slot and
   every host slot under it, and a rebuild needs one operation per site name.

The store records this as `"v": 2`. An approval for one host gives `z` for its whole site name, which the name
slot (what Get on the home screen reads) already reveals; the apps still hand
fill only the exact host's logins.

The tag is a keyed function of the domain whose key never leaves hardware, so
holding the store does not let anyone test whether a domain is present.

**Slot contents.** `nonce (24) || XChaCha20-Poly1305(slot key, pad(JSON
list))`. A host slot lists `{username, password}`. A name slot lists
`{host, username, password}`, where `host` is the registrable domain, because
one name can cover several domains. Padding: 4-byte big-endian length, then
zeros to a multiple of 256 bytes. No AAD.

**Operations** and their cost in device-key operations:

- `get(host)`, one: derive the host slot; return the list, or nothing if the
  tag is absent. This is the only lookup browsers and autofill may use.
- `find(query)`, one: for what a person types on the locked home screen. The
  query is trimmed, lowercased and stripped of a trailing dot. If it contains
  a dot or a colon it is a host and this is `get`. Otherwise it is a site
  name: read that name slot and return its logins without their hosts. A page
  on a host called `paypal` must never be handed the logins of `paypal.com`,
  which is why fill does not use this.
- `put(host, list)`, one: replace the host slot; an empty list removes it.
  Does not touch the name slot.
- `upsert(host, credential)`, two (one for an IP address): add to the host
  slot, or replace the password for an existing username; then the same in
  the name slot, matching on host and username.
- `rebuild(entries, decoys)`: after a full unlock, start from an empty store,
  `put` every registrable domain that has live entries with `quick = true`
  and a non-empty password, write one name slot per distinct site name, then
  add `decoys` random slots. One operation per site name (its name slot and
  all its host slots), one per IP address and one per file label that is no
  site's name (`key_operations`). Starting empty is what removes deleted or
  un-marked sites, since a blind store cannot be searched.
  The key's answers are memoised: a map from the site's hashed point
  (`HashToCurve(input)`, which reveals nothing without the key) to `z`. A
  rebuild asks the key only for points not in the map and then keeps only
  the points the new store uses. The map is sealed to the vault
  (`UnlockedVault::seal_local`, a key derived from `e` with the label
  `quick-key-memo`, XChaCha20-Poly1305) together with the device public key,
  and saved next to the quick store as `quick-memo.bin`. The next unlock opens
  it, so its rebuild needs a key operation only for sites added since; a file
  from another vault or another device key is ignored. Only an unlocked
  session can open it, and it holds no more than the quick store already
  gives the holder of `e`. The first rebuild after a large import still costs
  about one operation per site; the apps show a spinner while it runs.
- `add_decoys(n)`: random 32-byte tags with random 296-byte blobs, the size of
  a one-bucket real slot.

**Approvals in the apps.** Get, Fill and a locked Add each ask for one
approval. On Apple the key operations of one action run under one
authenticated `LAContext`, which is invalidated when the action ends; the
rebuilds of an unlocked session reuse the context of the unlock approval. On
Android the key is usable for 15 s after an authentication, and the app
allows one key operation per Get, two per locked Add, and rebuilds only
inside that window (`android/README.md`). Section 10.1 says what this does
and does not guarantee.

**Unsynced changes.** A locked save waits in the inbox, sealed to the vault
key, so a locked device cannot read back what it has queued, and the quick
store keeps no readable list of sites. To show the person what has not
joined the vault yet, the device keeps a small note beside each queued
save: `{site, username, kind, at}` (`UnsyncedNote`, `kind` is `add`, `edit`,
`passkey` or `file`, for which `site` is the file's label and `username`
its file name; never a password or a file's contents), sealed to its own quick key with
`share::seal_to_device`. Writing a note needs the public half only, so the
AutoFill and share extensions write it too with no extra approval; opening
one is a device-key operation, so the list is shown only after a user check
(one approval, at most 50 notes). The plaintext carries the tag
`vulti/unsynced` and a version, so a note is never taken for a share
package and a share package never opens as a note, and it is padded to a
multiple of 256 bytes, so a note's length does not give away the length of
the site's name. What a copy of the storage shows is unchanged: how many
saves are waiting and when each was made, which the inbox already showed.
The count on the locked home is the number of inbox items marked for the
main vault (and, on a member, for the shared vault): it needs no key and
says nothing about any other vault on the device. Notes are removed with
their items and never leave the device.

**Rate limit in the apps.** The device key has no limit of its own, so the
apps count lookups (`GetThrottle`): 5 that find nothing, then one per 10
minutes; 30 that find something, then one per 2 minutes; refused before the
user check. Time is the boot clock including sleep, so the date does not
matter and a restart starts the wait again. Nothing resets the counts, an
unlock included, so the limit cannot tell a right vault name from a wrong
one. This binds the app, its AutoFill extension and the browser path. It
does not bind code that runs as the app on the device.

**Decoys in the apps.** Apple adds `16 - sites mod 16` decoys; Android pads
`sites + 4` up to a multiple of 16. Both count registrable domains only, not
name slots (issue 17).

The quick store is bound to one device's key and is never synced. Remaining
leakage per the module comment: the number of slots. See also issues 9 and
17.

### 6.8 Reshare (replacing a lost device)

Sources: `sharing.rs` `reshare_deal`, `reshare_finalize`;
`vulti-ffi/src/lib.rs` `ReshareSession`, `reshare_finalize`. Tests:
`tests/flow.rs` `reshare_*`, both smoke tests.

The apps run it as Add device (`docs/APP-PROTOCOL.md` "Adding a device"):
the two devices that still have the vault are the participants (either
one hosts), and the new device takes the lost device's id, whichever it is.
With the emergency key, one device and the key are the participants (6.18).
Each device overwrites its old share when it saves the new one, except
where it keeps it for a time as its previous share (below). The new set
is always ids 1, 2 and 3.

Example: device 3 is lost; devices 1 and 2 are the participants; the
replacement device takes id 3.

1. The survivor joins the host in an `unlock` session, and the replacement
   in a `reshare` session (unpinned, like setup). The host sends both the
   roster with the lost device's identity key replaced by the
   replacement's.
2. Each participant `p` creates `ReshareSession(current_share, [1, 2])`. It
   deals a new degree-1 polynomial whose constant term is `λ_p · s_p`, its old
   share weighted by the Lagrange coefficient over the participant set. No
   proof of knowledge is attached. Beside it, it deals `λ_p · k_p` to the
   new set the same way, with no commitments; each new `k_j` is the sum of
   the parts it receives (PQ-HYBRID 5.4).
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
   QR"; the offer format has no field for it (issue 5). The replacement
   checks that the vault key it computes equals the host's (`ready`); the
   roster fingerprint would cover `P`, but no app shows it (issue 19).

After the reshare:

- `P`, `k`, `m`, the wrapped vault secret and every record are unchanged.
  Nothing is re-encrypted.
- A partial from the lost device's old share fails against new shares: by
  epoch, and if it lies about its epoch, by its DLEQ proof (tested).
- Old shares still combine with each other under the old public shares. The
  core does not delete the survivors' old shares; the apps overwrite them
  in the vault's slot and the decoy slot when they save the new ones, or
  when the previous share is dropped (below; issue 7).
- The lost device keeps its quick store and its device key. Those cannot be
  revoked remotely (section 10.3).

**The previous share.** A device that saves a new share cannot know that
the others saved theirs: a message may be lost after the commit. A device
that overwrote its old share would then be unable to unlock with one that
did not save. So a device may keep the share it had before the key
change, with the ids of the devices not yet known to hold their new share
(`pending`), in the vault's slot and the decoy slot (6.9; the format is in
`docs/APP-PROTOCOL.md` "Vaults on a device"). Only one previous share is
kept; the next key change replaces it.

- **Add device.** The host keeps its previous share, pending the
  survivor; the survivor's `saved` drops it. The survivor and the new
  device keep none.
- **Export** (6.18). The host saves at the commit and keeps its previous
  share, pending the guests; each `saved` removes one. A guest keeps its
  previous share, pending every other device. The host's `done` goes
  only to the guests that said `saved`, and drops it unless it says that
  a device did not confirm (`"all": false`); then, and if `done` never
  comes, it stays.
- **The waits end.** Past the commit a host waits 15 s for the `saved`
  it is owed, and a device that said `saved` 30 s for `done`, on every
  platform; Cancel ends neither. A device that is silent that long is
  treated as one whose connection closed: not confirmed (the host), "No
  answer" (the guest). Nothing saved is undone by either.
- **None** in Add device with the emergency key (6.18) and when a
  one-device vault makes a new code and key (6.27).
- **An unlock clears it too.** An unlock with a pending device in which
  both partials are from current shares removes that device from
  `pending`. An unlock that used the previous share (6.4) removes
  nothing. When `pending` is empty the previous share is dropped.

What it costs: while a device keeps its previous share, the reshare has
not revoked anything against that device. The lost device's share, or
the emergency key the reshare replaced, still combines with the previous
share; for a picture key, the previous share still carries the old sealed
share (6.18). This ends when the previous share is dropped, as above. If a
pending device never comes back, it does not end until the next key
change replaces the previous share.

**No older share over a newer one.** An unlocked device writes its copy
of the slot again with every change. When the slot already holds a share
of the same vault at a later epoch (the copy is from before a key
change), the save keeps the slot's share, roster and previous share,
with what the key change wrote beside them (the "key not checked" flags,
6.21, and the devices' names and addresses), and writes only the rest.
So such a copy cannot drop a "key not checked" flag the key change set.
Epochs only count up, so the older share is never wanted back. Every
platform keeps the same set.

**Rejoin.** A device that missed a key change is brought back with Add
device, as the new device; nothing is deleted on it. A device that holds
anything under the code's name (its vault, or its decoy, whose slot has
a copy of the roster) accepts as host only a device in its stored
roster, and refuses any other code before it connects ("Already set
up"); one that missed a roster change must therefore be hosted by a
device it still knows. It then runs the same reshare, and once its new
share is made, before it says `ready`, goes on only if the name found
its real vault, the new share has that vault's public key and a greater
epoch than the share it holds, and the host's roster keeps this device
and the host at the ids they had; never from a one-device vault, and
never from a host adding with the emergency key. Every
other case ends at that one step with the same "Already set up" and
nothing saved, so the decoy and a different vault of that name cannot be
told apart. A device that goes on keeps its slot (records, log) and
replaces only the share and the roster. Its identity key is unchanged,
so it returns under the id it had.

### 6.9 Several vaults on one device, none listed

Source: `crates/vulti-core/src/vaults.rs`. Tests: `tests/vaults.rs`, and
the "second vault" sections of the Apple harness and the Android engine
test. App rules: `docs/APP-PROTOCOL.md`, "Vaults on a device".

Requirement: a device can hold more than one vault, and a copy of its
storage must not show how many vaults there are or what they are called.

**Slot derivation** (one device-key operation, so one approval), for a typed
vault name:

1. `n = normalize_vault_name(name)`: trim, lowercase, runs of whitespace to
   one space; 1 to 64 characters; no control characters.
2. `H = HashToCurve(n)` with P256_XMD:SHA-256_SSWU_RO_ and DST
   `vulti/vault-slot/v1/P256_XMD:SHA-256_SSWU_RO_` (not the quick tier's DST,
   so a vault name and a host never share a point).
3. `z = x-coordinate of (device key · H)`;
   `tag = HKDF-SHA256(z, "vulti/vault-slot/tag/v1")`,
   `key = HKDF-SHA256(z, "vulti/vault-slot/key/v1")`.

**Slot contents.** `nonce (24) || XChaCha20-Poly1305(key, pad(state), AAD =
tag as hex)`. Padding: 4-byte big-endian length, then zeros to a multiple of
4096 bytes. The state is everything the device keeps for that vault: key
share, a previous key share while one is kept (6.8), roster, public vault
material, vault log, peer device names. The key
share is therefore at rest only under a key that needs the device key and an
approval.

**Decoys.** `decoy()` is a random tag and a random blob of 1 to 32 buckets.
The apps write 5 to 11 of them when the slot directory is created and one
whenever a vault is deleted.

**Finding a vault.** The device has no index. Unlock asks for the name,
derives the tag, and looks for it; a name with no vault and a mistyped name
give the same answer. The name travels to the scanning device inside the QR
(`qr_with_vault`), so only the device showing the code needs it typed.

**Main vault.** The locked features (Get, Add, Fill, Save) cannot ask for a
name, so one vault per device may be marked as its main vault: its public
material, the quick store and an inbox of locked saves are kept outside the
slots. Locked saves do not go into a vault log directly; they wait in the
inbox until that vault is next unlocked on that device (or an unlocked
device takes them over automatic sync, 6.5).

What a copy of the storage shows: that the app is installed; whether a main
vault exists (but not its name); an upper bound on the number of vaults (the
number of slot files); the size of each slot in 4 KiB steps. With two copies
from different times: which slots changed, which marks them as real. It does
not show names, and no name can be tested without the device key and an
approval.

**File times.** Fillers are written once and a vault's slot on every change,
so file times and file ids alone would single out the real vault's slot and
its decoy vault's in one copy, and say when each was last used. The apps
therefore level them (`VaultStore.level`, `FileStore.level`): after any
change to a slot, after a quick-store rebuild, and at every unlock (real or
decoy), every slot file is written again in a random order and all get one
creation and modification time, the quick store and the activity box (6.19) with them. One copy then
shows only when the device last unlocked or saved anything. The main-vault
file, the inbox and the blobs keep their own times. Someone who can pass the device's approval can test names one at a
time (issue 20).

### 6.10 Files

Sources: `crates/vulti-core/src/blob.rs`, `vault.rs` (`Entry.file`),
`sync.rs` (`Reconciled.blobs`, `gone_blobs`); `docs/APP-PROTOCOL.md`
"Files". Tests: `tests/sync.rs` (`a_file_is_sealed_into_a_blob_that_only_its_entry_opens`,
`file_entries_sync_and_a_delete_names_the_blob_to_drop`,
`a_file_saved_while_locked_becomes_a_new_entry`), both smoke tests.

A file is two things: a **blob** and a **file entry**.

**Blob.** `seal_file(bytes)` picks a random 32-byte key and a random 24-byte
nonce and returns `nonce || XChaCha20-Poly1305(key, nonce, bytes, AAD
"vulti/file/v1")`, the blob id (hex SHA-256 of that), and the key. The file
is encrypted in one piece, in memory. The limit is 16 MiB (`MAX_FILE`);
larger input is refused (`FileTooLarge`). Nothing is padded: a blob is the
file's length plus 40 bytes.

**File entry.** An ordinary entry with `file` set to a `FileRef`: label,
file name, media type, size, blob id and key (hex). The label is what the
user calls the file and is the only part an edit changes, with the notes.
Host, username and password are empty and `quick` is false. The entry is
sealed, authenticated, synced and reconciled exactly like a login, so on
the owner's devices the key to a file is readable only by an unlocked
session. The one way a file's key leaves the vault is by the owner sharing
that file (6.11): the share package then carries the key to the member. A
record without the field reads as a login.

**Opening.** `open_file(file, blob)` first checks that the blob's hash is
the entry's blob id, then decrypts, then checks the length against
`file.size`. A blob that was swapped, changed or cut short fails.

**Where blobs live.** Not in the vault log: the log is read and decrypted
whole on every reconcile, and protocol frames are limited to 1 MiB. Each
device keeps blobs as files named by blob id in one directory shared by all
its vaults (`docs/APP-PROTOCOL.md`). A blob does not say which vault it
belongs to, which keeps section 6.9's property that nothing lists a
device's vaults. What it does show is in issue 21.

**Reconcile.** `Reconciled` gains two lists. `blobs`: the blob ids of live
file entries, which is what the device should hold. `gone_blobs`: the blob
ids of deleted file entries that no live entry still uses, which the device
removes. For that to work a delete must keep `file` on the deletion marker;
the marker stays in the log for ever (10.4), so every device learns of the
deletion whenever it next reconciles. A blob id that both a live and a
deleted entry name is never reported as gone.

**Sync.** The entry travels with the log. The blob travels over the link
after an unlock: a device asks for the blob ids it is missing
(`blob_want`), and the other sends each in pieces of at most 256 KiB
(`blob`) or says it does not have it (`blob_none`). The receiver keeps a
blob only if it asked for that id and the hash of what arrived equals the
id, so a linked device cannot plant or substitute a blob; it can only
withhold one. A device can therefore hold a file's entry without its blob.
The entry is then shown as not on this device yet, until the device links
with one that has it. If the only device holding a blob is lost before it
links with another, the file is lost (issue 23).

**A shared file** (6.11). A member is given the blob too, by an unlocked
device of the owner only, and only a blob that `shared_blobs` names: over
the `share` session and automatic sync with the same three messages, and
through the shared folder to another account on the same computer. The
member keeps it apart from any blobs of its own vault and drops it when
the file is no longer in the package it holds, or when it leaves.

**Locked devices.** In the core a file sealed with `VaultPublic::seal_entry`
is a proposal. It has no site, so it never matches an existing entry, and
the next reconcile accepts it as a new entry with a derived id, like a
login for a new site. A locked device still cannot write an entry with
neither a password nor a file. The apps use this for a file that comes
from another app while locked, when the device has a main vault
(`docs/APP-UI.md` "Files from other apps"): after one user check for the
batch (the locked Add's), `seal_file` (which needs no vault key) writes
the blob into the device's blob store, and the file entry (label: from the
locked file form, else the name without its extension; folder: the
dropped folder's path, else the top) goes into the main vault's inbox
exactly as a locked Add's login does, with an unsynced note of kind `file`
(6.7) and no quick-store change. Apple: `QuickTier.fileDropCheck` and
`lockedAddFile`; Android and the desktop: the engine's
`QuickTier.saveLockedFile`, after the app's user check. The
entry travels like any inbox item: imported at this device's next unlock,
or handed to an unlocked device by automatic sync (6.5). The blob stays on
this device, and nothing removes it before the entry is reconciled: a
device removes blobs only for `gone_blobs` (deleted file entries), when a
vault is deleted (the blobs of its last reconciled entries) and when
everything is deleted from the decoy vault; nothing collects blobs that no
entry names. Another device shows the file as not on this device yet until
it links with this one after an unlock. If the main vault is deleted
before the item is imported, its blob is left behind unnamed. Without a
main vault the file waits in memory for an unlock, as before. The quick
tier never holds files: `QuickStore::rebuild` skips entries without a
password. Tested: `tests/share.rs` (a `file` note round trip, and notes
as earlier versions sealed them), the Apple harness (`--locked-drop`),
the Android engine test (`drop`) and the desktop's `DroppedFilesTest` and
`DesktopLoopbackTest.filesDroppedWhileLocked`. The Android share sheet's
locked save and every screen are unverified on a device.

**In the apps.** Files are in the unlocked list with logins
(`docs/APP-UI.md` "Files"). Apple: `apple/Shared/Core/BlobStore.swift`,
`Link.swift`, `Shared/UI/FileViews.swift`; a preview is a decrypted copy in
the app's temporary directory, removed when the preview closes, on lock and
at app start. Android: `engine/Link.kt`, `engine/VaultSession.kt`,
`app/Preview.kt`; a preview is decoded in memory and nothing decrypted is
written to storage. On Android the app does not lock when it goes to the
background because the system file picker or "save as" dialog is in front;
otherwise picking a file would lock the vault. The idle auto-lock still
runs. Export writes a decrypted copy wherever the user chooses, on both.

**Tested.** The Apple harness and the Android engine test each drive their
own engine over a loopback link: transfer of a blob in several pieces with
other messages between them, a file added while not linked, delete, delete
vault, and dropping a blob that was not asked for, does not match its id or
has a gap. The two engines have not been run against each other, and no
screen (picker, preview, export) has been run on a device. **[unverified]**

**Deleting.** Deleting removes the entry everywhere and, at each device's
next reconcile, its blob. It is not secure erasure: see issue 22.

**Photos.** A photo from the camera, the photo library or (Mac) Continuity
Camera is an ordinary file entry; nothing in the core is special to it.
The apps re-encode every photo before `seal_file`: decoded, turned upright
(the orientation is applied to the pixels), scaled to at most 4096 pixels
on its longest side (a 12 MP photo keeps its size; larger ones shrink, and
smaller again until it fits in 16 MiB), written as a JPEG at quality 0.85,
and then every metadata segment is removed: APP1 to APP15 (EXIF with GPS,
XMP, IPTC, maker notes, MPF) and comments, keeping only APP0 (JFIF) and an
ICC colour profile. So no location, capture time, camera, lens or comment
is ever sealed, and the vault always holds a JPEG that every platform can
show. Apple: ImageIO, then `Photos.strip` (`apple/Shared/Core/Photos.swift`);
Android: `BitmapFactory`, `Bitmap.compress` and `ExifInterface` for the
orientation (`app/PhotoPrep.kt`), then `PhotoClean.strip`
(`engine/PhotoClean.kt`), the same rule. The photo arrives and is
processed in memory only: Vulti never writes it to a file, the photo
library, the gallery or a shared cache, and the in-app camera (Android:
CameraX `OnImageCapturedCallback`; iPhone: the system camera sheet) saves
nothing to the library. Several photos picked at once each become their
own file entry, so each has its own label, blob and delete. Tested: the
Apple harness makes a JPEG and a HEIC carrying GPS, EXIF, TIFF, IPTC and an
orientation and checks `Photos.clean` leaves none of it (by ImageIO's
reading and in the bytes), turns, scales and syncs it; the Android engine
test feeds a JPEG with GPS EXIF, XMP, IPTC, MPF and a comment to
`PhotoClean.strip` and checks the image data is kept byte for byte. The
Android decode and re-encode, and the pickers and cameras, have not been
run on a device. **[unverified]**

### 6.11 Sharing with other people

Sources: `crates/vulti-core/src/share.rs`, `seal.rs` (`open_with_x`),
`sync.rs` (`accepted_entry_id`), `pairing.rs` (`Purpose::Share`);
`crates/vulti-ffi/src/lib.rs` (`SharedState`, `SharedMember`,
`SharePackage`, `shared_entry`, `share_kinds`, `shareable_kinds`,
`shared_logins`, `shared_blobs`, `shared_digest`, `seal_share_package`,
`open_share_package`), `crates/vulti-core/src/quick.rs` (`shared_item`,
`from_share`); `docs/APP-PROTOCOL.md` "Sharing". Tests: `tests/share.rs`,
`tests/quick_items.rs`, `crates/vulti-ffi/src/shared_tests.rs`, both smoke
tests.

**Who is who.** The **owner** is the person whose devices hold the vault. A
**member** is someone the owner shares with: another person's phone, or
another account on the owner's Mac. A member device has its own hardware
device key (the quick-tier kind) and nothing else of the vault's.

**What can be shared.** Anything in the vault: logins, secure notes,
cards, IDs, Wi-Fi networks, SSH keys and files (`share_kinds`). Each is
chosen entry by entry, or its whole kind is switched on, which covers the
entries of that kind added later too. That choice is the default, which
every member gets; a member can instead have its own choice, made the same
way for it alone (`member_share`, `share_own_choice`, `set_member_share`).
Its package, its files and whether it is up to date all follow what it
gets. A member's own saves are shared with it: in its own choice if it has
one, else in the default (`share_member_saves`). Never shared (`shareable_kinds` leaves them out): a deleted
or retired entry, a login without a password (a passkey or a one-time code
alone), an item of a kind this version does not know, and a photo kept
with a card or an ID.

**What the owner keeps.** One record in the vault log, stored and synced
like the decoy record and never shown as an entry: whether every login is
shared (`all`), which other kinds are shared whole (`kinds`), the ids of
the entries marked as shared, and the members (name, kind, device key
public half; for a phone its identity key; for a Mac account its user id).
Each member may carry its own choice (`own`: on or off, whether every
login, the kinds, the ids). Each part carries the time it last changed, a
kind like a marked entry, a member's own choice part by part too, so
two devices' changes merge: the later one wins, a tie goes to not shared.
Only an unlocked session can write it, so only two of the owner's devices
together can change what is shared or with whom. A device from before
kinds does not know them: it drops them from a record it rewrites, so the
kind switches hold only once every device of the owner has this version.

**What a member gets.** A package: the vault's public material, the
identity keys of the owner's devices, the owner's name, a sequence number,
and what is shared (`shared_logins`), each entry cut down to what a locked
Get on the owner's own device shows of it, never more:

- a login: site, username, password and notes; no one-time code, no login
  page, no password history;
- a secure note: title and text;
- a card: its name, cardholder, number and expiry. Never the CVV or the
  PIN, and no piece of the CVV (6.24);
- an ID, a Wi-Fi network, an SSH key: the fields of 6.25, so an SSH key is
  its public key only, never the private key or its passphrase;
- a file: its label, name, type, size, blob id and **key**. The file's
  blob follows separately (6.10). This is the one place a file's key
  leaves the vault, and only for a file the owner chose to share.

An item goes without its notes (a note's text is its notes), its folder
and its photos. Notes give way to size: when the package would pass its
cap (384 KiB before sealing), logins go without their notes, then the
shared secure notes stay behind; items and files are small and always go.
The shared digest (`shared_digest`) covers exactly this; for a vault that
shares only logins and notes it is what it was before the other kinds
could be shared, so its members stay up to date across the update. It
counts a login's notes only when it has some. A login with only a code is left out: a code needs two of
the owner's devices (6.23). A login that has a code carries only that
fact (`owner_code`), so the member can say a code is needed; inside the
core it rides as a marker code with no secret, which can never make a code. The member can ask the owner for the current code (6.30).
It is sealed to the member's device key with the P-256 ECIES of 6.1 (AAD
`vulti/share/v1`); the device key has no post-quantum half (PQ-HYBRID
4.1). A hardware
key-agreement key returns only the x-coordinate of the shared point, so
opening tries both points with that x; the wrong one fails authentication.
Opening is one device-key operation, so one approval.

**What a member can do.** It rebuilds its own quick store from the package
under its own device key, so it can Get one site or one name at a time and
Fill, like any locked device with a main vault. Its store holds the shared
cards, IDs, Wi-Fi networks, SSH keys and notes as an owner's does (a card
with no CVV piece), and a shared file under its label with its whole
reference, so the member opens the blob it was given with one approval and
no unlock (`FoundLogin.file_ref`). Only entries opened from a share package
are kept that way: a vault's own quick store, and a device package, still
hold a file's label and name and never its key. It can Add: it seals a
login to the vault's entry key like any locked device. It has no key share,
so it cannot unlock, list, read anything that is not shared, or sign a
retirement. It cannot edit or delete: its saves are proposals (6.6), so a
new login becomes an entry and a change to an existing one waits for the
owner. A shared note's Edit names the note by its id and waits for the
owner the same way; the owner takes it in only while that note is still
shared, by itself or with all notes. Cards, IDs, Wi-Fi networks, SSH keys
and files are **view only** for a member: it has no Edit for them and the
owner takes in no change to one.

**A member's saves.** The owner's device adds the proposal to the log and,
unless everything is shared, adds the id the entry will have
(`UnlockedVault.accepted_id_of`, which opens the save: `accepted_save_id`,
the same derivation reconcile uses) to the shared ids, so the login is
shared from the moment it exists.

**Reaching a phone.** A session with the new purpose `share`: the owner's
unlocked device shows a QR (it carries no vault name), the phone scans. A
new phone is added only after the owner answers "Share with <name>?". A
phone that is already a member is recognised by its pinned identity key and
device key, hands over its saves and gets a fresh package with no question.
A member pins the identity keys of the owner's devices from the package and
sends its saves to no other host. A code from an owner device it does not
know (added or replaced since its last package) is taken as a new guest's
would be: the package's roster must name that device, the member's saves
wait for one it knows, and that device can neither remove the member nor
move it to another vault. Updates reach it when it scans again, and by
automatic sync whenever it and an unlocked device of the owner have the app
open, on the same network or over tailcat (APP-PROTOCOL.md "Automatic
sync").

**Reaching another account on the same computer.** Through a folder every
account can write: `/Users/Shared/Vulti` on the Mac, `C:\Users\Public\Vulti`
on Windows, `/var/lib/vulti/shared` on Linux (8.6). Each account without a vault publishes a card with
its device key. The owner's Mac writes each member account's package there
and takes that account's saves from an inbox there. Nothing in the folder
is trusted for what it says: a file counts only if the operating system
says it is owned by the account it must come from, is a regular file, and
is small. A member account pins the owner by that file ownership when it
first accepts.

**Removing a member** stops packages and, on its next contact, makes the
member's device drop what it holds, the shared files' blobs with it. It
cannot take back what the member already saw (issue 25): a password, a
card number, or a file whose blob and key it already received. Stopping
the sharing of one entry works the same way: the next package leaves it
out and the member's device then drops it.

**The decoy vault** has the same controls and its own record, so the two
still look alike.

**In the apps.** See section 11 for what is tested.

### 6.12 The decoy vault

Sources: `vault.rs` (`create_decoy`, `open_decoy`), `vaults.rs`
(`derive_decoy`), `vulti-ffi` (`mirror`, `DecoyState`, `decoy_entry`). App
rules: `docs/APP-PROTOCOL.md`, "The decoy vault". Tests: `tests/sync.rs`
`the_decoy_vault_opens_for_two_devices_and_for_its_real_vault_only`,
`tests/vaults.rs`, the decoy sections of the Apple harness and the Android
engine test.

A device holds one real vault and its decoy vault. The typed name opens the
real vault; every other name opens the decoy, through the same unlock.

- **Key.** The decoy's vault secret is `m' = HKDF(m, "vulti/decoy/v3")`,
  and its keys are derived from `m'` as any vault's are (PQ-HYBRID 5.2).
  `m'` is wrapped under the same threshold key `P` and `k` with its own
  ephemeral, so it has its own unlock challenge. Two devices unlock it like
  any vault. An unlocked real vault derives `m'` directly; `m'` does not
  give `m`. A partial unlock
  for the decoy's challenge does not open the real vault.
- **Storage.** The decoy's slot is derived from a fixed input that no vault
  name normalises to, so it needs the device key and an approval but no
  name. It holds the same key share as the real slot, and the same
  previous share while one is kept (6.8).
- **Contents.** The real vault's log carries one record (id `vulti-decoy`)
  with the decoy's public material and the ids chosen for it; `reconcile`
  returns it as `VaultContents.decoy`, never as an entry. Each device copies
  the chosen entries into its decoy vault whenever the real vault is
  unlocked there. Files are not copied; items (6.16) are.
- **Retired logins as decoy.** The record also carries `retired`
  (Settings, "Use retired logins as decoy"; on unless the record says
  `false`, so a new vault and a record from before the setting start on).
  With it on, the decoy shows every retired login (6.28) besides the chosen entries
  (`DecoyState.shown`), each copied with `retired_at` 0, so in the decoy it
  is a login in use: its list, Get held and its activity marks have it.
  Turning it off takes out those that were not chosen. A login retired
  later goes into the decoy at the next real unlock; a restored one leaves
  it unless it was chosen. A retired login is out of use by definition, so
  what the decoy gives away is a password the owner no longer uses.

What this changes for someone holding a device and able to pass its
approval: they can always open a vault (the decoy) with a second device, and
cannot tell from the screens whether a name was right. They can tell that the
app has a decoy feature, and issue 32 lists what still differs between the
two. Holding Get searches only what the decoy shows (its own quick
store, `docs/APP-PROTOCOL.md` "The decoy vault"), so a Get someone watches
need not disagree with the decoy they then see unlocked. The key
share is also readable from the decoy slot without the name; one share
alone still unlocks nothing.

### 6.13 Passkeys

Source: `crates/vulti-core/src/passkey.rs`. Tests: its unit tests (checked
like a relying party, with an independent CBOR decoder and P-256 verify),
`tests/passkeys.rs`, and the Swift smoke test.

A passkey is a P-256 key pair for one relying party id, kept in the
`passkey` field of an entry (usually its own entry: `host = rp_id`,
`username` = the passkey's user name, empty password). It is sealed, synced
and merged like any entry field.

- **Create**: `Passkey::create` checks the rpId (a domain name, not an IP
  address, lowercased), takes the site's user handle (1 to 64 bytes) and
  picks a random 16-byte credential id. `register` answers with "none"
  attestation: CBOR `{"fmt":"none","attStmt":{},"authData":..}`, authData
  carrying Vulti's AAGUID and the COSE ES256 public key.
- **Sign in**: `assert` signs `authData || clientDataHash` (ES256, DER).
  Flags are UP, UV, BE and BS (every use is behind the platform's user
  check; the key syncs); the counter is always 0. The platform verifies
  origin against rpId and passes only the hash; for apps that are not handed
  a hash, `client_data_json` builds the JSON from a verified origin.
- **Quick tier**: a passkey is copied into the slot of its rpId's
  registrable domain. `QuickStore::passkeys(rp_id, allow)` is one approval
  and returns only passkeys for exactly that rpId (a parent domain or
  sibling sharing the slot gets none), filtered by the site's allow list if
  it sent one. A passkey is matched by credential id, never merged into a
  login with the same username, and is not put in name slots (it is not
  something to read on the home screen).
- **Locked creation** is a locked Add: the new passkey goes into this
  device's quick store and is sealed as a proposal. At reconcile a passkey
  proposal always becomes a new entry (like a file); one that also carries a
  password or `edit_of` is dropped, so a locked device cannot use a passkey
  to change an existing login. Nor is a passkey's entry the target of a
  locked password save: a new password for the same site and username is a
  new login, not a pending change to the passkey.
- **Visibility**: unlike passwords, passkeys are listed with the system
  (`identities`: rpId, credential id, user handle and user name of every
  live quick passkey; never the key) so the platform offers Vulti when a
  site asks for one. This is a deliberate exception to the blind quick tier,
  chosen for registration and sign-in UX: the operating system learns which
  sites have a Vulti passkey. Codes are listed too (Apple, iOS 18 / macOS
  15): the site and user name of every live quick login with a code (whole
  or a piece), never the code or its secret, since a one-time-code field
  offers only what is listed; the system learns which sites have a code in
  Vulti. Passwords stay unlisted.

**iPhone and Mac** (`apple/AutoFill`, `apple/MacAutoFill`,
`Shared/Core/PasskeyList.swift`, `QuickTier.createPasskey` / `passkeys`):
`ProvidesPasskeys`. Registration shows "Save a passkey" (site, account),
then one user check: the passkey goes into the quick store and the inbox,
the system gets the answer and the new identity is listed at once. A site's
excluded credentials are checked under the same check (refused with
"matched excluded credential"). Sign-in, from a listed passkey or from the
passkey list, is one check and one lookup; a sign-in that also takes
passwords offers "Use a password instead". Never without interaction. After
every rebuild from the unlocked main vault the system list is replaced
with that vault's quick passkeys, and cleared when the device has no main
vault. Password fill and Get never see a passkey (`find` and the FFI's
`get` return logins only). In the vault a passkey entry shows its site and
account, has no Edit (both are the site's) and is not shareable.

**Android** (Android 14+; `app/Passkeys.kt`, `engine/WebAuthn.kt`,
`QuickTier.createPasskey` / `passkeys`): a Credential Manager provider,
passkeys only (passwords stay with autofill, unlisted), with no Play
services. Browsers only: the caller's origin comes from
`CallingAppInfo.getOrigin` against `res/raw/privileged_browsers.json`
(Vanadium, Chrome, Chrome Beta, Firefox and Brave, fingerprints from
Google's privileged-apps list), and the rpId must be that https origin's
host or a parent of it within the same site. An app calling for its own
passkeys is refused, as with Fill. The system's sign-in sheet is answered
before any approval from `passkeys.json` beside the quick store (the
identities, never a key), written at every rebuild, added to at a locked
save and removed with the main vault. Picking one opens `PasskeyActivity`:
one biometric check, one quick-store operation, the assertion. Saving is
one check: the excluded ids are checked, then the passkey goes into the
quick store and the inbox, or straight into the main vault when it is the
one unlocked here. The browser's `clientDataHash` is signed when it sends
one; otherwise `clientDataJSON` is built for the verified origin. The vault
list marks a passkey's entry "Passkey"; its detail has no Edit and no
Shared switch.

**Shown with its login** (`passkey::folds`, the FFI's `passkey_folds`;
the engine's `PasskeyFolds`, Apple's `AppModel.folded`). The vault keeps a
passkey as its own entry, and nothing above changes. The apps show it with
the login it belongs to, as one entry: the passkey's entry (live, no
password, no code) goes with a live login that has a password, no passkey
of its own, the same username (letter case aside) and the same site as the
rpId (its registrable domain); of several, the login on the rpId itself,
then the oldest, then the lowest id. The passkey's entry is then left out
of the lists and the site pages; the login's row has the passkey mark and
its detail says "Passkey stored" with the rpId and **Remove passkey**
(asks first; deletes the passkey's entry, the password stays). The fold is
worked out from the entries at every change and stored nowhere, so it
needs no migration and cannot lose a passkey to a concurrent edit of the
login. A passkey with no such login (none yet, another username, the login
retired or deleted) is its own entry as before; deleting the login says
"Its passkey stays in the vault as its own entry". Tests:
`tests/passkeys.rs` `a_passkey_is_shown_with_its_login`, the desktop's
`LongListTest.aPasskeyIsShownWithItsLogin`. The app screens are not run on
a device. **[unverified]**

The browser extension does not handle passkeys, passkeys are not shared
(share packages leave them out), and Credential Exchange import skips
them. Not tried against a real site on a device. **[unverified]**

### 6.14 Password health and the breach check

Sources: `crates/vulti-core/src/health.rs`; `crates/vulti-ffi/src/health.rs`
(`password_health`, `breach_prefixes`, `change_password_url`); the apps'
`HealthModel.swift` / `BreachCheck.swift` and `engine/Health.kt`. Tests:
`health::tests`, the Apple harness (`HealthTest.swift`), the Android engine
test (`healthTest`).

**What it is.** A report over the unlocked entries, computed each time the
contents change and never stored or synced: which logins are **reused**
(same password on another login), **weak**, **old** (the entry unchanged
for over a year) or **breached**, and which have **no one-time code**. Only
live logins with a password count (not files, notes or a code saved alone).
It runs only on an unlocked device, in the app; the quick tier, Get, Fill,
Save and the AutoFill extensions never compute or see it. The decoy vault
computes it the same way on what it holds.

**Weak.** Guessing it, if a site's password list leaks, takes under a year
where the site stored it properly (10^5 guesses a second, the generator's
own measure, `genpass.rs` and docs/APP-UI.md "Generate password"). A password in the generator's shape is
measured exactly as the generator measures it (default: about 11 years, so
not weak; three bare words: about 12 hours, weak). Any other password is
measured by the cheapest way to build it from what attackers try first:
BIP-39 and common-password words (capitalised or with digits for letters),
years, runs, sequences and keyboard rows, then single characters. A year is
longer than a leak usually goes unnoticed, so a password that holds out
that long is still unguessed when the site asks for a change.

**Old.** The password unchanged for 365 days: since the newest entry of its history (6.15) if it has one, else `updated_at` (so before its first change any edit counts as a
change). Regular rotation is no longer advised (NIST SP 800-63B), so this is
a nudge; a year is long enough that a leak from back then may have surfaced.
An import gives its logins the import's time.

**The breach check** (Have I Been Pwned's k-anonymity range API). Off by
default; a switch in Settings, per device. When on, for each distinct
password the device sends `GET https://api.pwnedpasswords.com/range/<P>`
where `P` is the first 5 hex characters (20 bits) of the password's SHA-1,
with the header `Add-Padding: true`. The reply lists every known suffix
under that prefix (several hundred, padded with fake zero-count lines to a
similar size); the core compares the remaining 35 characters locally. So:

- Neither the password nor its full hash leaves the device. A prefix is
  shared by about a million possible SHA-1 values and, in the list, by
  several hundred leaked passwords, so it does not say which one.
- What the service (and the CDN in front of it) does learn: that this IP
  address uses Vulti's check, when (every unlock while the switch is on),
  and the set of prefixes, one per distinct password, so roughly how many
  distinct passwords the vault holds. Padding hides from someone watching
  the connection which replies contained a match; TLS hides the prefixes.
- An unsalted SHA-1 prefix narrows an offline guess at that password by 20
  bits for whoever holds the prefix. That is why the check is opt-in.
- Requests carry no cookies, no cache and no identifier beyond the
  connection. Failures are quiet: that prefix counts as not breached and is
  asked again at the next change. The replies live in memory and are
  dropped at lock and when the switch is turned off.
- It never runs while locked, nor from Get, the quick store or AutoFill:
  the quick tier stays blind (6.7).

**Change password on site** opens the entry's login page if it has one
(6.20), otherwise `https://<the entry's host>/`, in the browser; the user
edits the entry afterwards as usual. Without a login page, a host with
anything but letters, digits, dots, hyphens, colons and brackets gets no
button.

### 6.15 Password history

Sources: `vault.rs` (`Entry.password_history`, `PastPassword`,
`Entry::carry_password_history`, `PASSWORD_HISTORY`), `sync.rs`
(`resolve`, the accepted-proposal path), `vulti-ffi`
(`with_password_history`, `mirror`, `shared_logins`). Tests:
`tests/history.rs`, the "password history" sections of the Apple harness
and the Android engine test, and their decoy sections.

**Why in the entry.** The log does not keep old versions: reconcile retires
every superseded record (6.6), and every device drops a retired record. So
a login's earlier passwords are a field of the entry itself:
`password_history`, newest first, at most 10, each `{password,
replaced_at}` (Unix seconds when it stopped being the password). The field
is left out of the JSON when empty.

**Who writes it.** Only an unlocked session. Every unlocked edit goes
through `with_password_history(previous, edited, now)`: the history of
`previous` (the version shown), plus `previous.password` replaced `now` if
the password changed; whatever history `edited` came with is ignored; an
earlier password equal to the new one, repeats and empty passwords are
left out; the list is cut to 10. A notes-only edit adds nothing. `resolve`
with `Update` does the same for a locked save that is approved. A proposal
(a locked save, a member's save) never carries history: reconcile and
`AddAsNew` drop any it has, and `Update` starts from the stored entry.

**Sync.** The history travels and merges with the entry: the newest
authenticated version wins (6.6). Two devices that each change the same
login before they sync keep only the winner's edit and so only its history,
as with any other field of the losing edit.

**Delete.** `UnlockedVault::seal_entry` writes a deletion marker without
history, whatever the app passes, since the marker stays in the log for
ever (10.4). A marker beats older versions (6.6), so a version with history
that arrives later from an offline device does not bring the login back.

**Where it never goes.** The quick tier (`Credential` has no such field;
`QuickStore::rebuild` copies username, password, code and notes only), a
sharing package (`shared_logins` clears it and the package carries only
site, username, password and code; `shared_digest` does not cover it), and
the decoy vault: `mirror` writes every decoy copy with an empty history,
also when the decoy copy's own password changes, because the decoy's
earlier passwords would be the real vault's.

**In the apps.** The login's detail shows "Password history (N)" folded
away; opened, each earlier password is masked until revealed, with Copy and
"Replaced <date>" (`docs/APP-UI.md`). Nothing is filled from it.

### 6.16 Typed items: cards, IDs, Wi-Fi, notes, SSH keys

Sources: `crates/vulti-core/src/item.rs`, `vault.rs` (`Entry.item`),
`quick.rs` (`rebuild`), `sync.rs` (`scan`), `vulti-ffi` (`Item`,
`ItemKind`, `ItemField`, `item_kinds`, `item_title`, `item_search_text`,
`wifi_qr`; `mirror`, `shared_logins`); `docs/APP-PROTOCOL.md` "Items".
Tests: `tests/items.rs`, the unit tests in `item.rs`, the items sections of
the Apple harness and the Android engine test.

**Model.** `Entry` has one optional field for items, `item:
Option<Item>`, serialised only when set (`skip_serializing_if`), read as
`None` when absent. `Item` is `{kind, title, fields}`: `kind` a string,
`title` a string, `fields` a map from key to string. Items use the same
record format, log and protocol as logins.

**A note's folder.** `Item` has `folder`, a string: the folder a secure
note sits in on the Files side, a path of names joined by "/" like a
file's `FileRef.folder` (cleaned the same way, `folder_path`), empty for
the top. It is serialised only when not empty and read as empty when
absent. The apps set it only on notes.

**Why a string map.** A record that does not parse is retired at the next
reconcile (6.6). A strict typed enum would make a device whose app does
not know a kind retire, and so delete everywhere, every item of that
kind. With a kind string and a field map, every version parses every
item, and an app keeps fields it does not know when it edits. The kinds and
their fields are defined once, in the core (`item::kinds`), and the apps
build their screens from `item_kinds()`.

**Kinds.** `card` (bank or issuer, network, cardholder, number, expiry,
CVV, PIN; the network is one of `item::CARD_NETWORKS`, picked or read from
the number), `identity` (kind
of document, name, date of birth, number, issuer or country, issued,
expires; the dates are YYYY-MM-DD and marked `date`, so forms offer a date
picker), `wifi`
(network name, password; no network type: a password means WPA, none an
open network, and an older item's `security` is kept but not read), `note` (no fields: the text is the
entry's `notes`), `ssh` (private key, public key, passphrase). The secret
fields are the card number, CVV and PIN, the Wi-Fi password, the private
key and the passphrase: masked until revealed, copied as secrets, never
searched (`Item::search_text`).

**Names.** Only a note has a title the user types. Every other kind is
named from its own fields (`Item::auto_title`), so the forms ask for no
name: a card "<bank> <network> •• <last four>" ("ANZ Visa •• 4242"), an
ID its `id_name` ("JP Passport AUS"), an SSH key its public key's comment
("me@laptop") else its type ("ed25519 key"), a Wi-Fi network its name.
An older item's title still names it until it is next saved, which drops
it.

**Scanning and photos.** A card or ID is scanned from a photo, never a
live feed. The platform finds the text or barcode; the core reads an ID
from it (`idscan.rs`: `from_aamva` for a US or Canadian licence's PDF417,
`from_mrz_lines` for a passport's or ID card's machine-readable zone,
TD1/TD2/TD3, whose number and expiry must pass their check digits,
`from_printed_text` for a card's printed text, front and back: a Medicare
card, a licence's labelled number and dates, any other card's labelled
number and expiry, the name from the front only; FFI `id_from_barcode`,
`id_from_text`, `id_from_printed_text`). Scans fill the birth date too
(the zone's, the barcode's `DBB`, a licence's earliest printed date). The
phones crop each photo to a frame in the document's shape; an ID card is
taken front and back. The photo is kept: saved as a photo
file entry (folder "Scans"), and the item's `photos` field (`item::PHOTOS`,
not one of the kind's fields) lists those entry ids
(`Item::photos`, `with_photos`; FFI `item_photos`, `item_with_photos`). No
format change: the field is one more string in the map, which older
versions keep. Deleting the item deletes its photos; `mirror` drops the
field from the decoy's copy, since files never go there.

**Which tier.**

- Items are never in a host or name slot: browser fill and system AutoFill
  lookups (`find`) never return one. `QuickStore::rebuild` keeps part of
  each item for a locked Get, found by its title or its kind's word: a
  card without its CVV whole or its PIN (6.24); an ID, Wi-Fi network, note
  or SSH key without the private key (6.25).
- A locked device may add a new item (the locked home's **+**): a
  proposal with the item and nothing of a login (empty host, username and
  password; no passkey, file or `edit_of`). Like a file it stands alone and
  is accepted as a new entry with a derived id, kept whole (its notes, a
  card's CVV as a field). A locked card's or ID's scan photos go first,
  each a file proposal (folder "Scans"), and the item's `photos` field
  lists the ids those proposals will be accepted as (`accepted_entry_id`,
  derived from each sealed record), so any device that accepts them ends
  with the item and its photos linked. Any other proposal carrying an item (an edit, a
  delete, one with a host or password) is dropped and retired, so a locked
  device or a member can add an item but never change or remove one.
- Card AutoFill is not built. The iOS 27.2 SDK's credential provider
  (`ASCredentialRequestType`) has password, passkey and one-time-code
  requests only; there is no credit-card request for third-party providers.
  iOS 18 added "text to insert" (`prepareInterfaceForUserChoosingTextToInsert`),
  which a user picks from the context menu of any text field; it is not
  card autofill, and it would run in the extension, which cannot take part
  in an unlock, so it would need the card in the quick store. Android's
  autofill framework has card hints, but this app fills browsers only, from
  the quick store, one site per approval (8.5). Both would put card numbers
  within reach of one device and one approval.

**Sharing and the decoy.** An item can be shared like a login (6.11):
`shared_logins` gives a member what a locked Get shows of it (6.24, 6.25)
and no more, and a member can only look at it. An item can be in the decoy
vault like a login: `mirror` compares and copies the item.

### 6.17 Backup and export

Sources: `crates/vulti-core/src/backup.rs`, `csv.rs`, `vault.rs`
(`seal_authored`, `open_authored`); `vulti-ffi` (`backup_header`,
`open_backup`, `backup_header_length`, `logins_csv`); Apple
`Shared/Core/Backup.swift`, `VaultSession.restore`; Android
`engine/Backup.kt`, `VaultSession.writeBackup` / `restoreBackup`. Tests:
`tests/backup.rs`, `csv.rs` unit tests, the "backup and export" sections of
the Apple harness (`Harness/BackupTest.swift`) and the Android engine test
(`backupTest`). Screens: `docs/APP-UI.md` "Settings".

Both are made in Settings while unlocked, from the vault that is open; the
decoy vault exports what it holds, the same way.

**Encrypted backup.** One file with the whole vault: its log and the blobs
of its files. It adds no cryptography; it reuses what is already sealed to
the vault:

```text
"VULTIBAK" (8) | version u32 BE = 2 (4) | head length u32 BE (4)
head: public length u32 BE | public part | sealed header
blob | blob | ...                  as the header lists them, stored bytes unchanged
```

The header is JSON `{created_at, vault, log, with_files, blobs: [{id,
size}]}`: the public vault material, the vault log exactly as stored
(sealed records and signed retirements), and the id and size of each blob
that follows. It is sealed like an authenticated record (6.5): the JSON
`{body, auth}` with the author-key HMAC, sealed to the entry key with the
hybrid seal (6.1), but under AAD `"vulti/backup/v1" || "VULTIBAK" || version`, so it can
never be taken for a record. Each blob is already encrypted under a key that
only its sealed entry holds (6.10).

- *Useless alone, and with one device.* Opening the header needs `e`; so
  does every record in it and so every blob key. One device has one share;
  one share and the file are no more than one share.
- *Only this vault's sessions write or open one.* `backup_header` refuses a
  vault that is not the session's; `open_backup` needs the header to open
  under `e` and its tag to verify under the author key, and the vault inside
  to be this vault. A backup of another vault, of the decoy vault (another
  entry key), or with any changed header byte is refused whole
  (`OtherVault`, "This backup is from another vault, or it was changed").
  Not a backup, or a later version: `NotBackup` / `BackupVersion`.
- *What the file shows.* That it is a Vulti backup, its version, the header
  length (about the size of the log) and the total size. Not the number of
  entries or files. A real vault's and its decoy's backups look alike.

**Files are optional.** "Include files" (on by default, offered when the
vault holds files) writes the blob of every live file that is on this
device; off, no blob is written and `with_files` is false. The files'
entries are in the log either way, so after restoring a backup without
files they show as not on this device until a linked device sends the blob.
Size: the log (each record is about twice its sealed size, as hex, plus the
retirements, which are never pruned, 10.4) plus each file's length plus 40
bytes. A vault of a few hundred logins is tens to hundreds of kilobytes; with
files it is about the sum of the files (each at most 16 MiB). A file whose
blob is not on this device is left out and counted ("1 file is not on this
device yet and not in the backup").

**Restore** ("Restore from backup", into the unlocked vault). The header
first; a refused header changes nothing. Then the backup's log is merged as
a peer's would be: `log.apply(vault, backup_log.delta_for(log.summary()))`,
then the normal reconcile (6.6). So:

- retirements must carry this vault's retire signature (`BadRetirement`
  otherwise, nothing applied);
- a record this log has retired is not brought back;
- the newest authenticated version of each entry wins, so a backup never
  overwrites a newer edit and never undoes a delete made after it (the
  marker stays in the log); restoring twice changes nothing;
- a proposal in the backup is treated as one (it becomes a new entry or a
  pending save);
- what changed syncs to the linked device like any edit.

Then each blob is read in turn and kept only if its hash is its id and a
live file in the vault lacks it. A file cut short or changed after the
header stops the restore with "The backup's files are damaged or cut short.
Its logins were restored."

What restore is for: a device whose log or blobs were lost (a reinstall
after the other devices also lost a file, issue 23), or an old state of the
vault from before devices were replaced. A reshare keeps `e` (6.8), so a
backup made before replacing a device opens afterwards. **Restoring onto a
different vault is not possible**: a new vault has a new `e`, and the old
records, retirements and blob keys open only with the old one. Moving the
contents to a new vault would need the old vault unlocked by two of its own
devices; nothing does that. If two shares are lost (two of three devices,
or a device and the emergency key), the vault and every backup of it are
lost with them.

**The vault's public part** (6.27). The head starts with the vault's
public part in the clear, before the sealed header. The public part is
JSON `{p3, wrapped_m}`: the P-384 threshold key and the wrapped vault
secret, as in the vault blob (6.3 step 7, hex). They are public material
(5.1) and open nothing alone; with two shares of the vault, each with its
`k_i`, they open `m`, and so the header, on a device that has never held
the vault: the restore of a one-device vault on a new device (6.27). The
header's AAD covers the public part, so it cannot be swapped. Every vault
writes it, the decoy too (the same `P`, its own wrapped secret), so a real
vault's and its decoy's backups look alike; the file also shows which
vault it is from to whoever has another of its backups. Sources:
`backup.rs` (`BackupPublic`, `backup_public`), `vulti-ffi`
`restore_unlock`. Tests: `tests/backup.rs`.

**Plain CSV.** `logins_csv`: header `Title,URL,Username,Password,Notes,OTPAuth`
(the layout Apple Passwords and Safari export; Chrome, Firefox, 1Password and
Bitwarden import it by column name), one row per login: every entry that is
not a file, not deleted and has a site, a password or a one-time code (a
note alone is left out). Title is the site, URL `https://<site>`, OTPAuth
an `otpauth://totp/` URI. Fields with a comma, quote, line break or a
leading or trailing space are quoted (RFC 4180), quotes doubled; lines end
in CRLF; UTF-8 without a BOM. Formula-looking fields (`=`, `+`, `-`, `@`)
are not altered, so passwords survive. The apps put it behind a warning
that the file holds every password in plain text and then offer to delete
it, as the CSV import does. The Apple CSV import reads it back unchanged
(harness).

**No decrypted temporary files.** The CSV and the backup are built in
memory (Apple) or streamed (Android) and written only where the user
chooses (save panel on the Mac, the Files save dialog on the iPhone, the
Storage Access Framework on Android). On iOS the system's save dialog may
stage the document in the app's temporary directory; the app removes any
file of that name there when the dialog closes **[unverified]**. Apple
builds the whole backup in memory before saving, so a vault with many large
files needs that much memory; Android holds one blob at a time.

### 6.18 The emergency key

Sources: `crates/vulti-core/src/emergency.rs`, `crates/vulti-core/src/picture/`
(the picture form); `vulti-ffi/src/lib.rs` (`emergency_finalize`,
`seal_emergency_key`, `decoy_emergency_key`, `EmergencyKey`,
`HiddenPicture`). App rules: `docs/APP-PROTOCOL.md` "The emergency key";
screens: `docs/APP-UI.md` "Export emergency key", "Opening with the
emergency key". Tests: `tests/emergency.rs`, the emergency sections of both
smoke tests, `apple/Harness/EmergencyTest.swift` and `emergencyTest` in
`android/engine-test/DeviceTests.kt`; for the picture,
`picture/hidden/tests.rs` (unit tests) as well.

The emergency key is for when two devices of a three-device vault are lost,
or one of a two-device vault (decision 14, 6.21). A one-device vault has two
and uses one at every full unlock (6.27). It is a Shamir share,
id 4, of the same 2-of-n polynomial, kept offline as a
QR code under a passphrase, or as a picture with no passphrase (below,
"The picture key"). The threshold stays 2: the key and any one
device open the vault; the key alone is one share and opens nothing; two
devices open it as before.

**Export is a reshare with every device of the vault.** The devices deal
(participants `[1, 2, 3]`, or the two ids of a two-device vault) to
themselves and 4 (`export_members`), as in 6.8 with one more member. The
epoch moves on; `P`, `E`, `e`, the roster and every record are unchanged.
Every device must be present because any reshare changes every share: a
device left out would hold a stale share. The host sends the commit and
saves its own new share at once, then waits for each guest's `saved`. A
guest that does not confirm does not end the run: the host is on the new
key, tells the guests that saved that not every device did (`done` with
`"all": false`, so they keep their previous shares), ends that guest's
connection (`not confirmed`), and shows the key with one line naming
that device (both, when neither guest confirmed). Such a guest still unlocks with the others by their
previous shares (6.4, 6.8) and rejoins with Add device (6.8). Why not
the simpler designs:

- Two devices compute `f(4)` from their current shares with no reshare.
  Cheaper, but the key is then fixed by the polynomial and can never be
  revoked short of a reshare anyway.
- Each device wraps its own share for the key. One device's share is then
  enough with the passphrase, so the key plus nothing else opens the vault.

**Passphrase: required.** At least 8 characters after trimming, typed
twice, and not the vault's name (compared after `normalize_vault_name`).
Without one, the QR is a share in the clear, and a share is half the
vault. Pictures of a QR end up in photo libraries, cloud photo backups and
screenshots, often on one of the vault's own devices; a plain QR on a
phone would make that phone alone enough to open the vault, which is the
one thing 2-of-3 is there to stop. The passphrase is the only secret that
is not on a device.

The vault name is never in the QR and is not used as the passphrase or
mixed into it: the QR would then be an offline test of guesses at the
vault's name, which 6.9 and 6.12 keep secret.

**Format.** `VULTIK1:` followed by upper-case hex of
`version (1) = 5 || log2 iterations (1) || salt (16) || nonce (12) ||
ChaCha20-Poly1305(epoch u32 BE (4) || P-384 share scalar (48) || share of
k (32) || share of the signing root (32, 6.31; zeros if the vault has
none)) || tag (16)`: 162 bytes, 332 characters, in QR alphanumeric mode
(docs/PQ-HYBRID.md 5.3). Version 3, the same without the root's share
(130 bytes, 268 characters), is still read. The key is PBKDF2-HMAC-SHA256 of the trimmed
passphrase, 2^20 iterations; the AAD is `"vulti/emergency/v1" || version
|| log2 iterations`. A reader accepts 2^10 to 2^24 iterations. The QR carries no vault id: `share_for` ties it to a
vault by checking that its epoch is the device's and that `scalar · G` is
the device's verification share for id 4.

**Revocation.** Every export deals a new polynomial and moves the epoch
on, so the previous key's scalar no longer matches verification share 4 of
any device and fails with `EpochMismatch` ("This key no longer opens the
vault"). Add device reshares to `[1, 2, 3]` only, which removes id 4 from
the verification shares, so it revokes the key too. A recovery is
followed by Add device, so a key is used once. A recovery checks the key
against the device's current share only, never its previous share; but
a previous share, while a device keeps one (6.8), is still a share the
previous key combines with (Limits, below).

**Recovery.** On the locked home, Scan reads text for which
`is_emergency_key` holds; one screen asks for the passphrase and the vault
name. The passphrase opens the QR before any approval ("Wrong passphrase"
otherwise). One approval then finds the vault for the name, `share_for`
checks the key against the device's share, and the two shares unlock the
vault on that device, with no link. Its list's footer, where a linked
vault names its link, says "Opened with your key" and offers Add device
(6.27): the device hosts a reshare in which
it and the key (id 4, from memory) deal to `[1, 2, 3]`, the new device
taking the lower free id. A second Add device, now with two devices,
brings in the third. Then a new key is exported.

**Decoy.** Export runs the same screens and messages in the decoy vault
(6.12) on every device. Nothing is saved; the host shows
`decoy_emergency_key(epoch + 1, passphrase)`, a key of the same length that
opens under the same passphrase and holds a random scalar, a share of
nothing. The real vault's key is untouched. Settings says nothing about
whether a key exists, in either vault. So someone who makes the owner open
the decoy and export a key learns neither whether a real key exists nor
the real one.

**The picture key (no passphrase).** The owner's choice, as the other form
of the same export: Export asks Picture or QR code. The picture needs no
passphrase: **the picture and any one device (with its normal user check)
open the vault.** Its only protection is that nobody else knows the picture
is a key. So it must not be kept on any of the vault's devices, nor in a
photo library or cloud backup they sync with: a device that holds the
picture is the vault on its own to whoever has that device and its
passcode, which is what 2-of-3 is there to stop. The export screen says so
in one line ("With one of your devices, this picture opens the vault. Keep
it off your devices.").

**How the picture key works.**
Wording: the picture is the **key**, the QR under a passphrase is the
**code**. A key is a simple unlock: 128 bits, hidden in a picture the user
chooses. Everything else (the share, the epoch, the vault's public data)
stays with whatever the key is used with: a device, or the code.

- **The model.** Every recovery is the key plus one other thing:

  | Vault | Opens with | Holds the sealed share and vault data |
  |---|---|---|
  | 2 or 3 devices | a remaining device + the key | the device's vault slot |
  | 1 device, device lost | the code + passphrase + the key | the code |
  | 1 device, code lost | the device + the key | the device's vault slot |
  | 1 device, key lost | the device + the code + passphrase | as for the code above |

  The key alone opens nothing (it is a key to a box it does not hold); a
  device alone, or the code with its passphrase alone, holds one share and
  a box it cannot open.
- **Sealing.** At export the host draws `K`, 16 bytes from the OS. The
  key's share (`epoch u32 BE || P-384 scalar || share of k`) is sealed with
  ChaCha20-Poly1305 under `HKDF-SHA256(K, info = "vulti/emergency/key/v2")`
  with a fresh 12-byte nonce, AAD `"vulti/emergency/key/v2" || key id ||
  format`. The **sealed share** is `format (1) || nonce (12) ||
  ciphertext || tag (16)`, format 4: the body is `epoch (4) || s (48,
  P-384) || k_s (32) || r_s (32, the share of the signing root, 6.31;
  zeros if none)`, 116 bytes, so 145 bytes in all (format 3, without
  `r_s`, 113 bytes, is still read). It goes to every member device in the
  export's last message, inside the session's encryption, and each keeps it
  with its own share (`KeyShare.sealed_key`, in the same keychain item,
  6.9). Any reshare makes shares without it; a previous share kept
  after it (6.8) still carries the one it had. A one-device vault's device
  keeps the sealed share for 5, and its code carries it too (below). `K`
  itself is kept only in the picture.
- **Any device makes the picture, live only.** The export's host (any
  device: the one where the user starts) also hands `K` to every device
  that took part, so the user can choose the picture on whichever device
  holds it (start on the Mac, pick from the phone's camera roll). The
  first device to make one sends the finished picture to the others, so
  every device shows it and can save or print it; each then drops `K`. A
  check passed on one device counts for all. The picture is `K` too, so it
  lives by the same rule. `K` stays in memory only, and only
  while the ceremony's connections are open: a device holding `K` beside
  its sealed share could open the vault alone, so `K` is never saved and
  is dropped when its device's key screens end or its connection closes.
  Two pictures made of the same `K` both open the vault.
- **What the picture holds.** `K (16) || check (4)`, the check being the
  first bytes of SHA-256(`"vulti/emergency/key/check/v2"` || `K`): 160
  bits. Coded with a rate-1/3 convolutional code (constraint length 7,
  generators 133, 171, 165 octal, 6 zero tail bits): 498 coded bits.
  Then one of four **scrambles**: scramble 0 flips nothing; scramble `s`
  (1 to 3) flips the coded bits where a fixed public stream (`Rng` seeded
  from SHA-256(`"vulti/emergency/key/scramble/v1"` || `s`)) has a 1. The
  reader tries each in turn; the check says which one the picture uses.
- **The code in a one-device vault** (6.27) is version 6 of "Format"
  above: the encrypted body is share 4 (116 bytes, as in version 5)
  followed by the sealed share for 5 (145 bytes), 307 bytes in all and
  622 characters (version 4, without the root's shares, 243 bytes and 494
  characters, is still read). With its passphrase it gives share 4; the key opens the
  sealed share for 5; `restore_pair` takes the two with the P-384
  group key from the backup (6.17, 6.27), each share with its share of
  `k`, and rebuilds the verification shares. So the code, its passphrase and the key make a new device with
  no device left. The vault's contents come from that backup (6.17): the
  code holds keys, not contents. The decoy code is the same length.
- **Choosing the picture** (a step of the export, before the key is made).
  Two choices on one screen: **Upload a picture** (from Photos or Files),
  or **pick one** from the gallery: 48 generated natural scenes, twelve
  scenes in four variants each (Mountain lake, Coast, Dunes, Meadow,
  Autumn leaves, Pebbles, Lagoon, Blossom, Farmland, Canyon, rows of
  Lavender, Tulips, Vineyard or Tea, Forest; `gallery::gallery(i, w, h)`,
  fixed: picture `i` is always the same, labelled by `gallery::name_of`).
  The gallery pictures have detail everywhere (no flat sky or water), mid
  tones, and no strong contrast at the mark's own scale, which would drown
  it. Every one holds a key: 12 random keys in each, all 576 hidden
  (release, Mac). The chosen picture is the **seed**: its content
  is kept; only what the mark needs is added (below). The gallery is a
  fallback too: when a photo cannot carry the mark even at the strongest
  step (below), the screen says so and offers the gallery.
- **The mark.** Hidden in luminance. The change goes equally on red,
  green and blue; where a channel is at its limit (a saturated sky, a
  deep shadow) it goes on the channels that still have room, so it is not
  clipped away (a slight hue shift there).
  The picture is scaled to 2048 px on its long side. A tile of `N x N`
  cells, `c` pixels each, is repeated across the whole picture, so any
  part of it, cropped or not, carries every bit. Each cell carries one
  chip: a pseudo-random sign (a fixed public stream) for one coded bit,
  spread over all cells of the tile; on top, a fixed public **pilot**
  pattern (a share of the energy) for finding the tile. Cells are drawn
  with a smooth kernel, not as squares. The strength in each place
  follows a visibility mask: more where the picture is busy, less where it
  is flat. The tile is 32 x 32 cells of 10 px (at 2048).
- **Boost** (`BOOST`, 8 steps). Steps 0 to 5 raise the mark's strength
  (least and most amplitude) and add local contrast: 0 is invisible, 2 a
  fine grain, 4 and 5 a clearly styled, contrasty look. Steps 6 and 7 are
  the **textured style** for flat or dark pictures: a strong mark under a
  soft wash, so it reads as watercolour paper, not noise. The wash is too
  coarse for the reader, which removes everything that slow.
- **Check before saving** (`hidden::hide`). The app embeds at each step
  in turn from step 2 (0 and 1 never survive a print) and runs the reader
  after each simulated damage (a print photographed with a phone:
  halftone, ink spread, tilt, uneven light, blur, noise; a screenshot,
  JPEG, shrinking), the prints first so a weak step stops early. It keeps
  the first step that reads with a margin of 2 (soft-bit SNR) after all
  of them and shows that picture. If none does, it tries steps 5 to 7
  again with scrambles 1, 2 and 3: a key's tile can clash with a
  picture's own structure in a photo of a print taken from far away
  (about 1 key in 25 for some busy pictures),
  where another tile does not. If still none does, the picture is refused
  (the gallery is offered). Seconds on a Mac; run off the main thread.
- **Reading (upload, not scan).** There is no camera reader for the key.
  The user chooses an image: the saved picture, a screenshot of it, or a
  photo of a print. With time to spend on one image the reader whitens it
  (removes the picture, keeps the fine texture), finds the tile's
  repetition in the image's autocorrelation (its size, rotation and
  stretch; in a tilted photo that repetition spreads into a run of peaks
  along one direction, and the reader also tries their weighted centre as
  a square tile, which is nearer the true size than the strongest), finds the pilot's offset and the orientation (any of the 8
  quarter turns and mirrors) at the centre of the image, then grows a
  perspective map outward patch by patch (each patch searched near its
  nearest found neighbour's offset, so a lean or a curl is followed; with
  2 x 2-tile patches when single tiles are too weak), fits a homography,
  aligns to a tenth of a cell, averages all copies of the tile weighted by
  how strongly the pilot shows in each patch (so a shadow the print
  filled in does not drown the rest), undoes the blur between
  neighbouring cells (measured from the pilot), and decodes the soft bits
  with Viterbi; the check decides. Then, per vault on the device, it tries to open that
  vault's sealed share with `K`; one that opens gives the share, and
  `share_for` and the rest are as for the QR code.
- **Decoy.** The decoy vault shows a picture with a random `K` and seals
  nothing. It reads as a key and opens nothing; the decoy's check after an
  export passes when the key read back is the one shown.
- **Revocation.** A new export draws a new `K` and replaces the sealed
  share on every device, so an old key opens no box.
- **A found picture.** Anyone with the open-source reader can tell that a
  picture carries a mark and read `K`. `K` alone is 128 random bits that
  open nothing without a device or the code. Nothing in it names Vulti, the
  vault or the owner.
- **Measured** (`crates/vulti-core/src/picture/hidden/`,
  `tests.rs` `measure`; seven 2048 px pictures: a lake photo, four smooth
  abstract wallpapers, one dark wallpaper of dense radial lines, a truly
  flat sky; and eleven gallery pictures). Damage: saved PNG, JPEG 60, a
  phone screenshot, that screenshot shrunk to 75% and JPEG 70, shrunk to
  800 px and JPEG 70, and printed (inkjet: error diffusion; laser: 4x4
  clustered dots) then photographed at 1800 px across with a 0.2 lean and
  4° turn, and at 1100 px with a 0.3 lean and 8°. Margin is the soft-bit
  SNR after the worst damage; Viterbi needs about 1.4, and a margin `m`
  would carry about `160 (m / 1.4)^2` bits. Tile 32 x 10 px.

  | Picture | Step 0 (37-45 dB) | Step 2 (31-37 dB) | Step 4 (25-31 dB) | Step 6 (22-24 dB, textured) |
  |---|---|---|---|---|
  | Lake photo | print fails | 0 (laser) | 2.9 | 2.5 |
  | Wallpapers (4) | print fails | 1.2-2.5 | 2.8-3.8 | 2.7-3.2 |
  | Flat sky | print fails | 2.4 | 3.4 | 3.1 |
  | Dark radial lines | print fails | print fails | print fails | print fails |

  Digital damage alone reads at step 0 everywhere (worst 0.9-4.4; the
  dark radial picture at step 2). Every picture except the dark radial
  one reads after all damage by step 4, most at a margin near 3 (~700
  bits, four times the payload). The dark radial picture is refused and the gallery
  offered. Timing: 7-25 s for a check of all eight damages on a Mac
  (release), about 1 s per read; phones not measured. Real printers and
  cameras not tested; all damage is simulated.

Limits:

- **The picture has no passphrase**: it and one device are the vault
  (above). Keep it where a thief of a device would not also find it,
  never on a vault device. If in doubt, use the QR with a passphrase.
- **The passphrase is the only thing between the QR and a device.** With
  the QR and one stolen device that its approval can be passed on, PBKDF2
  at 2^20 is all that stands in the way. Each guess costs about a second
  on a phone but far less on dedicated hardware, so a short or guessable
  passphrase gives little. The apps ask for 8 characters and say it cannot be
  recovered; they do not measure its strength. **[inferred]**
- **Revocation does not reach old shares** (issue 7). A revoked key still
  combines with any device share of its own epoch. After a device is lost,
  Add device revokes the key for the devices you have, but the lost
  device's share and the key it was exported with still open the vault
  together. A device that keeps its previous share (6.8) holds such a
  share itself: the replaced key, or a replaced device's share, still
  combines with it, and the previous share still carries the old sealed
  share of a picture key. That ends when the device drops it (every
  pending device confirmed, or unlocked with at the new epoch); if a
  pending device never returns, only at the next key change.
  Keep the key where a thief of a device would not also find it.
- **The host sees every share** of the new set while it computes the
  emergency share (it holds two in any case, since it shows the key).
- **Every device that took part shows the key.** The host hands it over in
  its last message, inside the session's encryption, so the key is on each
  of their screens until Done, in memory only. Each of them already holds a
  share, so a device and its own screen together are as much as the key and
  that device: the same as on the host. **[inferred]**
- **A decoy key opens nothing** if tested with one of the owner's devices,
  with the same message as a revoked key (issue 32).
- Apple and Android have each been tested against their own engines only;
  no export or recovery has run between an Apple and an Android device.
- The Windows and Linux app (8.6) offers Export emergency key, hosts or
  joins an export, opens a vault with the key (read from an image file),
  and runs Add device with it, through the Android engine. Not tested on
  those systems.

### 6.19 Activity

Sources: `crates/vulti-core/src/activity.rs`; `vulti-ffi` (`ActivityBox`,
`UnlockedVault.add_activity`, `open_activity_box`, `set_activity_decoy`,
`keep_decoy_activity`, `VaultContents.activity`). App rules:
`docs/APP-PROTOCOL.md`, "Activity". Tests: `tests/activity.rs`, the
"activity" sections of the Apple harness and the Android engine test.

The owner reads, while unlocked, what happened with the vault on each device
(unlocks and with which device, Gets, refused Gets, locked Adds and Edits,
AutoFill, Add device, sharing, members' saves taken in, what the decoy
shows), to spot a stolen or misused device. Nothing of it is readable while
locked, and nothing in it records which name was typed or whether it was
right.

**Two stores, each of a fixed size.**

- **The box** holds what happens while the device is locked. A locked device
  has no vault key, so each event is sealed with the hybrid seal (6.1, AAD
  `vulti/activity/v1`) to the main vault's entry key `(E, ek)`, as a
  locked save is. It is one file per device beside the main vault's files,
  always `activity_box_size()` bytes (364,261): a header and 128 cells. A new event
  goes into the newest cell and pushes the oldest out. The file is there
  from the moment a device has a main vault, so its being there says nothing.
  Each cell has two halves, each a 256-byte padded plaintext sealed to a
  key. The first half is sealed to the entry key. The second is sealed to
  the decoy's entry key and repeats the event only when the decoy may show it; otherwise it is
  random filler of the same size. The decoy may show a Get that found
  nothing, a refused Get, and a Get or fill whose result matches one of the
  decoy's logins. The header holds the decoy's public key, a salt, and 64
  marks (SHA-256 of salt, site, username and password of each decoy login,
  then fillers).
- **Boxes travel while locked.** Because the box is sealed to `E`, any
  unlocked device of the vault can read it, not only its own. Devices pass
  their boxes on every automatic session between two of the vault's
  devices, newest wins, and a locked device keeps the others' to pass on;
  an unlocked one reads each into its vault at once. So a locked Get on one
  phone is in the vault's activity, on every device, before that phone
  unlocks; its own unlock adds nothing twice (events are kept once by id).
  A box carries nothing a locked device can read, and every box is the
  same size. A locked use of a login (copied, revealed, filled) is recorded
  in the box too, as `used` with the site and username, and goes into
  Recent where the box is read; it is never shown as activity
  (docs/APP-PROTOCOL.md "Activity while locked").
- **Activity records** hold what the owner reads. Each device writes one
  authenticated record (id `vulti-activity-<device>`) holding the newest
  events of everything it knows, as many as fit. The record is padded to
  one length (a 3,072-byte body, about 35 events), so its ciphertext says
  nothing about how much happened. `reconcile` returns their union, newest
  first and at most 100 (`activity_max_shown()`), as
  `VaultContents.activity`, never as entries. Only an unlocked session can
  write a record; a locked save can never become one.

**Unlocking reads the box and never changes it.** Both the real and the
decoy unlock open their own half of every cell and add what they read to
their own record. A decoy unlock therefore leaves the box byte for byte as it
was. The one write a real unlock may make is `set_activity_decoy`, and only
when the decoy's logins changed: it updates the header's key and marks.

**The decoy looks the same.** At every real unlock the real vault writes the
decoy vault the same number of activity records, all of the same size
(`keep_decoy_activity`). They hold the decoy's own events plus copies of
those real events the decoy may show: unlocks, Add device, Gets that found
nothing, refused Gets, a rename, and Gets or fills for a site the decoy
holds. Copies get ids from a key only the real vault has, so the real vault
recognises its own copies when it reads the decoy's records back. What
happened inside the decoy vault comes back into the real vault, shown as
"In the decoy vault: ...". Events of the box's kinds are never brought back,
since the real vault already has them from the box.

**Bounds.** The box has 128 cells and never grows. Each record has a fixed
size, there is one per device, and the list shows at most 100 events. A
refused Get is recorded at most once per 10 minutes (the rate limit's state
remembers when), so pressing Get again and again cannot push the older
events out.

**Sync.** Records sync like any entry, so every device shows every device's
events, each with the device it happened on. That is the point: the device
that was misused may be the one the owner does not have. The box does not
sync; it is read on the device that wrote it, at that device's next unlock.

**What it does not do.** Someone who holds a device and can pass its
approval can still push old locked events out of the box with 128 new ones
(locked Adds or Gets) before the next unlock. Anyone with a copy of the files
can see that the box changed, and when. Issue 31 lists what still differs
between the real vault and the decoy.

### 6.20 The login page

Sources: `crates/vulti-core/src/login_page.rs`, `vault.rs`
(`Entry.login_url`), `sync.rs` (`reconcile`, `resolve`), `csv.rs`;
`vulti-ffi` (`Entry.login_url`, `normalize_login_url`, `open_site_url`,
`mirror`, `shared_logins`). Tests: the unit tests in `login_page.rs` and
`csv.rs`, two in `tests/sync.rs`, the "login page" checks of the Apple
harness and the Android engine test.

A login has a site (`host`, a cleaned host name). It may also have a login
page: the true sign-in address, when that is not simply the site
(`https://accounts.example.com/signin` for `example.com`). It is one
optional field on the entry, `login_url`, added the way `password_history`
and `item` were: a record without it reads as before, and an entry without
one is written exactly as before.

**What is stored.** Every address goes through `normalize_login_url(address,
site)` first. It keeps the scheme, the host (lowercase; with a port that is
not the scheme's own) and the path. The query, the fragment and any
credentials in the address are always dropped, so a session token or a
password in a shared link never reaches the vault. Only `https` and `http`
are taken; an address typed without a scheme is read as `https`. Anything
else gives nothing: another scheme, a host that is not a host name or an IP
address, anything but printable ASCII, a backslash, more than 2,048
characters. `https://<site>/` alone also gives nothing, since it says no
more than the site does.

**Where it comes from.** Only from the user, never guessed:

- typed into the optional **Login page** field under Site, in Add (locked
  or unlocked) and in Edit while unlocked;
- the address shared to Vulti from the share sheet (8.5), offered in the
  New login form;
- a CSV import row's URL (Apple apps), when the row's site came from that
  URL;
- the page a save came from, where the full address is given: iOS AutoFill
  Save when the system names a URL, and the browser extension's captured
  login (the page the form was submitted on, sent as `url` with `save`,
  8.4). Both only prefill the form's field, which the user sees and can
  clear. Android autofill is given the web domain only, so it has none.

**Where it lives.** Only in the vault, and in the decoy for a login chosen
for it (`mirror` copies it with the login). It is never in the quick store:
`Credential` has no such field, so Get, Fill and the locked home never see
it. It is never in a share package (`shared_logins` clears it): a member
holds a quick store only. A deletion marker carries none.

**Locked saves.** A locked Add may carry a login page in its proposal: that
is how New login from the share sheet and a typed field on the locked Add
form reach the vault. `reconcile` and `resolve` take it only with a new
entry (a new site and username, or Keep both), normalise it again, and keep
it only when its host has the same registrable domain as the entry's site.
A proposal that updates an existing login never changes that login's page,
and a locked Edit does not carry one. So a single locked device can attach
a page on the same site to a login it creates, and nothing else: it cannot
point a new login at another site or repoint an existing one. A page on
another site (a shared identity provider) can be set only while unlocked.

**A locked Edit changes only what it changed.** A locked device's copy of
a login may be older than the vault's. So a locked Edit names the fields
it changes in `changes`: `password`, `username`, `notes`, `note_line`,
`totp`, `second_factor`, `label` (`EDIT_FIELDS`). `totp` is a 2FA code
saved while locked (the browser's Save 2FA code, a locked Edit's code):
whole, as a new login's; a quick store's piece sets nothing. An Update sets only those and
the login keeps the rest, whatever the edit carries for them; `reconcile`
holds it only when one of them differs, and the review shows only those.
An edit never names nothing. It still carries the whole login.

`note_line` is one line added under the login's notes as they are when it
is kept (`with_note_line`: not again when they end with it), not the
sender's copy of them: how an agent notes something. Agents read a
login's notes and add a line; they replace all of the notes only with the
notes they read (6.22, docs/REMOTE-AGENT.md).

Keep both makes the new login with the proposal's password. Neither
`changes` nor `keeps_password` is ever on an accepted entry.

**What it is for.** `open_site_url(host, login_url)` gives what **Open site**
on a login's detail and **Change password on site** (6.14) open: the login
page if there is one (normalised again, so a stored value that is not an
address is never opened), otherwise `https://<host>/`. The CSV export
(6.17) writes it in the URL column in place of `https://<host>`.

**What it does not do.** It is not used for matching: Get, Fill and
AutoFill still go by the site alone. The path is kept as given, so a secret
carried in a path (some reset links) would be stored; the form shows the
field before saving. Windows and Linux keep the field through edits and
sync and write it to the CSV, but show no field for it and open nothing
with it.


### 6.21 Two-device vaults

Sources: `vulti-ffi/src/lib.rs` (`SetupSession.twoDevices`,
`emergency_members`, `KeyShare.members`, `KeyShare.hasEmergencyKey`),
`vulti-core/src/emergency.rs` (`export_members`). App rules:
`docs/APP-PROTOCOL.md` "Setup with two devices" and "Exporting (all your
devices)"; screens: `docs/APP-UI.md` "Adding a vault". Tests:
`tests/emergency.rs` (two devices), the harness and engine setup tests.

A vault can be set up with two devices instead of three: any two, phones
or computers. The emergency key (6.18) is then the third share, made at setup
and not optional. Three devices is the default (it was two); two and one
(6.27) are offered beside it.

- **The sharing.** Still 2-of-3, the same polynomial and threshold, over
  members 1, 2 and 4: the two devices and the emergency key. The host
  (id 1, any kind of device) runs the key's setup session (id 4) as well, in
  memory, so it holds two shares until it has shown the key; as an export
  host already does (6.18). It sends the key's share to the guest in its
  last setup message, over the setup's secure channel, so the guest also
  holds two shares in memory while it shows the key; neither saves it. Nothing else in the vault differs: `P`, `E`,
  the decoy vault, the roster (two devices).
- **What opens it.** Both devices, as any vault; or either device and the
  key. A full unlock otherwise always needs both devices; at setup, each
  device opens the new vault with its own share and the key's, which it
  holds in memory until its key screens end. Get (the quick tier) is
  unchanged.
- **The key must be kept.** Setup ends with the key in the form the user
  picks (picture first, or QR code under a passphrase, 6.18), then a check
  that the saved key reads back and opens the vault with the host's share
  (`EmergencyKey.shareFor`). Both devices show the key, so the user can
  save it on either or both. Until a check passes on a device, or the user
  says it was saved on the other device, that device keeps a flag in the
  vault's own state, with the epoch it was set at; after each unlock of
  that vault while its share is still at that epoch, it says the key is not
  saved yet. Any later export or reshare moves the epoch on and
  clears it. The decoy vault keeps no flag.
- **Export** (6.18) deals from every device of the vault to those devices
  and 4 (`export_members`): with two devices, from both, to their ids and
  4. It revokes the previous key as before, and in a two-device vault it
  ends with the same check.
- **Recovery** is as in 6.18: one device and the key add a new device (to
  ids 1, 2 and 3); the vault then has two devices again and no key, and the
  next export (both devices) makes it a two-device vault with a key. The
  host says so.
- **A third device.** Add device with both devices (6.8: participants the
  two, members 1, 2 and 3; the new device takes id 3) makes it a
  three-device vault. Like any Add device it revokes the key; with three
  devices the key is optional again.

### 6.22 Agent password rotation (Mac, Windows, Linux)

An AI agent with a browser can change the passwords of logins the user
picks, on each site, and Vulti keeps the new ones. The agent never gets a
password from Vulti: it gets a list of logins without passwords and asks
for fills; the passwords go from the app to the Vulti extension, which puts
them only into a page whose host is the login's site. Sources:
`apple/Shared/Core/AgentRotation.swift` (the rotations),
`apple/Shared/Core/AgentMCP.swift` (the MCP server),
`apple/Mac/AgentService.swift`, `apple/MCP/main.swift` (the helper),
`extension/background.js`; on Windows and Linux
`desktop/.../core/AgentRotations.kt`, `AgentMcpLocal.kt` and
`crates/vulti-relay` (`mcp`).

**Transport.** The agent's MCP client starts `vulti-mcp`, a helper in
`Vulti.app/Contents/MacOS`, over stdio. Like `vulti-native-host` (8.4) it
holds no keys and decides nothing: each JSON-RPC line goes to the app over
`agent.sock` (the app's Application Support directory, mode 0600) as one
frame, and the reply frame comes back as one line; an empty frame (a
notification's) writes nothing. It starts the app if needed. The app
accepts the socket only from the helper at its bundled path, with the
helper's identifier and, when signed by a team, the app's team
(`PeerCheck`). The app answers MCP itself (protocol 2025-06-18, tools only).
On Windows and Linux the agent's client starts the bundled `vulti-relay`
with the argument `mcp`; it relays the same way over `agent.sock` beside
`browser.sock` (8.6), and starts the app if needed. The app checks the
peer as for the browser socket: on Linux the same uid and the bundled
relay's executable; on Windows only the folder's ACL (8.6), so any program
of the same account could also ask for access (the user still answers the
sheet) or for an armed fill, within its two minutes.

**Access.** Every tool but `vulti_request_access` needs a grant.
`vulti_request_access` needs the vault unlocked (two devices, 6.4). It
brings the app forward with a sheet that lists every login with a site and
a password (not files, items, passkeys or codes alone), with the weak,
reused and old ones (6.14) picked to start with, and the agent's one-line
reason. The user picks logins and a time (15 minutes to 2 hours). The grant
ends at that time, at lock (it is bound to that unlock's session), when the
user presses End on the list's banner, or at `vulti_end_session`.

**Listing.** A vault can hold hundreds of logins, too many for an agent's
context at once. `vulti_request_access` answers with counts of the allowed
logins (allowed, weak, reused, old, fine) and the 50 worst, worst first:
most problems, then weak before reused before old, then the oldest
password. `vulti_list_logins` gives the same counts and a page of the
allowed logins in that order, filtered by `site` (contains, any case) and
`problem` (`any`, `weak`, `reused`, `old`), `limit` 1 to 200 (default 50)
from `offset`; `next_offset` is there while more match. Neither ever
includes a password. Each login comes with its notes.

**Notes.** `vulti_note` {login_id, add | replace + was} writes an
allowed login's notes, saved at once (the vault is open). `add` is one
line (at most 500 characters, newlines made spaces) put under the notes
(`with_note_line`), and nothing else changes. `replace` sets all of the
notes and is refused unless `was` is the notes exactly as they are, so an
agent can replace only what it has read. The instructions ask agents to
read the notes first, add a line, and replace only rarely, when the user
asks.

**Rotation**, for one granted login:

1. `vulti_start_rotation` makes a new password (the app's word style, or
   12 to 64 random characters for sites that limit length, symbols on or
   off) and seals it as a proposal with `Vault.seal_entry`, as a locked
   device would (6.5), with the login's site and username. Reconcile (6.6)
   makes it a pending save for that login at once. So from the first step
   the new password is in the log, synced to the other devices and shown
   in the app's pending saves: a password a site took is not lost if the
   agent stops. Starting again for the same login rejects the earlier
   pending save, unless a form was filled with it (then the agent must
   commit or abort first).
2. `vulti_arm_fill` with `form` `login` or `change` arms the rotation for
   two minutes. When a page with a password field loads in a tab whose host
   normalises (`normalize_host`) to the login's site, the extension asks
   the app (`agent-fill`, 8.4) and gets, once per arm, the username, the
   current password, the new one and, for `login`, the current one-time
   code. A `login` fill is the extension's normal fill; a `change` fill puts
   the current password into the current-password field and the new one
   into the new and confirm fields (by `autocomplete`, then labels, then
   order). The extension reports which fields it filled, never their
   values, and `vulti_rotation_status` returns that report. It offers no
   save for that tab's next submit: Vulti already holds the password.
3. `vulti_commit_rotation` resolves the pending save as `Update`: only the
   password changes, and the old one goes into the password history (6.15).
   `vulti_abort_rotation` resolves it as `Reject`. If the user or another
   device already settled it, commit succeeds only if the login has the new
   password, abort only if it does not.

A rotation still open when the grant ends stays a pending save, for the
user to settle.

**The extension's side.** The content script tells the background worker
when the number of password fields in the top frame changes; the worker
sends `agent-fill` for the tab's host (from the browser, never from the
page). The helper and `vulti-relay` do not start the app for an `agent-`
message, and after a failed answer the worker waits five seconds before
asking again, so pages with password fields neither start Vulti nor start a
stream of helpers.

**What this guarantees.** No password crosses the MCP socket or reaches the
agent through Vulti. A fill reaches only the login's own site, only while
armed, once per arm, only within the grant. The app answers `agent-fill`
only for a helper whose parent process is a browser it registers with
(signed by Google, Brave or Mozilla: `PeerCheck.startedByBrowser`), since
any program can start the helper and that request has no user check; from
any other helper the answer is "no fill" and the rotation stays armed.
Not run with a real browser. **[unverified]** What it does not guarantee: the
page holds the filled passwords, so an agent that can run script in the
page or read field values can read them (the tool instructions tell it not
to; nothing enforces that). An agent can commit a password the site did
not take; the old one is then in the login's history. A page's text can try
to steer the agent (prompt injection), but it cannot widen the grant or
send a fill to another site. Like any unlocked use, it relies on the
unlocked Mac not being compromised (10.2).

### 6.23 One-time codes need two devices

A one-time code (TOTP) is the second factor. If the device that has the
password could show the code alone, one stolen, unlocked phone would be
both factors. So by default a code shows only with two of the vault's
devices together.

**Pieces.** The code's secret is split per device: a degree-1 Shamir share
over GF(2^8) (the AES polynomial), byte by byte over the base32-decoded
secret. Device `x` (its roster id, 1 to 255) holds `f(x)`; any two pieces
give `f(0)`, the secret; one piece gives nothing about it. The line's
coefficients are HMAC-SHA256 under a key derived from the vault's entry
key (`vulti/code-piece-key/v1`), with `vulti/code-piece/v1`, the block and
the secret, kept nonzero: every unlocked device makes the same pieces, so
each device's piece stays the same across rebuilds
(`crates/vulti-core/src/totp.rs`, `Totp::piece_for`, `Totp::join`).

**Where they are.** The vault holds whole codes. A quick store, and a
device package (6.5), hold only the receiving device's piece
(`UnlockedVault::code_pieces`); a whole code that is not kept on one device
is dropped there, so a code saved while locked waits for the next unlock.
A piece never enters the vault: sealing an entry with one fails, an
accepted proposal drops it, and a locked Edit keeps the vault's code.
Members never get a code's secret or a piece; they can ask the owner for
the current code (6.30).

**Showing a code.** A Get or a fill on device A finds its piece, which
shows as "On your other device: open Vulti there". A then sends its piece
of the login's code as `code_piece`: at once when the Get found one login;
with several, only the one opened from the list (the browser extension:
the one it fills; system AutoFill: the one filled, or on Android each one
offered, at most 3) over the automatic-sync sessions
it has with the vault's other devices (pinned to the roster; on the same
network, with the app open; docs/APP-PROTOCOL.md). Device B shows
"site · username · 2FA" with **Show code**: one user check (one key
operation) reads B's own piece from its quick store, and the two join to
the code, shown in memory only. The ask comes first on B, over whatever is
open, until it is shown or set aside; only then does B acknowledge it.
B keeps A's piece in memory for ten minutes. A keeps each piece until
every other device of the roster has acknowledged it, at most ten
minutes, and sends it again on each session that starts in that time, so
a B (and a C) that was locked or closed gets it when Vulti opens there,
and one device showing it does not end it for another. An AutoFill
extension hands its pieces to its app through the shared container
(docs/APP-PROTOCOL.md); a suspended iPhone app sends them when it next
comes to the front. An unlocked B shows the vault's code. The same piece twice, or no
piece for that login on B, is no code.

**Fill.** Browser fill and system AutoFill have no second device at hand.
While the vault is unlocked on the device, the browser fill uses the
vault's whole code, as Show code does: unlocking took two devices (or the
key), so the device already holds both factors, and no piece goes out.
Locked, they fill a code only when it is kept on one device
(`wholeCodes` in apple/Mac/BrowserService.swift and the desktop model).
A system code field (Apple AutoFill) still offers a login whose code is
split: picking it sends the piece and says the code shows on the other
device, to be typed in; nothing is filled. On iPhone the sheet sends the
piece itself, over tailcat and iroh to each own device's kept address
(docs/APP-PROTOCOL.md, "A code piece the same way"), since the app is
asleep while another app is open; for that the app keeps a copy of the
device identity (its Secure Enclave key's blob, usable only on this device,
and the ML-DSA seed) in the keychain shared with its extensions.

A one-device vault has no other device to send a piece to: its codes show
only while it is unlocked, unless kept on one device (6.27).

**Code on one device.** A per-login switch in the entry form (`alone`).
On, the code is whole in every quick store and package, as before, and
fills; it is a choice to trade the second factor for convenience.

### 6.24 Payment cards

A card is an item (`kind` "card": bank or issuer, network, cardholder,
number, expiry, CVV, PIN; named "ANZ Visa •• 4242", 6.11). **Scan** in the card form reads the cardholder, number and expiry
from the camera (or a photo on the Mac), on the device; never the CVV.

**Get, locked.** The quick store and the device package carry each card's
name, bank, network, cardholder, number and expiry, found by a word of its
name ("anz", "visa") or "card". The
CVV is split like a one-time code (6.23): a `fixed` Totp whose secret is
the CVV, so its "code" is the value itself, and each device keeps only
its piece. The Get sends the piece on; the other device shows **Show
CVV** and joins it with its own. The PIN is never in the quick store or
the package. Browser fill and system AutoFill lookups (`find`) never
return cards; only Get does. A card shared with a member (6.11) is its
name, cardholder, number and expiry: no CVV, no piece of it, no PIN.

**Fill, unlocked only.** A card form (number, expiry or month and year,
CVV, cardholder) is offered the open vault's cards after one user check.
Locked, nothing is offered: no device holds a whole card then.

### 6.25 IDs, Wi-Fi, notes and SSH keys in a locked Get

**Get, locked.** The quick store and the device package carry each ID,
Wi-Fi network, secure note and SSH key, found by its title and by its
kind's word ("id", "wifi", "note", "ssh"), an ID also by its kind of
document ("passport"). They keep an ID's fields, a Wi-Fi network's name,
password and security, a note's text, and an SSH key's public key. An
SSH key's private key and passphrase never go in: they need an unlock.
Like a login's password, a Wi-Fi password is whole there, sealed to the
device's quick key. Browser fill and system AutoFill lookups (`find`)
never return items; only Get does. An item opened on any device is marked
Recent in the store, as a login is. These same fields are what a member is
given of a shared item (6.11).

### 6.26 Changes from the other devices, while locked

Every change reaches every device of the vault, locked or not: a device
keeps sending the others what they lack while it is online, from its own
log or, while locked, from a plain copy of it (APP-PROTOCOL.md "Records
while locked"). A locked device keeps what comes in an inbox log beside
its main vault, and its next unlock merges it into the vault and deletes
it. A member's saves reach a locked owner device too, which carries them
to an unlocked one ("A member, while locked"). The log is ciphertext only,
so neither copy tells more than the vault's slot already does, except how
many records there are and their sizes, which the device package and the
quick store already show roughly.

A locked device cannot read what came, so the locked home's count comes
from an unlocked device: "2 changes from your other devices". The device
keeps, beside its main vault's roster, `seen` (Unix seconds of its last
save of the main vault), `mine` (for each locked save since, the entry id
it will have and its record id; at most 512) and `news` (the last count it
was told). Its `device_hello` carries `seen` and `mine`; the unlocked host
answers with `news` beside `device_package` or `device_same`: the entries
not deleted whose last change is after `seen`, less those in `mine`
(`changed_since`), plus the pending saves (a member's edit, a locked
device's change to an existing login) saved after `seen` whose record is
not in `mine`. A deletion is not counted, nor a change in the same second
as `seen`. Saving the main vault (an unlock) moves `seen` to now and
clears `mine` and `news`.

**A change that joins the vault late.** A change can be made before
`seen` and reach the vault after it: a member's save, or a locked
device's, taken in by another device later; a change made on a device
that was away. By its time alone it would never be counted. So the device
also says what it has. While its main vault is open it keeps, beside
`seen`, `have` and `from`: a tag for each entry not deleted and each
pending save changed after `from`, eight hex characters of SHA-256 over
`<entry id>:<updated_at>` (a pending save: `p:<record>`); `from` is 30
days back, or the time of the oldest tag kept when there are more than
512 (the newest are kept, and none at that very second). A tag says
nothing of the entry to a device that does not hold it. The hello carries
them with `seen`, and the count is then: the entries not deleted changed
after `from` whose tag is not in `have`, less `mine`, plus the pending
saves likewise. A hello with no `from` is counted by `seen` as above.

**Never on two lines.** A save a locked device holds, its own or a copy
it carries for another device or a member, shows on its locked home as
unsynced. Each goes into `mine` when it is kept, so once another device
has taken it into the vault it is not also counted there among the
changes from the other devices.

**What the changes are.** With the count the unlocked host sends
`changes`: one note per change it counted, and one per login used on the
other devices since `seen` that did not change (`VaultContents.lastUsed`,
less `mine`). A note is the unsynced note of 6.7 (`{site, username, kind,
at}`, never a password), sealed to the locked device's quick key from its
`device_hello`; `kind` is `add`, `edit`, `passkey`, `file`, `review` (a
save waiting for review there) or `used`. At most 30 changes then 20 uses,
each newest first. The locked device keeps them beside its roster, for the
`seen` it said, replaces them with each message, and drops them with
`news`. The locked home lists them after one user check (one key
operation a note): what changed, then what was used there, leaving out
the logins this device used itself while locked (their notes are in its
own uses, opened under the same check). What a copy of the storage shows:
how many such notes there are, which the count already said. A change that
reached the device only through another locked device has no note of its
own: the inbox log is ciphertext. So a locked device tells the locked
devices it meets its quick key, `seen` and `mine` (at most 128 ids), each
passes that on to the unlocked device it next meets, and that one answers
with a count and notes for each of them too, sealed to the key asked for,
which the locked device carries back (APP-PROTOCOL.md "Changes by way of
a locked device"). The device in between learns the count and how many
notes there are, nothing in them. A list is taken for the `seen` it was made for, or, when it says when
each change was, for a later one, less what the device has seen since;
one that was carried only when it is newer (by the clock of the unlocked
device that made it) than the one kept. A device that has the vault
unlocked makes these lists for the vault's other devices on every change
and as it locks, and hands them over while locked (APP-PROTOCOL.md
"Lists kept for the other devices"): the count and the list reach a
locked device with no device unlocked, and it shows them after one user
check, with no unlock. A login used on a locked device is told to the
vault's other devices by that device itself, as a note sealed to each
one's quick key (APP-PROTOCOL.md "Uses told by a locked device"), so it
is listed there under "Used" with every device locked. The locked
home shows a line only when it has a list to open behind it: records
that came with no list (they are no change and no use, or no unlocked
device has listed them yet) show nothing, and the line comes with the
list. A list that says nothing changed since an earlier point than the
device last had the vault is taken as it is: nothing changed since.

### 6.27 One-device vaults

In the core and every app (Apple, Android, Windows and Linux): setup on
one device, the code and the key and their checks, opening with either,
Add device with the code or the key (to `[1, 2, 4]`, below), Make a new
code and key, the backup reminder and "Last backup", the one-device
wording of the locked home's hint and a locked Get's codes and CVVs,
Restore on a new device, Rename. Sources: `vulti-core/src/emergency.rs`
(`SPARE_ID`, `ONE_DEVICE_MEMBERS`, `share_for`, `restore_pair`),
`vault.rs` (`VaultPublic::restore`), `vulti-ffi/src/lib.rs`
(`SetupSession.oneDevice`, `spareKeyId`, `KeyShare.isOneDevice`,
`newKeysFinalize`, `restoreUnlock`); Apple `SetupHost.prepareAlone` and
`commit`, `OneDeviceKeys`, `BackupMark`, `RestoreOnNewDevice`. Tests:
`tests/emergency.rs`
`a_one_device_vault_opens_with_its_device_and_either_key`,
`a_one_device_vault_restores_on_a_new_device_from_a_backup_and_both_keys`,
`new_keys_on_one_device_replace_both_old_keys`,
`apple/Harness/OneDeviceTest.swift` (`--one-device`). App rules:
`docs/APP-PROTOCOL.md` "Setup on one device", "A one-device vault";
screens: `docs/APP-UI.md` "Adding a vault", "Locked home", "Opening with
the emergency key", "Settings".

A vault can be set up on one device, for someone who has only one. The
other two shares are two emergency keys (6.18), made at setup and not
optional: one **QR code under a passphrase** and one **picture**, always
one of each. The device and the code or the key open the whole vault; the device
alone is the quick tier, as in every vault. The keys hold no vault data,
only shares: the vault's contents live on the device and in the backups
the user exports. It is a way to start, not a lesser copy of the others:
Add device turns it into a two-device vault (6.21) at any time, and the app
asks for it at the end of setup and again until it is done.

Setup offers **3 devices** (first, chosen, "Recommended"), **2 devices**
and **1 device**. Three is the default.

- **The sharing.** Still 2-of-3, the same polynomial and threshold, over
  members 1, 4 and 5: the device, the QR code (4) and the picture key (5,
  `SPARE_ID`). Id 5 is a key in every way id 4 is: either one with the
  device opens the vault. Nothing else in the vault differs: `P`, `E`, the
  decoy vault, the roster (one device).
- **Setup is local.** There is no pairing and no network. The device runs
  three setup sessions in memory (ids 1, 4 and 5, `SetupSession.oneDevice`)
  with a fresh `setup_id` as context, hands each its dealings and shares,
  and finalizes all three; the threshold key must be the same in all three.
  It keeps share 1, creates the vault unlocked (as the host does in 6.3) and
  holds shares 4 and 5 in memory until the code and the key are shown and checked.
  A setup on one device has no threshold to protect at that moment: the
  device holds every share. That is the same as the setup host of any
  vault, which holds `e` (4.2), so it adds nothing. **[inferred]**
- **One QR code, one picture key.** There is no choice of form. Share 4 is
  made into the QR code, under a passphrase (6.18: at least 8 characters,
  typed twice, not the vault's name); share 5 into the picture key. The
  picture key is what the user opens the vault with, every day: chosen as
  an image (the saved picture, a screenshot of it or a photo of a print;
  6.18), and it must be kept off the device (a picture on the device makes the
  device alone the vault). The QR code is the backup, for a lost key: it is
  printed or kept elsewhere and scanned with the camera, and its passphrase
  means the paper alone, found next to the device, is not enough. Unlock
  asks for the key; the code is behind "Lost your key? Use your code".
- **The camera does not read the picture key.** Scan reads QR codes only
  and says "An emergency key picture can't be scanned. Choose the image
  instead." The key is always read from an image (6.18, "Reading").
  Two different forms also mean the code and the key cannot be lost the same way
  (a forgotten passphrase, a deleted photo library). The code or the key opens with
  the device; the ids only fix which form each share is drawn as.
- **Both keys must be kept.** Setup shows the QR code, then the picture key,
  then checks each: the saved key reads back, `share_for` matches it, and
  it combines with the device's share. A picture offered for the QR's check
  (or the other way round) is refused: "That's your picture key. Check your
  QR code here." **Nothing is saved until both checks pass**: with no other
  device, a vault saved before its code and key exist could never be opened again
  (the app closing, or locking, drops the shares in memory). Leaving the
  key screens leaves nothing behind, and the name stays free. So unlike
  6.21 there is no "key not checked" flag. Make a new code and key works the same
  way: the new share is saved only after the new code and key are checked, so
  the old code and key open the vault until then.
- **`share_for` matches the code or the key.** A QR code and a picture key carry no id
  (6.18). `share_for` checks `scalar · G` against the device's
  verification share for each key id it has (4, and 5 in a one-device
  vault) and returns the share with the id that matches; none is
  `EpochMismatch` as before. No format changes, and keys made before this
  read the same way. In a one-device vault the form tells the id too (QR
  4, picture 5); the check is still by `scalar · G`.
- **What opens it.** The device and the key (or, if it is lost, the code): a full unlock on the
  device alone, as in the recovery of 6.18, but it is the normal unlock
  here, not a recovery. The key's share stays in memory until the vault
  locks (it is needed for Add device and for making new keys); it is never
  saved. The key is not used up; the list's footer says "Opened with your
  key" with Add device, as after any unlock with a key (below). Both keys
  together, without
  the device, open nothing on their own: the vault's public part and its
  log are on the device (but see the backup, below). Get (the quick tier),
  Add while locked and the browser extension are unchanged; what was added
  while locked joins the vault at the next unlock with a key.
- **Making new keys** (Settings, Export emergency key; for when a key is
  lost or was seen). The device and the key in memory are the
  participants (`[1, k]`, `k` the key it was opened with) and deal to
  `[1, 4, 5]`: a reshare as in 6.8, run on this device alone. The epoch
  moves on and the old code and key stop working, the one in hand too. Then the
  same key screens and checks as at setup: a new QR code (with a passphrase,
  which may be the old one) and a new picture key. Cancelling before the
  commit changes nothing.
- **Add device** (the way up). It is Add device with the
  emergency key (6.18, APP-PROTOCOL.md "Add device with the emergency
  key"): participants the device and the key in memory (`[1, k]`, `k` 4 or
  5, sent to the new device as `key_id` when 5), and the new device takes
  2. It is one step to a two-device vault (6.21): the new set is
  `[1, 2, 4]`, and the new emergency key (4) is made in the host's memory
  and sent to the new device, so both show it, as a two-device setup ends
  (Save your emergency key, its check, and the "key not checked" flag on
  both until a check passes or "Saved on my other device"). The old code and key
  stop working. The key is never saved on either device.
- **Losing the device.** The device holds the only copy of the vault's
  log. The code and the key together are the threshold, so they can open the
  vault, but they store nothing: without a backup (6.17) there is nothing
  for them to open, and what changed after the last backup is gone. The
  user must export backups regularly. For this:
  - **Backups carry the vault's public part** (6.17): `P` and the wrapped
    vault secret, in the clear, before the sealed header.
  - **Restore on a new device.** With a backup and the code and the key, on a device
    with no slot for that name: the keys carry no id, so of the orders
    (4, 5) and (5, 4) the one whose Lagrange combination of the keys'
    points `s·G` is `P` is right (`restore_pair`); the same
    interpolation, as points, gives the device's verification share (1).
    `x` is never computed. The code and the key then make their partials
    for the wrapped vault secret (6.4), combine their shares of `k`, and
    open it; the AEAD on `m` is the last check (`VaultPublic::restore`,
    which rebuilds the entry and retire keys from `m`). Two keys of different epochs are not a pair and open nothing
    ("These keys weren't made together"); keys of another vault, or this
    vault's keys with another vault's backup: "This backup isn't from this
    vault". Then the
    header opens under the entry key as in any restore, and the device saves the
    vault as id 1 after a local reshare from `[4, 5]` to `[1, 4, 5]`:
    a new code and key, shown and checked as at setup; **nothing is saved
    until both are checked** (until then the backup and the old code and key can
    do it again). The old code and key stop working (for this device; see issue
    7). The decoy vault starts empty (the one the backup's log names, or
    a new one). The backup's files are restored once the vault is open.
    Any backup of the vault works with its code and key: `P` and `m`
    never change (6.8).
  - **Backup at setup.** After the code and key are checked, setup offers the
    first backup (empty but for the vault's public part, which is what a
    restore needs to start from).
  - **Reminders.** The device keeps, with the vault's state, when the last
    backup was saved and what the vault held then (its newest change and
    its number of entries, `backup` in the slot); the vault has changed
    since when either differs (an unlock that took in locked saves, any
    edit). Not now hides the line until the next unlock. The backup page shows "Last
    backup <date>" (or "No backup yet"). After an unlock, when the vault
    has changed since the last backup and that backup is more than 7 days
    old (or there is none), the list's top line asks for one. Saving a
    backup clears it. The keys never change this: they hold no data.
  - Restore needs the code and the key: the QR (with its passphrase) and the picture.
- **One-time codes and CVVs** (6.23, 6.24). There is no second device to
  send a piece to. A locked Get shows "Open the vault with your key to see
  it" in place of "On your other device"; the unlocked vault shows codes
  and CVVs as always. "Code on one device" works as in every vault.
- **A second device.** At the end of setup (after the backup), "Add a
  second device" offers Add device at once, or Not now. After that the ask
  is in the list's footer, where a linked vault says what it is linked to:
  every vault opened with a key (this one at every unlock, any other after
  a recovery, 6.18) shows "Opened with your key" and **Add device** there,
  always, with no Not now. The footer is for this alone; the backup and
  key-not-saved lines stay at the top of the list.
- **Rename** needs only this device: no QR; the vault goes into the new
  name's slot and the old slot goes, as the host's last steps of a rename
  (`RenameHost.alone`). In the decoy vault nothing is written. **Automatic sync** has nobody to sync
  with and starts nothing. **Sharing** (6.11) is unchanged.
- **Where.** Every app: Apple, Android, and Windows and Linux (8.6),
  where the picture key is chosen as an image file or dropped on the
  window.
- **Decoy.** The decoy vault of a one-device vault is one too: Unlock with
  a wrong name asks for a key as the real vault does, and any key that
  reads (any passphrase it opens under) opens the decoy, as in 6.18. Making
  new keys in the decoy shows a decoy QR (`decoy_emergency_key(epoch + 1,
  passphrase)`) and a decoy picture (`HiddenPicture.decoy()`), and
  the checks pass for keys that read back with that epoch; nothing is
  saved.

Limits:

- **The device and a key are the whole vault.** That is the threshold, as
  for one device and the key of any vault, but here the key is used every
  day, so it tends to live near the device. Someone who has the device, its
  passcode, and the QR code with its passphrase (or the picture key alone)
  has everything. The key screens say to keep the code and the key away from the
  device, and the picture somewhere other than the QR.
- **Both keys (and the QR's passphrase) and a backup are the whole
  vault**, with no device. Keep them in different places.
- **The picture key and the device are the whole vault**, with no
  passphrase, as for any picture key (6.18). It is the spare: keep it off
  the device and away from it.
- **Old keys still pair with each other.** Two keys of the same old epoch
  open any backup (issue 7: revocation reaches only shares that are
  checked against current verification shares, and the restore has none).
  After making new keys, destroy the old ones.
- **No device, no recent changes.** What changed after the last backup is
  gone if the device is lost.
- **Every full unlock costs a scan and, for a QR, a passphrase**, about a
  second of PBKDF2 (6.18) each time.

### 6.28 Use history, retired logins and other second factors

**Use history.** Each device writes, beside its Recent record, one record
of how often it used each entry: `vulti-uses-<device>`, sealed and saved
like any edited entry, kept out of `entries` (`VaultContents.usage`). Its
notes are `{"v":1,"since":<day>,"u":{<id>:[<last use, Unix seconds>,
<day>,<count>,...]}}`, days counted from 1970-01-01 UTC. A use is what
Recent counts (a detail opened, a Copy on a locked Get, a fill), at most
one an hour for an entry. Days older than 730 are dropped, and at most
20,000 day cells are kept, oldest first. `since` is the first day the
device counted. The device rewrites the record only from its own uses;
every device's records are merged when read (`entry_usage`): the total,
the last 90 days, a count for each of the last 12 months and each
device's share ("Used 23 times · mostly on iPhone", the device named when
it has more than half and the vault has more than one).

**Unused.** Password health marks a login **unused** when the vault has
counted uses for 180 days or more (its oldest `since`) and the login's
last use, change and creation are all more than 180 days ago. Health
lists such logins under "Not used in 6 months" with Retire; an unused
login is not "at risk" (it wants cleaning up, not a new password). At-risk
logins are ordered by their uses in the last 90 days, busiest first, so
a busy weak password comes before a forgotten one.

**Retired.** `Entry.retired_at` (Unix seconds; 0 or absent: not retired)
puts a login aside, by the user's choice, confirmed: it leaves the list,
Get, AutoFill, the quick store, Recent and health on every device, and
shows only under the list's **Retired** sort, where **Restore** sets it
back to 0. It is an edit like any other, so it syncs and wins by
`updated_at`. Nothing is deleted.

An agent may retire too. The Mac's MCP has `vulti_retire` for a login the
user allowed (not while that login's rotation is open). A member agent's
`vulti_retire` is a locked edit (`edit_of`) carrying `retired_at`: it never
retires anything itself. Reconcile holds it as a pending save marked
`retire` ("Asked to retire"), and only Retire there (an Update) sets the
login's `retired_at`, changing nothing else; Keep it rejects it. One for a
login already retired, or for no login, is dropped, and it is never kept
as a new login.

**Second factor.** `Entry.second_factor` (`{"method", "detail"}`, absent
when none) records how a site asks for a second factor when it is not a
code Vulti holds: `app`, `sms`, `email`, `key` or `other`, and where it
goes (a phone number or address as the site shows it). With one set,
health does not say "No one-time code". An agent may set it: the Mac's
MCP has `vulti_set_second_factor` for a login the user allowed, and a
member agent passes `second_factor` with `vulti_add` or `vulti_edit`; a
locked edit that names one replaces the login's when the owner keeps it
(none keeps the login's).

### 6.29 Labels

`Entry.label` (absent when empty) sorts a login under a label: a
built-in one or one of the user's own. The built-ins, in menu order:
`finance` (banks, cards, payments, crypto, tax), `work`, `home`
(utilities, internet, insurance, rent, home services), `health` (doctors,
pharmacy, fitness), `shopping`, `social` (social networks, messaging,
forums), `entertainment` (streaming, games, music), `travel` (airlines,
hotels, transport, maps), `government` (tax office, benefits, licences),
`education` (school, courses, learning) and `other` (looked at, fits
none). Empty means no label. A label is not a secret and changes
nothing a login does.

A label of the user's own is text, kept as typed once cleaned
(`clean_label`): control characters dropped, spaces trimmed and runs of
them made one, at most 24 characters (longer is refused). A built-in's key
or name in any case is that built-in's key ("Home" is `home`). Two own
labels that differ only in case are one label in menus and groups. The
menu (`label_menu`) is the built-ins but Other, then the vault's own
labels A to Z, then Other. The list's **Label** sort groups by it, in menu
order, with "No label" last.

The user sets it on the login (its detail or edit form). An agent may
label logins: the Mac's MCP has `vulti_set_label` for a login the user
allowed, and `vulti_list_logins` shows each login's label and filters by
one (`none`: not labelled). Agents may give a built-in label or one of
the user's own; it is cleaned as above. A member agent's `vulti_label` is
a locked edit (`edit_of`) naming only `label` in `changes` (6.20),
cleaned again on the owner's device. Reconcile applies a locked edit
whose other changes are already the login's at once, with no pending
save. One that changes more waits as usual, and Update brings its label.

### 6.30 A member asking for a code

A member's shared login whose code the owner keeps shows **Ask for code**
(the app, the browser extension's popup, and vulti-agent's
`vulti_need_code`). The ask goes to every owner device the member reaches,
and each of those passes it on to the owner's other devices, at once and
again when one connects while it is open, so whichever device the owner
picks up next has it. Each shows it first: "<member> asks for the 2FA code · site · username",
**Send code** or **Decline**. Send code takes one user check; a locked
device then needs a second of the owner's devices to approve too (it sends
its piece there, as for Show code), so the rule of 6.23 holds: a code
needs two of the owner's devices, or one unlocked one. The member gets, at once,
the current six-to-eight-digit code with the seconds it has left and the
next period's code, and picks the one still good when it is typed in
(an agent is told both); never the secret or a piece, kept in memory
until they expire.
Each code sent is in the activity log ("2FA code for site sent to
<member>"). Only shared logins with a code, only from current members; one
open ask per member and login, 10 an hour, 2 minutes each. Over the wire:
docs/APP-PROTOCOL.md "A member asking for a code".

### 6.31 SSH keys Vulti signs with

Status: the core, the Mac's agent and the Apple apps. Not built: Android,
Windows and Linux (10.6).

An SSH key pasted into an item (6.16) is stored text. This section is
about keys whose private half is never in the vault at all: `ssh` and
`git` ask Vulti for a signature, as they ask `ssh-agent`, and Vulti signs
after the user has seen what is being signed. There are two kinds, chosen
when the key is made; the item holds the public key and a `signer` field.

**A key in one device** (`signer` = `device:<id>`). A P-256 key made in
that device's Secure Enclave with user presence required, served as
`ecdsa-sha2-nistp256`. One user check per signature and no other device.
The vault holds only the public key; the key's handle stays in that
device's keychain, so the key is gone if the device is, and deleting the
item deletes it.

**A key two devices sign with** (`signer` = `two`, and a `key_id`). No
device ever holds it.

- **The signing root.** Beside its shares of `x` and `k` (5), each member
  holds a share of a third secret `r`, on Ed25519, 2 of 3 on the same ids
  (`KeyShare.sign`). It is dealt by the same DKG as the vault key at setup
  and reshared with it at every key change (6.8); a vault from before it
  gets one at its next key change, dealt by that change's participants
  under the context `"vulti/sign-root/v1"`, the vault's public key, the
  epoch and the participants. If any participant's app is too old to deal
  it, the new shares have no root and the next change tries again. The
  emergency key carries its share (6.18, versions 5 and 6); restoring a
  one-device vault with no device left drops the root.
- **A key** is the root moved by a public amount: for a random 16-byte
  `key_id`, `t = H("vulti/ssh-key/v1", R, key_id)` (SHA-512, each part
  length-prefixed, reduced mod the group order) and the key is
  `A = R + t·B`. A member's share of it is its share of `r` plus `t`. So
  making a key needs no other device and changes no share, any number of
  keys cost one reshare, and replacing a device keeps every key and ends
  the old device's share.
- **A signature** is FROST(Ed25519, SHA-512), RFC 9591, by two members:
  a plain Ed25519 signature under `A`, which any server accepts as
  `ssh-ed25519`. One round trip: the asking device commits and sends its
  commitment with the bytes; the other answers with its commitment and
  its signature share; the asker adds its own share, aggregates, and
  checks the signature before returning it. FROST's binding factors make
  it safe for the second signer to see the first's commitment. Nonces are
  made per signature, used once (the type moves them) and never stored.
- **What is signed.** Only two shapes, which the core parses
  (`ssh::Signable`): an SSH user-authentication request naming that key
  (RFC 4252, and OpenSSH's `publickey-hostbound-v00@openssh.com`, which
  also carries the server's key), and an `SSHSIG` blob (what `ssh-keygen
  -Y sign` and git make) with a namespace and a SHA-256 or SHA-512 hash.
  **Both devices parse the bytes they sign**, and each shows the user
  what they are ("Sign in as git", "Sign a git commit"), so a compromised
  asking device cannot get a signature over anything the other device did
  not show. Anything else is refused by both.
- **While locked.** A vault's slot is found only by its typed name (6.9),
  so a locked device cannot reach its key share. After each unlock of its
  main vault a device therefore keeps its share of `r` alone, sealed to
  its hardware device key under the label `"vulti/ssh-root/v1"`, beside
  the quick store (`ssh-root.bin`); one user check opens it. It holds no
  share of `x` or `k`: nothing in it unlocks the vault. This puts half of
  a signature at the quick tier's protection (the device and its user
  check, not the vault's name); a signature still takes two devices. A
  key change makes the kept share stale until that device's next unlock.
- **The other device** shows a sheet over any screen, locked or not:
  what is signed, the key, the asking program and device, then **Sign
  once**, **Allow for 15 minutes** or **Decline**. The first two take one
  user check. An allowance is for that key and that asking device; it
  keeps the opened share in memory, answers asks without a tap, shows a
  banner with **End**, and ends after 15 minutes, on End, when the app
  locks or leaves the screen. An ask lives 60 seconds; one is open per
  key. A phone answers only while Vulti is in front (no push).

**The agent** (Mac). Settings, SSH agent, off by default, serves a Unix
socket in the app's support folder (mode 0600; a peer of another account
is refused). `ssh` reaches it through `IdentityAgent`; Vulti does not edit
`~/.ssh/config`. It answers two requests of the agent protocol: the list
of keys (11), with no prompt, from `ssh-keys.json` beside the store,
which holds public keys only and is rewritten at each unlock of the main
vault (a pasted key and another device's key are not in it); and a
request to sign (13), after one user check on the Mac that names the key,
the use and the calling program. Everything else is refused. With the
setting on, Vulti stays in the menu bar after its window closes and opens
at login; the vault still locks when the window closes.

Ed25519 and P-256 here are not post-quantum (docs/PQ-HYBRID.md 3.3).

Sources: `crates/vulti-core/src/frost.rs`, `ssh.rs`, `sharing.rs`,
`emergency.rs`; `crates/vulti-ffi/src/lib.rs` (`SshShare`,
`SshSignSession`); `apple/Shared/Core/SshAgent.swift`, `SshAsks.swift`,
`QuickTier.swift`; `apple/Mac/SshAgentService.swift`. Tests:
`crates/vulti-core/tests/frost.rs`, `ssh.rs` unit tests,
`crates/vulti-ffi/src/ssh_tests.rs`, `apple/Harness/SshAgentTest.swift`
(the real `ssh-add`, `ssh-keygen` and `sshd`). Over the wire:
docs/APP-PROTOCOL.md "SSH asks".

## 7. Data formats and storage

All serialised objects are JSON via serde unless stated.

| Object | Contents | Secret | Where it lives | May be synced |
|---|---|---|---|---|
| `KeyShare` | id, share scalar, share of `k`, public shares | Yes | Inside the vault's slot (6.9) on each device, the previous share beside it while one is kept (6.8); the emergency share offline (6.18) | No |
| Emergency key (QR) | `VULTIK1:` + hex of version, iterations, salt, nonce, sealed (epoch, share 4 scalar, share of `k`), tag (6.18) | Yes, under its passphrase | Offline: a printout or a picture, never on a device by design | No |
| Emergency key (picture) | A picture with a 16-byte key `K` and a check hidden in its luminance; the share it opens is sealed under `K` on the devices (6.18) | Yes, and in the clear to anyone who reads it | Offline, never on a vault device | No |
| `PublicShares` | epoch, threshold, `P`, verification shares | No | Any | Yes |
| `Vault` (`VaultPublic`) | `(E, ek)`, wrapped `m`, retire public keys (PQ-HYBRID 5.2) | No | Any; created once, copied to all devices | Yes |
| `VaultLog` | record id → sealed record (hex); record id → the batch that retires it; batches of record ids signed with ECDSA P-384 and ML-DSA-65 | No (ciphertext only) | Plain file | Yes, via summary/delta |
| Sealed record | `0x03 || R (49) || ML-KEM ciphertext (1088) || ChaCha20-Poly1305 ciphertext` of the entry JSON (6.1) | No | In the vault log | Yes |
| Entry JSON (inside a record) | id, host, username, password, notes, quick, created_at, updated_at, deleted, for a file `file` = {label, name, mime, size, blob, key}, for an item `item` = {kind, title, fields: {key: value}, a note's folder when set}, optionally `login_url` (6.20) | Yes | Only inside a sealed record, or in memory while unlocked | Only as ciphertext |
| Blob | `nonce (24) || XChaCha20-Poly1305 ciphertext` of one file | No without its entry (the owner's unlocked session, or a member the file is shared with, 6.11) | One file per blob, named by blob id, in a directory shared by the device's vaults | Yes, by blob id over the link |
| `ActivityBox` | magic `VAB3`, decoy entry key, salt, 64 marks, 128 cells of two hybrid-sealed halves (6.19); always 364,261 bytes | No without the vault key | Plain file beside the main vault's files (iPhone: in the App Group container) | No |
| Activity record | an entry (id `vulti-activity-<device>`) whose notes hold the newest events, padded to one length | Yes | Inside a sealed record in the vault log | Only as ciphertext |
| `QuickStore` | tag (hex) → nonce‖ciphertext (hex), for host slots, name slots and decoys alike | No without the device key | Plain file on one device (iPhone: in the App Group container shared with AutoFill) | No |
| Offer / QR | see 6.2 | The QR secret is meant to be seen only by the scanning device | Screen | n/a |
| Dealing | dealer id, commitments, optional proof | No | Transient | Broadcast |
| Private DKG/reshare share | one scalar, and a share of `k` | Yes | Transient, inside a session | Only to its recipient |
| Partial unlock | id, epoch, point, proof; sent with the member's share of `k` | Lets the holder of another valid partial decrypt (issue 3) | Transient, inside a session | Only to the requester |
| Roster | id → identity key | No | Inside the vault's slot; a copy of the main vault's beside the main vault's files, for automatic sync while locked | Sent by the setup host; replaced by Add device |
| Backup file | `VULTIBAK`, version, header length; the vault's public part; header sealed to the entry key with the author tag (public vault, log, blob list); the blobs (6.17) | No without `m` | Wherever the user saves it | n/a (restored into the same vault through the sync path) |
| CSV export | Title, URL, Username, Password, Notes, OTPAuth | **Yes, plain text** | Wherever the user saves it | n/a |

Entry ids are chosen by the app; the dev host uses 16 random bytes as hex.
`created_at` and `updated_at` are Unix seconds from the device clock.
`created_at` is set once by the device that creates the entry and carried
through edits; a record without it reads as 0.

## 8. Platform integration

### 8.1 Key interfaces the apps must implement

Defined in `crates/vulti-ffi/src/lib.rs` (with core equivalents in
`quick.rs` and `pairing.rs`).

| Interface | Methods | Required behaviour (from the code comments) | Intended implementation |
|---|---|---|---|
| `DeviceKeyProvider` | `ecdh(peer X9.63) -> 32 bytes` | P-256 key agreement key that never leaves hardware and needs biometrics or the device passcode. Returns the raw x-coordinate, no KDF. One approval covers several operations (a rebuild needs one per site name), so one site per approval is kept by the app (10.1). | Apple: `SecureEnclave.P256.KeyAgreement.PrivateKey` with `.userPresence`, used under one authenticated `LAContext` per action. Android: Keystore key usable for 15 s after an approval (StrongBox for the vault slots, the TEE for the quick store). |
| `IdentityKeyProvider` | `public_key() -> X9.63`, `sign(message) -> DER`, `pq_seed() -> 32 bytes` | ECDSA P-256 over SHA-256, and the seed of the ML-DSA-65 key the core signs with beside it (PQ-HYBRID 3.2). Does not require biometrics per use; the app asks for approval before answering a session. | Apple: `SecureEnclave.P256.Signing.PrivateKey`, the seed in the keychain. Android: Keystore EC key, the seed wrapped by a Keystore AES key. |

Both smoke tests implement these with software keys (CryptoKit in Swift,
`java.security` in Kotlin) and check that the core accepts their outputs.

What the apps implement:

| | Apple (`apple/Shared/Core/DeviceKeys.swift`, `Storage.swift`) | Android (`android/.../app/Keys.kt`) |
|---|---|---|
| Device key | Secure Enclave key-agreement key, access control `privateKeyUsage + userPresence` (biometrics or passcode). Only its encrypted handle is stored, in the keychain; on the iPhone in a keychain group shared with the AutoFill extension. | Two AndroidKeyStore `PURPOSE_AGREE_KEY` keys, each usable for 15 s after a strong biometric or the device credential: the **slot key** (`vulti-quick`, StrongBox with TEE fallback) finds the vault slots; the **quick key** (`vulti-quick-tee`, TEE) seals the quick tier (stores, share and device packages, unsynced notes), about ten times faster, so a rebuild or share of hundreds of sites fits one approval. |
| Identity key | Secure Enclave signing key, no user check per use. | AndroidKeyStore signing key, StrongBox with TEE fallback, no user authentication. |
| Fallback | If a Secure Enclave key cannot be created, a software key is stored in the keychain, and Settings shows "Software". The user check is then enforced by the app only. | None: the quick key cannot be created without a secure lock screen. |

The Android keystore code has run on a Pixel with StrongBox (section 11).
That the Secure Enclave returns exactly the raw x-coordinate the core expects
has been checked with CryptoKit software keys in the smoke test and the
harness; this document's author has not seen it checked on Apple hardware.
**[unverified]**

Windows and Linux are in 8.6.

### 8.2 Binding surface (UniFFI)

Defined in `crates/vulti-ffi/src/lib.rs` (password health in `health.rs`),
which is the authoritative list. By area:

- **Objects**: `KeyShare`, `SetupSession` (with `twoDevices`),
  `ReshareSession`, `Vault`, `UnlockedVault`, `VaultLog`, `VaultSlot`,
  `QuickStore`, `SessionInitiator`, `SessionResponder`, `SecureSession`,
  `EmergencyKey`, `HiddenPicture`, `ActivityBox`.
- **Setup, unlock, reshare, sessions**: `create_vault_unlocked`,
  `reshare_finalize`, `read_offer`, `roster_fingerprint`, `qr_with_vault`,
  `split_qr`.
- **Vaults on a device and the decoy**: `normalize_vault_name`,
  `default_vault_name`, `decoy_vault_slot`, `decoy_entry`, `device_entry`,
  `recent_entry`.
- **Quick tier and logins**: `normalize_host`, `with_password_history`,
  `normalize_login_url`, `open_site_url`, `parse_otpauth`,
  `totp_from_secret`, `totp_code`, `default_password_style`,
  `generate_password`, `password_bits`, `password_strength`.
- **Passkeys**: `passkey_create`, `passkey_register`, `passkey_assert`,
  `passkey_identities`, `passkey_client_data_json`, `passkey_aaguid`,
  `base64url`.
- **Files and items**: `seal_file`, `open_file`, `file_blob_id`,
  `is_file_blob_id`, `max_file_size`, `max_blob_size`, `item_kinds`,
  `item_title`, `item_search_text`, `wifi_qr`.
- **Sharing and device packages**: `shared_entry`, `share_kinds`,
  `shareable_kinds`, `shared_logins`, `shared_blobs`,
  `shared_digest`, `accepted_entry_id`, `seal_share_package`,
  `open_share_package`, `seal_device_package`, `open_device_package`.
- **Emergency key**: `emergency_device_id`, `emergency_members`,
  `min_passphrase_length`, `emergency_finalize`, `seal_emergency_key`,
  `decoy_emergency_key`, `emergency_decoy_sealed`, `is_emergency_key`.
- **Activity**: `activity_event`, `activity_line`, `activity_max_shown`,
  `activity_box_size`, `activity_box_cells`.
- **Backup and CSV**: `backup_preamble_length`, `backup_header_length`,
  `logins_csv`.
- **Password health**: `password_health`, `breach_prefixes`,
  `change_password_url`, `health_old_after_days`.
- **Records and enums** carry the data of the above (`Entry`, `FileRef`,
  `Item`, `Credential`, `FoundLogin`, `VaultContents`, `PendingSave`,
  `SharedState`, `SharedMember`, `DecoyState`, `ActivityEvent`, ...);
  `SaveResolution`, `SessionPurpose` (Pair, Unlock, Reshare, Share, Sync)
  and `TotpAlgorithm` are enums.
- **Callback interfaces**: `DeviceKeyProvider`, `IdentityKeyProvider`
  (8.1).
- **Errors**: `VultiError` with cases `Malformed`, `NotEnoughDevices`,
  `BadPeer`, `DeviceKey`, `UnknownDevice`, `HandshakeFailed`, `StaleShare`,
  `NotFound`, `Other`.

The generated Swift and Kotlin files in `bindings/` must come from the same
build as the native library an app links (`bindings/ios/VultiFFI.xcframework`,
`bindings/android/jniLibs`, neither of which is in git). A mismatch stops the
app at startup with a UniFFI checksum error. After any change to
`vulti-ffi`, run `scripts/build-bindings.sh`, `scripts/build-ios.sh` and
`scripts/build-android.sh`.

The bindings hide everything else: threshold, member ids and protocol objects
are fixed or opaque. `QuickStore.get` and `QuickStore.find` clone the store before calling the key,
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
  per tab and shows a "+" badge. The browser drops a tab's badge when the
  tab loads a page, so the content script tells the worker of each page
  load ("page") and the worker puts the "+" back while the tab stays on
  that site (any of its hosts: signing in often moves from one to another);
  it is saved for the host it was typed on. The 5 minutes start again each
  time the popup offers the login, so one shown with Save can be saved.
  Saving needs a click in the popup. A form
  sent with a password Vulti put into that tab (a Get, or a new password
  after the popup's Edit or Add) is not offered: the worker keeps the
  SHA-256 of each such password with its site in `chrome.storage.session`
  (the newest five per tab, for the same 5 minutes) and drops a match. The popup
  also has a manual "Add login" form.
- Messages other than "submitted", "page" and "agent-check" (which carry
  nothing from Vulti back to the page) are accepted only from the extension's own
  popup page.

### 8.4 Native messaging protocol, the Mac app and the dev host

Sources: `apple/Shared/Core/BrowserBridge.swift`, `apple/Mac/BrowserService.swift`,
`apple/NativeHost/main.swift`, `crates/vulti-host/src/main.rs`. Framing:
4-byte native-endian length, then UTF-8 JSON, 1 MiB maximum.

| Request | Reply |
|---|---|
| `{"type":"status"}` | Mac app: `{"ok":true}`. Dev host: `{"ok":true,"dev":true}`; the popup warns when `dev` is set |
| `{"type":"query","host":H}` | `{"ok":true,"credentials":[{username,password,totp?}...]}`. `totp`, for a login with a one-time code kept on one device, or any code while the vault is unlocked there (6.23): `{"code","remaining"}`, the current code and its whole seconds left, worked out by the app (Mac app and desktop app; the dev host sends none). The secret never leaves the app. A member's shared login whose code the owner keeps has `"ownerCode":true` and no `totp` (see `code-ask`). A login whose code needs two devices has no `totp` but `"codeElsewhere":true`: its piece goes to the vault's other devices (6.23) when the extension fills that login (`used`), not at the query, so a Get on a site with several logins sends no code until one is picked. The app keeps the query's pieces in memory for 60 seconds for that |
| `{"type":"find","query":Q}` | `{"ok":true,"logins":[{site,username,password,shared?}...]}`: the popup's search field, for anything the user typed ("github", "bank.com"). The locked home's Get (`find`: a bare name finds every site of that name), after one user check ("Get Q"), logins only (no files, cards or items) and never a code. The extension shows them in the popup with Copy and never fills them into a page, since they may be another site's; its Edit of one sends `edit`, and its Save 2FA code `add-code`, with that login's own `site` as H. Mac app and desktop app; the dev host and an older app answer `unrecognised request`. |
| `{"type":"save","host":H,"username":U,"password":P}`, optionally `"url":PAGE` | Mac app: `{"ok":true,"locked":Bool}`, where `locked` says it was a locked save. Dev host: `{"ok":true}` |
| `{"type":"edit","host":H,"username":U,"new_username":N,"password":P}` | The login on H named U gets username N and password P, its notes and code kept, after one user check ("Save H"); no form. Unlocked: the vault's login changes. Locked: a locked Edit (the quick store has it at once; the vault at the next unlock). `{"ok":true,"locked":Bool}`, or an error ("Cancelled", or the login is gone). Optional `"new_host":S` (the popup's Site field was changed): unlocked, the login moves to site S and the answer carries `"site":S`; locked, "Unlock Vulti to change a login's site." and nothing changes; S not a site, "Not a site". An older app ignores it and answers without `site`, which the extension reports. Not on the dev host |
| `{"type":"add-code","host":H,"username":U,"images":[PNG...],"text":T}` | Save 2FA code (Mac app and desktop app). `text`, when set, is what the user typed: an `otpauth://` link or a setup key (spaces and dashes dropped, base32, named after H's site). Otherwise `images` are base64 PNGs the extension cut from the visible tab, likeliest QR first (at most 8, read in order); the first QR holding an `otpauth://` link is used. The code goes on H's login named U (empty: H's only login) after one user check ("Save H"), like `edit`; the login's "Code on one device" stays as it was. Unlocked: the vault's login changes, the app comes forward on its page, and it sends its piece of the new code as `code_piece` (6.23), so the vault's other devices show "site · username · 2FA". Locked: a locked Edit, and no code here until the next unlock (its pieces need the vault). `{"ok":true,"locked":Bool,"username":U}`; several logins and no U: `{"ok":false,"error":"pick","usernames":[...]}`; no QR or key: `{"ok":false,"error":"no-code"}`. The secret never comes back to the browser. Not on the dev host |
| `{"type":"generate"}` | `{"ok":true,"password":P}`: a new password from the forms' Generate, with its kept options. No user check: nothing of the vault goes out. Not on the dev host |
| `{"type":"used","host":H,"username":U}` | `{"ok":true}`. A login the extension got and filled, noted for Recent as a Copy from a locked Get is (APP-UI.md "Locked home"). The Mac app also sends that login's held code piece (`query`) to the vault's other devices. Not on the dev host |
| `{"type":"cards","host":H}` | Fill card (6.24; Mac app and desktop app): unlocked only, after one user check ("Fill a card on H"), `{"ok":true,"cards":[{title,holder,number,expiry,cvv}...]}`, the open vault's live card items with a number (digits only), never the PIN; none: `[]`. Locked: `{"ok":false,"error":"locked"}`: no device holds a whole card then. The extension offers **Fill card** when the page has a card number field (autocomplete `cc-number`, or an unmistakable name), fills number, expiry (whole, or month and year), CVV and cardholder in the frames of the tab's own site, and keeps the cards in the open popup only. Not on the dev host |
| `{"type":"code-ask","host":H,"username":U}` | A member's shared login whose code the owner keeps (`"ownerCode":true` in `query`'s credential, 6.30): the app asks the owner's devices, `{"ok":true,"id":I}`; `{"ok":false,"error"}` when it is not such a login |
| `{"type":"code-ask-status","id":I}` | `{"ok":true,"state":"asking"\|"given"\|"declined"\|"ended","code"?,"remaining"?}`: `code` and its whole seconds left once given, while it lasts; `ended` when no answer came in 2 minutes or the code ran out. Never starts the app |
| `{"type":"agent-fill","host":H}` | Mac and desktop apps: `{"ok":true,"fill":{rotation,form,username,current,new,code?}}` while an agent's rotation is armed for H's site, else `"fill":null` (6.22). The helpers do not start the app for it. Others: an error |
| `{"type":"agent-filled","rotation":R,"filled":{username,current_password,new_password_fields,code}}` | Mac and desktop apps: `{"ok":true}`; which fields the extension filled, no values (6.22) |
| any error | `{"ok":false,"error":"..."}` |

**The Mac app** is the product host. On every launch it writes Chrome's
native-messaging manifest for `com.vulti.host`, pointing at the helper
`vulti-native-host` inside its bundle and allowing only the extension id
fixed by the `key` in `extension/manifest.json`. Chrome starts the helper,
which relays each frame to the app over a Unix socket (`browser.sock` in the
app's Application Support directory, mode 0600) and starts the app if needed.
The app accepts a connection only if the peer process is validly signed, is
the helper at its bundled path and, when the app is signed by a team, has the
same team and the helper's identifier (`PeerCheck`). `query` runs the Get
flow for exactly that host (one approval, `QuickStore.get`, never a name
lookup). `save` brings the app forward and opens the Add form prefilled; the
reply comes when the user saves or closes it. If the Mac is unlocked the save
is an authenticated entry, otherwise a locked save. `url` is sent only with
a login the extension captured: the page its form was submitted on, without
query or fragment. The Mac app puts it in the form's Login page field
(6.20); the dev host and the desktop app ignore it.

The dev host is not the product. Its device key is a hex file
(`~/.vulti-dev/device.key`, mode 0600) with no approval and no hardware. It
creates a vault by running the DKG locally and discarding the shares, so its
vault can be written to but never unlocked. On `save` it normalises the host,
seals a new entry with `quick = true` into `log.json`, and upserts the login
into `quick.json` (host slot and name slot). `scripts/install-dev-host.sh`
registers it for Chrome on macOS only, under the same name `com.vulti.host`;
the Mac app's registration replaces it.

### 8.5 Platform reach of fill and save

The "Extension possible" column is general platform knowledge, not checked
against each browser. **[unverified]**

| Browser and OS | Extension possible | Route for fill/save |
|---|---|---|
| Chrome, Brave, Edge, Chromium, Vivaldi, Arc on macOS | Yes | This extension + native messaging to the Mac app (a manifest in each browser's `NativeMessagingHosts`, written when its profile folder exists; Chrome's always) |
| Safari on macOS | Yes | This extension, wrapped as a Safari web extension in Vulti.app (`VultiSafari.appex`, `apple/SafariExtension/`); its handler relays each native message to the app over `safari.sock` in the App Group container, which the app answers only for that extension's signature |
| Safari on iOS | Yes | Same, wrapped by Xcode, talking to the iPhone app |
| Chrome on iOS | No extensions | iOS system AutoFill credential provider in the iPhone app |
| Chrome on Android | No extensions | Android autofill service in the Android app |
| Chrome, Edge, Brave, Chromium on Windows | Yes | This extension + native messaging to the desktop app (8.6) |
| Chrome, Brave, Chromium, Edge on Linux | Yes | Same; Flatpak browsers only after a `flatpak override` the user runs (8.6) |
| Firefox 128+ on macOS, Windows, Linux | Yes | The same extension, built for Firefox by `scripts/build-extension.sh` (`background.scripts`, add-on id `vulti@vulti.app`), with its own host manifest (`allowed_extensions`): macOS `~/Library/Application Support/Mozilla/NativeMessagingHosts`, Windows `HKCU\Software\Mozilla\NativeMessagingHosts\com.vulti.host`, Linux `~/.mozilla/native-messaging-hosts`, written only when `~/.mozilla` already exists. Snap and Flatpak Firefox: not supported (8.6) |

What is built: the Chrome-on-macOS route (8.4), the Chromium-family routes on
Windows and Linux (8.6, compiled and tested on macOS only), the Firefox route
on all three (not run in a real Firefox; the browser checks the add-on
id, the relay ignores its arguments, as with Chrome's origin), the iOS and
macOS AutoFill credential providers (system AutoFill, which Safari uses) and
the Android autofill service, and the Safari web extension on macOS (built
and signed; not yet run in Safari). Whether `background.js` runs unchanged
in Safari (it uses the `chrome.*` namespace, `chrome.storage.session` and
`sendNativeMessage` with a host name, which Safari routes to the containing
app's handler whatever the name) has not been checked. An agent's fill is
never answered through Safari: its handler is not a process a browser
started. The Safari row on iOS is not built. **[unverified]**

The Mac app carries the extension for the other browsers too, so nothing
is downloaded: it writes it at each launch to
`~/Library/Application Support/Vulti/Vulti Extension` (Chromium browsers
load it with Developer mode, Load unpacked; the manifest `key` keeps the
id the host manifests allow) and `Vulti Extension (Firefox)` (a temporary
add-on in Firefox until a signed build exists).

**iOS AutoFill** (`apple/AutoFill/`). Fill is Face ID, then one exact lookup
for the site the system reports. Save needs iOS 26.2 or later and is a locked
save queued for the app. The extension shares the quick store (App Group
`group.org.vulti.shared`) and the device key (a shared keychain group) with
the app. The key share stays in the app's own keychain group, so the
extension cannot take part in an unlock.

**Android autofill** (`android/.../app/Autofill.kt`, `FillActivity.kt`,
`engine/AutofillPolicy.kt`). Fill is offered only to the browsers listed in
`AutofillPolicy.browsers`, and only when the installed package's signing
certificate matches `res/raw/privileged_browsers.json` (the passkey check;
another app installed under a browser's name is treated as any app), on https pages (http for localhost only), for the
web domain the browser reports for the top document: one approval, one exact
lookup. Native apps are neither filled nor saved, because there is no
verified mapping from package to site. Save opens the app's Add form
prefilled; the password stays in the app process and the Intent carries only
a one-time token.

**The share sheet** (iPhone: `apple/ShareAction/`, target `VultiShare`;
Android: `android/.../app/ShareActivity.kt`). Not on the Mac. From a
browser, or any app sharing a web address, the user picks Vulti. It shows
the page's site and two choices:

- **Get** is the Get flow for that site, as AutoFill and the autofill
  service run it: the rate limit first, one user check, one quick-store
  lookup (on the iPhone `QuickTier.fill`, on Android `QuickTier.lookup`),
  recorded as a fill (6.19). The login is not filled anywhere; it is shown
  with Copy for the username, the password and the current one-time code.
  Every copy is made as the app copies a secret: on the iPhone local only
  (no Universal Clipboard) and gone after 60 seconds, on Android marked
  sensitive and cleared after 60 seconds.
- **New login** is the Add form with the site and, as the login page, the
  shared address through `normalize_login_url` (6.20). On the iPhone it is
  the extension's locked Add form (the one AutoFill Save uses), so it is a
  locked save queued for the app, recorded as a locked Add; the saved login
  is then shown once to copy from. On Android it opens the app's Add form
  the way an autofill save does (a one-time token in the Intent): a normal
  save if the vault is unlocked, a locked Add otherwise.

The iPhone extension is offered for exactly one web address (activation
rule `NSExtensionActivationSupportsWebURLWithMaxCount` 1) and reads only
that address. It has the App Group and the shared keychain group the
AutoFill extension has, and no more: it cannot take part in an unlock. The
Android activity takes `ACTION_SEND` of `text/plain`, uses the first https
or http address in the text and ignores the rest; it sets `FLAG_SECURE`.
Neither has been run from a real share sheet. **[unverified]**

### 8.6 Windows and Linux (the desktop app)

Sources: `desktop/` (`README.md` there), the OS layer in
`desktop/src/main/kotlin/com/vulti/desktop/platform/` behind `Platform.kt`,
the relay in `crates/vulti-relay`. The protocol engine is
`android/vault/src/main/java/com/vulti/engine/`, compiled into the desktop app
unchanged.

| | Windows 10 1803+ / 11 (x64) | Linux (x64, arm64; glibc 2.28+) |
|---|---|---|
| Device key | ECDH P-256 in the TPM (Microsoft Platform Crypto Provider, NCrypt; raw secret via `BCRYPT_KDF_RAW_SECRET`, byte-reversed). Fallback: Microsoft Software Key Storage Provider (DPAPI at rest), Settings "Software (system keyring)". | ECDH P-256 child key in the TPM (tpm2-tss ESAPI, `Esys_ECDH_ZGen`) when `/dev/tpmrm0` is usable by the account. Fallback: a software key in the Secret Service (GNOME Keyring, KWallet). Neither: no setup, with "Vulti needs a TPM or a system keyring (GNOME Keyring, KWallet)". |
| Identity key | ECDSA P-256 in the same provider, no user check. | TPM ECDSA P-256, else the same keyring. |
| User check | Windows Hello / PIN (WinRT `UserConsentVerifier` with the app window's handle). | polkit action `org.vulti.desktop.verify` (`auth_self`, asked every time) via `pkcheck`; the system dialog cannot show the reason, so the window shows it. |
| Key window | Enforced in code: one successful check allows exactly one 15 s window, opened at once; outside it `ecdh` fails; a session lock closes it. | Same. |
| Small secrets | DPAPI files (current user). | Secret Service, else 0600 files. |
| Lock | Screen lock, console disconnect, logoff (WTS notifications) and sleep. | logind `Lock`, `PrepareForSleep`, the session going inactive, and the screensaver's `ActiveChanged`. |
| Browser host | `com.vulti.host` manifest in `%LOCALAPPDATA%\Vulti`, registered under HKCU for Chrome, Edge, Brave and Chromium, and for Firefox under `HKCU\Software\Mozilla` (its own manifest, `allowed_extensions`). The relay reaches the app over AF_UNIX at `%LOCALAPPDATA%\Vulti\browser.sock`. | Manifests in each installed browser's `NativeMessagingHosts` folder. The relay reaches the app at `$XDG_RUNTIME_DIR/vulti/browser.sock`; the app accepts only a peer with the same uid that is the bundled relay (`SO_PEERCRED`, `/proc/<pid>/exe`). |
| Accounts on this computer | `C:\Users\Public\Vulti`. Accounts may list and create; only in `inbox/<mark>/` and `shares/<uid>/` may the folder's creator delete others' files. Owners are compared by SID within this computer's prefix. | `/var/lib/vulti/shared` (made 1777 by the package), folders 0777, files 0644, owners by uid, as on the Mac. |
| Camera (Scan) | Media Foundation source reader on the first video-capture device, RGB32 through the reader's video processing; none when the camera privacy setting blocks desktop apps. | V4L2 mmap streaming on the first capture device giving YUYV or MJPEG, about 640x480; needs access to `/dev/video*`. Without a camera, Scan takes a picture or the clipboard. |
| Data | `%LOCALAPPDATA%\Vulti` (the app installs to `%LOCALAPPDATA%\Programs\Vulti`). | `$XDG_DATA_HOME/vulti`, 0700. |

What this means for 10.1: on these systems the user check and the key
window are kept by the app only, as with the Apple software fallback. Nothing
found lets a desktop process make the TPM itself require Windows Hello or
polkit for an ECDH key. The TPM makes the key impossible to copy off the
computer, and that is all. The browser relay on Windows has no peer check:
Java's AF_UNIX gives no handle to ask who connected, so only the per-user
folder's permissions protect the socket. **[unverified]** Every native call
in the Windows and Linux layers has been compiled but not run on those
systems. `desktop/PLATFORM-TESTING.md` is the checklist for real machines.

## 9. Main design decisions

| Decision | Reason |
|---|---|
| Threshold ECDH for the vault, not threshold signing (DKLS, EdDSA or Schnorr as in Vultisig). | A vault needs decryption, not signatures. With threshold ECDH, two devices produce `x·R` and the secret `x` is never reconstructed (`unlock.rs`). Threshold signing (FROST) is used only where a signature is the point: SSH keys two devices sign with (6.31). |
| One signing root per vault, SSH keys derived from it by a public tweak. | A share set per key would add a dealing per key to every key change and a share per key to the emergency code. With one root, a key costs nothing to make and one reshare covers them all (`frost.rs`). |
| Hybrid post-quantum keys: P-384 with ML-KEM-768 or ML-DSA-65 for everything the core holds in software; P-256 only for the hardware identity and device keys. | An attacker must break both halves. P-256 is the only curve the Secure Enclave, StrongBox and TPMs support, so the hardware keys stay on it; the identity key is paired with ML-DSA. The device key has no post-quantum half (`docs/PQ-HYBRID.md` 3.3, 4.1). |
| Core in Rust. | One implementation serves Swift, Kotlin and the dev host. |
| Two-level key hierarchy: threshold key wraps the entry key; entries are sealed to the entry public key. | Lets a locked device add entries with public material only; one threshold unlock per session opens everything (`vault.rs`). |
| Removals from the vault log must be signed by the retire key, which only an unlocked session has. | So a single device can add records but cannot remove records on other devices (`sync.rs`). |
| A login saved while locked is a proposal. New site and username: it becomes an entry at the next unlock. Existing login: it is a pending save the user must accept. | Only records authenticated by an unlocked session can edit or delete, so one device on its own cannot change or remove what is in the vault (section 6.6). |
| Setup shows nothing to confirm (app protocol v2). | Fewest steps; a new vault is assumed to be set up in private (`docs/APP-PROTOCOL.md`). The cost is issue 19. |
| An unlock unlocks both devices and links them for live sync; any device can host the QR. | So both lists are the same without a separate sync step (`docs/APP-PROTOCOL.md`). |
| The setup host opens the new vault at once, without a second device. | It holds `e` at that moment anyway (`VaultPublic::create`). |
| Name slots: a bare site name typed on the device finds the logins of every site with that name. Fill never uses them. | People type `github`, not `github.com`. A separate slot keeps the lookup blind and at one key operation. A web page must only ever get its own site's logins (`quick.rs` `find`). |

## 10. Limitations

### 10.1 "One site per approval" is enforced by the app, not the hardware

Rebuilding the quick store after an unlock needs about two device-key
operations per site, and a locked Add needs two. So on every platform one
approval has to cover several key operations:

- **Apple.** The operations of one action run under one authenticated
  `LAContext` (`DeviceKeys.swift`, `QuickTier.swift`). Get, Fill and locked
  Add invalidate it when they finish; an unlocked session keeps one for its
  rebuilds until it locks.
- **Android.** The keystore lets the key be used for 15 s after an
  authentication. `QuickTier` in the app counts operations: one per Get, two
  per locked Add, and rebuilds only inside that window (`Quick.kt`,
  `android/README.md`).
- **Windows and Linux.** One user check opens one 15 s window for the key,
  kept by the app (8.6); the hardware does not check it.

One site per approval is therefore a rule the app keeps. Code running inside
the app at the moment the user approves (or, on Android, within 15 s of it)
could ask for more than one site. A stolen store file or a stolen locked
device still gets nothing. How the Secure Enclave and StrongBox behave here
is taken from the code and the READMEs; this document's author has not
checked it on a device. **[unverified]**

A bare-name lookup is one key operation but can return several sites'
logins, so the unit on the device's own home screen is one name per approval
(section 3).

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

The protocol code (DKG, reshare, threshold unlock, handshake, sync, the
hybrid seal) is original work on standard primitives (P-256, P-384,
ML-KEM-768, ML-DSA-65, SHA-256, HKDF, ChaCha20-Poly1305,
XChaCha20-Poly1305, ECDSA, RFC 9380 hash-to-curve) and has not been
independently audited.

### 10.6 Not built

- Any transport other than the local network and Tailscale: no relay
  server, no Bluetooth. Two devices that share neither a Wi-Fi network nor
  a tailnet cannot unlock or sync.
- A Safari web extension, on macOS or iOS (8.5).
- Registration of the native-messaging host for browsers other than Chrome,
  Brave, Edge, Chromium, Vivaldi, Arc and Firefox on macOS, and Chrome,
  Edge, Brave, Chromium and Firefox on Windows and Linux; Snap and Flatpak
  Firefox (8.5).
- Fill and save for native Android apps (8.5).
- Agent password rotation (6.22) in the Android app.
- SSH keys Vulti signs with (6.31) on Android, Windows and Linux: no
  agent there, no key made there, and no answer to an ask (those apps
  show such a key's two extra fields under "Other fields"). On the Mac:
  serving a pasted key from the agent, `ecdsa-sha2-nistp384` keys, and
  naming the server in the ask for clients that do not send its key.
- Showing the pairing code or the roster fingerprint (issue 19).
- Files in the quick tier (6.10).
- Card AutoFill on iOS or Android (6.16). CSV and credential-exchange import skip
  cards and IDs.
- Sharing: a member of two vaults; different sets for different members; a
  member editing a shared card, ID, Wi-Fi network, SSH key or file, or
  deleting anything; sharing a card's CVV or PIN, an SSH private key, a
  passkey, a one-time code or a photo kept with a card or an ID (6.11).
- Per platform: what each app does not offer is listed in `docs/APP-UI.md`
  "Where each feature exists". In short, what the operating system does
  not offer: passkeys on Windows, Linux and Android before 14; credential
  exchange import outside iOS and macOS 26; a share sheet on the
  computers; Take Photo on Windows and Linux.
- Files over 16 MiB, and replacing a stored file's contents (an edit
  changes the label and notes only).
- Restoring a backup into a different vault (6.17).
- Reading the picture key with the camera (6.27).
- A post-quantum half for the device key (`docs/PQ-HYBRID.md` 4.1).

## 11. Build and test status

- **Rust core.** `cargo test --workspace`: integration tests in
  `crates/vulti-core/tests/` (flow, sync, pairing in all three handshake
  versions, the hybrid seal, P-384, version 3 vaults, the FIPS 203 and 204
  known answers, activity, emergency, vaults, backup, device packages,
  passkeys, history, items, cards, codes, share), unit tests inside
  `crates/vulti-core/src/` (among them the picture key's), the bindings'
  tests in `crates/vulti-ffi`, and the relay's.
- **Swift and Kotlin.** `scripts/build-bindings.sh` regenerates the bindings
  and runs both smoke tests on the Mac (Kotlin on the desktop JVM against the
  macOS library), using software keys. Both pass.
- **Browser extension.** No automated test loads it in a browser; the
  repository has syntax checks only.
- **Android device.** The test app in `android/app` runs the end-to-end
  checks on a Pixel 10a (GrapheneOS, Android 17) and passes, with the
  quick-tier key and identity key held in the StrongBox secure element. The
  keys in that test are not gated on biometrics, and all three shares live in
  one process, so it shows the code runs on the hardware, not a real
  three-device flow.
- **iOS.** `scripts/build-ios.sh` builds `bindings/ios/VultiFFI.xcframework`
  (iOS device, iOS simulator, macOS; arm64 only).
- **Apple apps.** `apple/Harness` is a loopback test of every engine in
  `Shared/Core` (setup, unlock, link, quick tier, AutoFill hand-off, backup
  and restore, the CSV read back by the importer, the login page) with
  software keys, plus a test of the browser relay against the built helper.
  `apple/README.md` gives the build and run commands. Which of the Mac and
  iPhone apps have run on real hardware is not recorded anywhere in the
  repository. **[unverified]**
- **Android app.** `android/engine-test/run.sh` runs the plain-Kotlin engine
  on the desktop JVM against a test Mac written from the protocol document:
  setup, unlock as guest and as host, live sync, lost and silent connections,
  the quick tier with a key that only works inside an approval window,
  pending saves, list sorting and the autofill site rules, backup, restore
  and the CSV. No export screen (save dialog, picker) has been run on a
  device **[unverified]**. Debug builds have
  a demo activity that shows every screen from made-up data. Whether the
  `:vault` app has completed a real three-device setup is not recorded in the
  repository. **[unverified]**
- **Windows and Linux app.** `cd desktop && gradle test` runs on
  macOS with software keys: the real desktop core against two in-process
  Android engine phones (setup, unlock, sync with files, inbox, Get and its
  rate limit, decoy, rename, Add device in every role, import, sharing with a
  phone and with another account, auto-lock), the browser bridge over a real
  Unix socket with the real relay (Chrome and Firefox arguments), the camera
  pixel formats and native layouts, the OS-independent parts of the Windows
  and Linux layers, UI flows, and every screen rendered light and dark. The
  core and relay cross-build for Windows x64 and Linux x64/arm64
  (`scripts/build-desktop.sh`). `.github/workflows/desktop.yml` builds and
  tests the native parts, the desktop app and the Android engine test, and
  makes the installers, on Windows x64, Linux x64 and Linux arm64 runners.
  The native platform calls (TPM, Windows Hello, polkit, the Secret
  Service, DPAPI, the camera) have not been run on a
  real Windows or Linux machine; `desktop/PLATFORM-TESTING.md` is the
  checklist for that. **[unverified]**
- **Cross-platform.** Nothing in the repository runs an Apple device against
  an Android device. The two engines were written separately from
  `docs/APP-PROTOCOL.md`.

Properties with no test: DKG with an equivocating dealer; a replacement
device given forged old public shares; a substituted vault public blob; reuse
of a captured partial; quick-store behaviour across two
snapshots; host normalisation of internationalised names; an attacker on the
local network during setup; a name slot left stale by `put`.

## 12. Other design choices

Choices that shape behaviour, each with the trade-off it makes. Numbers are
referred to elsewhere as "decision N".

- **3. New logins are accepted without asking.** A locked save for a site
  and username the vault does not have becomes an entry at the next unlock
  (6.6). A change to an existing login waits for the user.
- **4. Saves default to quick-enabled.** The dev host and every app set
  `quick = true` on new entries; the unlocked Add form has a "Quick access"
  switch, default on.
- **5. The quick tier takes the device passcode as well as biometrics**
  (Apple `userPresence`, Android `AUTH_DEVICE_CREDENTIAL`, Windows Hello
  PIN, polkit). The cost is in 4.2.
- **6. Partial unlocks are not bound to a session** or a fresh challenge,
  so a captured partial can be reused (issue 3).
- **7. The roster fingerprint covers the identity keys and `P` only**, not
  the vault public blob or the verification shares (issues 4, 6).
- **8. The vault secret is never rotated.** A reshare keeps `m`, so a lost
  or once-compromised device's knowledge of it does not expire (issue 7).
- **9. The key share is stored inside the vault's slot,** sealed under a key
  that needs the device key (6.9), not in hardware (issue 8).
- **10. One quick-tier slot per registrable domain.** Every subdomain (and
  every port on `localhost`) shares credentials (issue 15).
- **11. The log is never pruned.** Retirements and deletion markers stay
  (10.4).
- **12. Setup shows nothing to confirm** (issue 19).
- **13. A name lookup returns the logins of every site with that name**
  under one approval (issue 18).
- **14. Lost devices.** Add device replaces any one lost device from
  either device that remains (6.8). For two lost devices there is the
  emergency key (6.18): a fourth share kept offline as a QR code under a
  required passphrase, or as a picture key with no passphrase (the picture
  and one device open the vault). The passphrase needs 8 characters and is
  stretched with PBKDF2 at 2^20 iterations; its strength is not measured.
- **15. Files are limited to 16 MiB**, because a file is encrypted and held
  in memory in one piece.
- **16. Files saved by a locked device are accepted as new entries**
  without asking, as logins for new sites are (decision 3).
- **17. Files are not in the quick tier.** A vault's own quick store holds
  a file's label and name only. The exception is a file shared with a
  member (decision 22): the member's store holds its key.
- **18. Members add without asking.** A member's new login becomes an entry
  and is shared at once (issue 28). A member's change to an existing login
  waits for the owner.
- **20. One shared vault per device.** A device can hold its own vault and
  be a member, but a member of one vault only (10.6).
- **21. One-device vaults** (6.27) have a code and a key, one QR code under
  a passphrase and one picture key, never a choice of form. The keys hold
  no data, so the user exports backups (asked after an unlock once the
  vault has changed and the last backup is over 7 days old). The app asks
  for a second device at the end of setup, and the list's footer offers
  Add device at every unlock with a key. The picture key is read from an
  image, not by the camera. Backups are not made automatically.
- **22. Anything can be shared, one set for everyone** (6.11). Logins,
  notes, cards, IDs, Wi-Fi networks, SSH keys and files, entry by entry or
  a whole kind at once; every member gets the same set. A member can change
  logins and notes (as proposals) and only look at the rest. A member gets
  no more of an item than a locked Get shows: never a CVV, a PIN or an SSH
  private key. A shared file's key and blob go to the member, so a file,
  once received, cannot be taken back (issue 25).

## 13. Known issues

Known weaknesses and open issues, as the code stands. Severity words are
the author's judgement. Numbers are referred to elsewhere as "issue N".

- **3. Partial unlocks are not bound to a session or a fresh challenge.**
   (`unlock.rs`, `vault.rs`.) The unlock challenge is the fixed ephemeral of
   the wrapped vault secret, and the DLEQ challenge hashes only id, verification
   share, `R`, point and commitments. A partial seen once can be replayed
   until the next reshare, so a device that ever received a companion's
   partial can unlock again later without that companion. Separately,
   `KeyShare.partial_unlock` in the bindings accepts any point, so the
   answering app must itself check that the requested challenge equals its own
   `Vault.unlock_challenge()`; otherwise it serves `s_i·X` for arbitrary `X`
   (a static Diffie-Hellman oracle on the share). Nothing else is currently
   sealed to `P`, so the practical effect of the second point is limited.
   **[inferred]** Every app makes that check before answering
   (`Unlock.swift`, `Engine.kt`). The replay in the first point remains,
   and in the app protocol both devices of every unlock receive the
   other's partial.
- **4. The roster fingerprint does not cover the vault public blob.**
   (`pairing.rs` `Roster::fingerprint`, `vulti-ffi` `roster_fingerprint`.) It
   covers identity keys and `P` only. `Vault.create` runs on one device and its
   output is copied to the others. A device given a substituted blob (an `E`
   whose secret an attacker knows, a wrapped key sealed to `P` by the attacker,
   a matching retire public key) would seal its locked adds to the attacker's
   key, and its own unlocks would succeed. Detection would only come
   indirectly, when its retirements fail on other devices. Who could
   substitute it: a relay, or the creating device (which knows `m` anyway).
   Untested. **[inferred]**
- **5. "Check the vault key against the pairing QR" is not possible.**
   (`sharing.rs` `reshare_finalize` doc, `vulti-ffi` `KeyShare.vault_public_key`
   and `reshare_finalize` docs.) The offer format (`pairing.rs` `Offer`)
   carries purpose, session id, identity key, ephemeral and secret, but no
   vault key. The check that exists is the roster fingerprint after the
   reshare.
- **6. DKG dealings are unsigned and their consistency across devices is not
   checked.** (`sharing.rs`.) Each device computes verification shares from
   the commitments it received. A dealer, or whoever relays dealings, can send
   different higher-order commitments to different devices while keeping the
   same constant term. `P`, and so the fingerprint, would match, but the
   verification shares would differ between devices and some unlocks would
   fail. This is a denial of service rather than a disclosure, as far as the
   author can see. Untested. **[inferred]**
- **7. A reshare does not retire old shares or rotate the entry key.**
   (`sharing.rs`, `vault.rs`.) `P`, `k`, `m` and the wrapped `m` are unchanged, and
   old-epoch shares still combine with each other under the old public shares.
   Add device overwrites each survivor's slot with the new share, the host's once the
   survivor has saved; until then, and after an export until every device has
   confirmed, a device keeps its old share as its previous share (6.8). If any old share survives anywhere
   (a previous share, an un-deleted keychain item, a backup, a synced keychain), it combines with
   the lost device's share. Anyone who ever obtained `m` keeps access, and
   there is no operation to change `m`.
- **8. The key share is a software secret.** (`sharing.rs` `KeyShare` derives
   `Serialize` including the scalar.) The share is used in process memory
   and stored as JSON inside the vault's slot, sealed under a key derived
   with the device key (6.9), so at rest it is protected by the device key
   and its approval, not by the hardware itself. On the Mac, the handles of
   the device and identity keys (and a software fallback key) are in the
   data-protection keychain; a build signed without an application
   identifier (ad hoc) cannot use it, and its items go to the login
   keychain, where the accessibility class is not enforced
   (`Storage.swift` `KeychainStore`). **[inferred]**
- **9. Quick-store decoys can be told apart with two snapshots.** (`quick.rs`.)
   A real slot's tag is a deterministic function of device key and domain, so
   it is the same after every rebuild; decoy tags are fresh random values each
   rebuild. Anyone with two copies of the store file from different times
   (backups, for example) can separate real slots from decoys and see which
   real slots changed. Also, decoys are always one 256-byte bucket, so a real
   slot with enough logins to need two buckets stands out. Name slots make
   this more likely, because one name slot holds the logins of every site
   with that name, each with its host. **[inferred]**
- **10. Vault log records are not padded.** (`vault.rs` `seal_entry`.) The
    record length reveals the length of the entry JSON (host, username,
    password, notes) to anyone who holds the log or watches sync.
- **11. Reconcile retires anything it cannot read.** (`sync.rs` step 1.) A record
    written by a future format (for example a new AAD version) would be retired
    by an older client, and the retirement would propagate to every device with
    a valid signature.
- **12. `Session::open` increments its counter without an overflow check**,
    while `seal` uses `checked_add` (`pairing.rs`). Not reachable in practice
    (2^64 messages); noted for consistency.
- **13. Session purpose is not enforced by the core.** (`pairing.rs`.) Purpose is
    bound into the keys and reported to the app, but a session opened as Pair
    could be used to carry unlock messages unless the app checks `purpose()`.
    Every app checks the purpose in the offer before it answers it.
- **15. Fill applies a registrable domain's logins to every subdomain.**
    (`quick.rs` `normalize_host`, `extension/background.js`.) A login for
    `example.com` is offered on any `*.example.com` page, including subdomains
    that serve other parties' content when the domain is not listed in the
    Public Suffix List's private section. Ports are dropped, so all
    `localhost` ports share one slot. This is a design property to confirm
    (decision 10) more than a bug.
- **16. The background worker's in-memory hold of several logins may not
    survive.** (`extension/background.js` `held`.) A Manifest V3 service
    worker can be stopped between the popup's "fill" and "fill-choice"
    messages, which would lose the held credentials and show "That took too
    long". Minor; untested.
    **[inferred]**
- **17. Name slots show in the slot count.** (`quick.rs` `rebuild`;
    `QuickTier.swift`, `Quick.kt`.) The apps choose the number of decoys from
    the number of registrable domains, so that domains plus decoys is a
    multiple of 16. The store also holds one name slot per distinct site
    name, so the total is that multiple plus the number of names. Whoever
    holds the store file learns the number of distinct site names modulo 16,
    which is close to the number of quick sites. Counting name slots when
    choosing decoys would close it. A locked Add also adds up to two slots
    with no decoy change. **[inferred]**
- **18. A name lookup does not say which site a login is for.**
    (`quick.rs` `find`.) The name slot stores the host with each login, but
    `find` returns only username and password. A person with the same
    username on `google.com` and `google.de` sees two logins they cannot tell
    apart. Also, `put` does not update the name slot, so a caller that used
    `put` alone would leave the name slot stale; the apps only use `upsert`
    and `rebuild`.
- **19. Setup has no check against someone on the network.** (`Setup.swift`,
    `Engine.kt`; `docs/APP-PROTOCOL.md`.) First pairing runs with
    `allowed = None`, the guest confirms at once, and neither the 6-digit
    code nor the roster fingerprint is shown. A phone trusts the identity key
    in the QR it scanned. The host trusts whoever answers first knowing the QR
    secret, which is anyone who can see the host's screen and reach it on
    the network. That device would become one of the vault's devices and
    receive a key share. The user would notice only because one of their
    devices failed to pair.
    The stated assumption is that setup happens in private. **[inferred]**
- **20. Blind vault slots hide names and bound the count; they do not hide
    activity.** (`vaults.rs`, section 6.9.) Slot sizes grow with the vault,
    decoys never change after they are written, and the main-vault marker
    shows that at least one vault exists. Anyone who can pass the device's
    biometrics or passcode can try vault names, one approval each. The QR for
    an unlock or a setup carries the vault name in the clear (hex), so a
    camera that sees the screen learns that name.
- **21. Blobs show how many files there are and how big each is.**
    (`blob.rs`; `docs/APP-PROTOCOL.md` "Files".) Blobs are not padded and
    there are no decoy blobs. Whoever holds a device's storage sees the
    number of files across all its vaults and each one's exact size, and
    with two copies from different times, when files were added or deleted.
    A device with any blob has, visibly, at least one vault holding a file.
    It does not show which vault, the names, the types or the contents.
    Whoever watches the Wi-Fi during a link sees the size of what moves.
    **[inferred]**
- **22. Deleting a file is not erasure.** (`sync.rs`, `blob.rs`.) The
    deletion marker keeps the file's key so that every device can find the
    blob to drop, and the marker is never pruned. A device that was not in
    the unlock keeps the blob until its own next unlock. Anyone who has an
    old copy of a blob (a backup, a lost device's storage) and later
    obtains `e` can still decrypt it. Copies made with Export are outside
    the vault and are not touched. A delete also removes the file from every
    device for good; there is no trash.
- **23. A file exists on one device until that device links again.**
    (`docs/APP-PROTOCOL.md` "Blobs over the link".) A file added during an
    unlock reaches the linked device at once and the third device only at
    its next unlock with a device that holds the blob. If the link drops
    before the blob has crossed, or the file was added with no link (the
    setup host straight after setup), only one device has it, while the entry is
    already on others. Losing that device loses the file. The list shows
    "Not on this device yet" on the devices without it; nothing warns on
    the device that has the only copy.
- **24. A linked device can make another hold data, up to a limit.**
    (`docs/APP-PROTOCOL.md`.) A device keeps only blobs it asked for and
    whose hash matches, each at most 16 MiB plus 40 bytes. But what it asks
    for comes from the entries in the log, and an unlocked peer (or a
    locked device through a proposal, decision 16) can
    write many file entries. There is no limit on the number of files or
    on a vault's total size. **[inferred]**
- **25. Shared means given.** (Section 6.11.) A member's device receives the
    shared logins in full to build its quick store, so the person can keep
    them whatever the app does. Removing a member stops updates and asks
    their device to drop what it holds the next time it is in contact; a
    phone that never scans again, or a modified app, keeps everything.
    Passwords that were shared with someone who is removed should be
    changed. The same holds for everything else that can be shared (card
    numbers, Wi-Fi passwords, notes), and a shared file most of all: the
    member has its blob and its key, so a file it already received stays
    readable to it after it is removed or the file is no longer shared. One site per approval protects a member's device if it is
    stolen; it is not a limit on the member.
- **26. A member's device key is the quick-tier key.** (`DeviceKeys.swift`,
    `Keys.kt`.) It is used for key agreement both on points hashed from
    host names and on the ephemeral point of a package. The two uses are
    separated only by what is derived afterwards (different HKDF labels,
    and ECIES binds the recipient key). No attack is known to the author;
    a separate key per use would be cleaner. **[inferred]**
- **27. The shared folder on a Mac leans on file ownership.**
    (`docs/APP-PROTOCOL.md` "Mac accounts".) Every account can write to
    `/Users/Shared/Vulti`, so the apps trust only who owns a file. Any
    account can still see who has opened Vulti (cards), that sharing is in
    use, between which accounts, and roughly how many logins (package
    size), and can delete files there to get in the way. An administrator
    can change file ownership and so pose as any account to another. Not
    run with two real accounts. **[unverified]**
- **28. A member can plant logins.** (Sections 6.6, 6.11.) A member's save
    for a site and username the vault does not have becomes an entry
    without a question and is shared with every member. That is the Add the
    owner asked for, but it lets one member put a login for a site in front
    of the others. A change to an existing login still waits for the
    owner.
- **29. The decoy record is last-writer-wins.** (`decoy_entry`.) Two of
    the owner's devices that change which logins show in the decoy vault
    separately before syncing leave only the later change. The sharing
    record does not have this property: its versions are merged part by
    part (`docs/APP-PROTOCOL.md` "State"), and a member's status is kept
    in each device's own record.
- **30. A share QR can be scanned by whoever sees it.** (`docs/APP-PROTOCOL.md`
    "Phones".) First contact is unpinned, as in setup. The control is the
    owner's answer to "Share with <name>?", and the name shown is whatever
    the scanning phone says it is.
- **31. What activity still lets someone tell the real vault from the decoy,
    or learn.** (Section 6.19.)
    - With two copies of the files from different times: the box's header
      changes at a real unlock when the decoy's logins changed, never at a
      decoy unlock. The box also changes at every locked Get, Add, fill or
      refusal, which says when the device was used while locked (not for
      what).
    - Activity records make every vault's slot about 3 KiB per device
      larger, the decoy's as much as the real one's. The slot fillers from
      section 6.9 are not made larger to match, so a filler is easier to
      tell from a used slot than before.
    - Someone who holds the device and can pass its approval can push older
      locked events out of the box with 128 locked Adds or Gets before the
      owner next unlocks. Refused Gets do not count toward this.
    - A rename is not recorded.
- **32. What still tells the decoy from the real vault.** (Section 6.12.) The
    screens are the same in both. What differs: a login saved in the decoy,
    or marked there, is gone or reset after the next real unlock; Get and Add
    on the locked home answer from the real vault whatever name was typed
    (unless Get is held, which answers from what the decoy shows,
    as of the last real unlock);
    the quick-store prompts only ever follow a real unlock; and a device's
    slot directory holds two slots that change. The decoy hides which name is
    right and what the real vault holds, not that a real vault exists.
    Delete vault pressed in the decoy removes every vault from that device.
    An emergency key exported from the decoy (6.18) opens nothing when
    tried with one of the owner's devices; it says "This key no longer
    opens the vault", as a revoked key does. A forced export from the decoy
    leaves the real key, if any, working.
- **33. tailcat is a third party's transport and relay.** (`docs/APP-PROTOCOL.md`
    "Over tailcat".) Devices try the local network first and tailcat second. When no
    direct path exists, traffic goes through relays run by Tailscale: they
    see the two devices' tailcat keys, their network addresses and how much
    they send, never a frame. The shared relays are rate-limited, come with
    no promise of service and can be withdrawn; tailcat itself promises no
    stable API or wire format, so the release is pinned
    (`scripts/build-tailcat.sh`) and every device must run a compatible
    one. A device's tailcat address lets anyone who has it reach the
    device's Vulti listener, where the pinned session still refuses them;
    the address is kept in the clear beside the roster of a locked device.
    Not run between two real networks, on an Android device, or on
    Windows and Linux. **[unverified]**
    On trial beside it, iroh (`docs/APP-PROTOCOL.md` "Over iroh") is a
    second third party's transport: its relays are run by n0, the company
    behind iroh, and see what a tailcat relay sees (the two devices' iroh
    keys, their network addresses, how much they send, never a frame), so
    with both in use two operators do. n0 offers its public relays free,
    rate-limited and without a promise of service, for development and
    hobby use; a release that depends on iroh needs relays of its own or
    n0's paid ones. A device's iroh address, inside its tailcat address,
    is kept and passed on wherever that is. The Windows and Linux builds
    of the library have not been run.
