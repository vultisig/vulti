# Hybrid post-quantum design

This document describes version 3 of Vulti's vault and session formats.
Records and session setup use P-384 and ML-KEM-768. Vault unlock uses
threshold P-384 ECDH and a separate Shamir key. The setup host generates
the vault secret and every full session holds it in memory. The scope
of each mechanism is listed below. Section numbers like 6.7 refer to
`docs/SPEC.md`. Statements marked **[unverified]** are about platforms and
nobody has checked them on a device. Tests: `tests/seal3.rs`,
`tests/curve_p384.rs`, `tests/pairing.rs`, `tests/pairing_v3.rs`,
`tests/vault_v3.rs` in `crates/vulti-core`, and `crates/vulti-ffi/src/v3_tests.rs`.

Device-key operations, passkeys and SSH signing have different protection
(3.3, 4.1). The current code reads only the v3 vault format (section 8).

## 1. Why

The design aims to protect stored records and recorded sync traffic over
time. It combines two algorithms for those layers while retaining
platform-compatible keys for local use. Protection of stored ciphertext
depends on keeping the keys secret. An authorized session can use the data
locally, so setup and fully unlocked devices must be trusted (SPEC 4.2).

## 2. What a P-256 break would give against a P-256-only design

This is the threat the design answers, ordered by how bad it is. "Harvest"
means data recorded now and opened later. The last column says where this
design stands.

| # | What the attacker holds | What a P-256 break would give | Harvest? | In this design |
|---|---|---|---|---|
| 1 | Any copy of a vault log and its `VaultPublic`. That includes a stolen device, a device backup (iCloud, Time Machine), a synced file or an exported backup (6.17). | `e` from `E = e·G`, so every record, file key and backup in that vault. `x` from `P`, so the wrapped `e` too. | Yes | Closed: records are sealed with the hybrid seal to P-384 + ML-KEM (5.1), and the vault secret is wrapped under P-384 and a Shamir key (5.3). |
| 2 | Recorded automatic sync traffic. Its offer is sent in the clear (APP-PROTOCOL "Automatic sync"), so the QR secret is not secret. | Session keys from the ephemeral ECDH, so everything sent over that session. | Yes | Closed: the handshake is P-384 + ML-KEM (section 6). |
| 3 | Recorded traffic of a session started from a QR code. | Nothing new, unless the attacker also saw the QR code. The 16-byte QR secret is the HKDF salt (6.2), and it never crosses the network. | Mostly no | As row 2. |
| 4 | A stolen device | The device key's private half from its public half, then the quick store, the vault slots (6.9) and the key share, with no biometrics. | Needs the device | **Open**: the device key is P-256 only (4.1). |
| 5 | A live position on the network | The ability to forge identity signatures (impersonating a paired device) and to forge retirements (deleting records on other devices). | No, needs a live break | Closed: identity and retirements are signed with ECDSA and ML-DSA, and both must verify (4, 5.2). |
| 6 | A user's passkeys | The ability to forge ES256 sign-ins. Relying parties set this algorithm (WebAuthn), not Vulti. | No | Outside Vulti's control (3.3). |

## 3. Choices

### 3.1 Algorithms

| Use | Classical half | Post-quantum half |
|---|---|---|
| Encrypting to a vault (replaces ECIES, 6.1) | ECDH P-384 | ML-KEM-768 (FIPS 203) |
| Signatures (identity, retirements) | ECDSA (P-256 identity, P-384 retire key) | ML-DSA-65 (FIPS 204) |
| Combining the two halves into a key | HKDF-SHA256 over both shared secrets **and** both ciphertexts and public keys | n/a |
| Symmetric | ChaCha20-Poly1305 / XChaCha20-Poly1305 (256-bit keys are already post-quantum) | n/a |

**Curve for the classical half.** Vulti uses P-384 for the vault
threshold key, the classical side of entry and retirement keys and the
ephemeral ECDH keys for hybrid sealing and handshakes. See 3.3 for
P-256 and Ed25519 uses.

**Parameter sets.** ML-KEM-768 and ML-DSA-65, the sets Apple's Secure
Enclave and X-Wing use. CNSA 2.0 asks National Security Systems for 1024 and
87. That would add about 480 bytes per sealed record and 1.3 KB per
signature, and Vulti is not an NSS.

**Rust crates.**
- `libcrux-ml-kem` 0.0.12 (formally verified) and `libcrux-ml-dsa` 0.0.12,
  both pinned exactly.
- RustCrypto `ml-kem` and `ml-dsa` are dev-dependencies only, as
  independent implementations the tests cross-check against.
- The known-answer tests from FIPS 203 and 204 are in
  `crates/vulti-core/tests`.

### 3.2 Where the post-quantum identity key is kept

The ML-DSA-65 identity key is a software key on every platform: a 32-byte
seed `ξ`, from which the key pair is regenerated to sign. It is kept by what
already protects that platform's identity key:

| Platform | ML-DSA seed |
|---|---|
| Apple (iPhone, Mac) | The app's keychain, beside the Secure Enclave identity key (`Storage.swift`) |
| Android | App-private storage, wrapped by a Keystore AES-256-GCM key (StrongBox or TEE, no user authentication, like the identity key) (`Keys.kt`) |
| Windows, Linux | The same secret store as the identity key: DPAPI on Windows, the Secret Service or a 0600 file on Linux (`SoftKeys.kt`) |

Hardware ML-DSA and ML-KEM exist on some platforms (`SecureEnclave.MLDSA65`
and `MLKEM768` on iOS and macOS 26, ML-DSA in the Android 17 Keystore, TPM
2.0 v1.85). Vulti does not use them: the apps support iOS 17, macOS 14 and
Android 12, where that hardware is absent.

The wrapping keys are AES or the platform's equivalent, which are already
post-quantum. So a software post-quantum key at rest is as safe as the
store around it. While in use it sits in process memory, like the key share
(5.1 of the spec). That is weaker than the Enclave on Apple, but malware
inside the app is outside the threat model (4.2).

### 3.3 Where P-256 remains

The table lists the uses of P-256 separately. "If P-256 falls" says
what an attacker who can compute discrete logs on P-256 gains from that use
alone.

| Use | Why P-256 | If P-256 falls | Status |
|---|---|---|---|
| Identity key, ECDSA (`pairing.rs`) | The only signing curve in the Secure Enclave, StrongBox and most TPMs | Nothing: a handshake also needs the ML-DSA signature | Hardware-forced, hybrid with AND |
| Device key, ECDH: quick tier, vault slots, share packages, device packages (`quick.rs`, `vaults.rs`, `share.rs`, `device.rs`) | The only key-agreement curve in that hardware | With the device in hand: the quick store, the vault slots and the device's key share, without an approval; and any share or device package sealed to that device (4.1) | **Not hybrid.** The one place P-256 stands alone between an attacker and vault data. |
| Software fallbacks of those two keys (Apple, Windows, Linux without the hardware) | One curve per role, so the protocol has no second path | As above | Same as the hardware key they stand in for |
| Hash-to-curve onto P-256 for the quick tier and vault slots | It feeds the P-256 device key | Nothing beyond the device key row: the point is a public hash of the input (6.7) | Not a secret |
| Shamir shares `k_j` (5.3) | The P-256 scalar field is a 256-bit prime field the code already has | Nothing: this is modular arithmetic, not a curve. No discrete-log assumption is involved, and no point `k·G` is ever formed | No curve is used |
| Passkeys, ES256 (`passkey.rs`) | WebAuthn: the website picks the algorithm, and ES256 is what sites accept | Forged sign-ins to sites, from the public key the site holds. This is true of every passkey, in any app. | Outside Vulti's control |
| SSH keys in a device (`ssh.rs`, `ecdsa-sha2-nistp256`; SPEC 6.31) | The only signing curve in the Secure Enclave; servers accept it | Forged SSH sign-ins and signatures under that key, from its public key. No vault data. | Outside Vulti's control |
| The kept share of the signing root, sealed to the device key (`frost.rs` `seal_kept`) | It is opened by the hardware device key | With the device in hand: that device's share of the signing root, one of the two a signature needs | As the device key row |

One more curve stands outside the rule, and it is not P-256: the signing
root and the SSH keys two devices sign with are **Ed25519** (`frost.rs`,
SPEC 6.31), because `ssh-ed25519` is what servers accept and FROST gives a
plain Ed25519 signature. It is not post-quantum: an attacker who can
compute discrete logs on Curve25519 could forge SSH sign-ins and
signatures from a key's public key. Nothing in the vault is encrypted
under it, so no vault data is at risk.

The P-384 DKG, ECDH contributions and their proofs use P-384 alone.
The independent Shamir key `k` supplies the second input to the vault
wrapper (5.3). ML-KEM is used for sealing and session setup. ML-DSA
is used for identity and retirement signatures.

## 4. Per-device keys

Every device has two long-term keys:

- **Identity key** = P-256 ECDSA **+ ML-DSA-65**. A handshake signature is
  valid only if **both** signatures verify (section 6). A pinned identity
  holds both public keys (2017 bytes).
- **Device key** = P-256 ECDH only, in hardware where the platform has it
  and gated on approval (SPEC 5.1, 8.1).

### 4.1 The device key is P-256 only

The quick tier (6.7), the vault slots (6.9), share packages (6.11) and
device packages (6.26) all derive from or seal to the device key, and it
has no post-quantum half. Storage can fall back to software (SPEC 5.1).
The apps handle approvals. One approval can cover multiple key operations
(SPEC 10.1).

If P-256 falls, someone holding the device can compute the device key's
private half from its public half and then, with no approval:

- read every quick-tier login on that device;
- open the device's vault slots, and so its key share `s_j` and `k_j`
  (one share: not enough to open a vault on its own);
- open any share package or device package sealed to that device that they
  hold.

Records, files, backups and the rest of the vault stay closed: they need
two shares (5.3).

### 4.2 The identity key's ML-DSA half

- **Key:** ML-DSA-65 from `libcrux-ml-dsa` 0.0.12, cross-checked in tests
  against RustCrypto `ml-dsa`. Signatures are hedged and use the FIPS 204
  context `vulti/id/v3` (`pq_identity.rs`).
- **Pins:** an identity is 65 bytes of X9.63 P-256 followed by 1952 bytes
  of ML-DSA (2017 in all). A pin with an ML-DSA key needs both signatures,
  so a peer pinned that way is refused on any handshake that lacks one, and
  a broken P-256 key alone opens nothing.

## 5. Vault keys (version 3)

### 5.1 Hybrid seal for records, backup headers and activity cells

`seal3.rs` seals a payload to the hybrid public key `(Q, ek)`.

1. Random `r`, `R = r·G`, `Z = r·Q` (P-384).
2. `(ct, ss) = ML-KEM.Encaps(ek)`.
3. `key = HKDF-SHA256(salt none, ikm = Z || ss, info = "vulti/seal/v3" ||
   R || ct || Q || SHA-256(ek))`.
4. Output `0x03 || R (49, compressed) || ct (1088) ||
   ChaCha20-Poly1305(key, nonce 0, payload, aad)`.

A seal adds 1,154 bytes to its plaintext. Records, the backup header and
activity cells (6.19) of a version 3 vault use it.

### 5.2 Vault secret and what is derived from it

Source: `vault3.rs`. A vault's root is a random 32-byte **vault secret
`m`**, generated on the setup host. The vault's content and authorization
keys are derived from it. The threshold keys, device keys and SSH signing
root are separate.

```text
m (32 random bytes)
  ├─ e        = hash_to_scalar_P384("vulti/entry-key/v3", m)  → E = e·G
  ├─ (dk, ek) = ML-KEM.KeyGen(seed = HKDF(m, "vulti/entry-kem/v3", 64 bytes))
  ├─ retire   = ECDSA-P384(hash_to_scalar_P384("vulti/retire-ec/v3", m))
  │             + ML-DSA-65(seed = HKDF(m, "vulti/retire-pq/v3"))
  ├─ author   = HKDF(m, "vulti/author-key/v3")      (HMAC, symmetric)
  ├─ codes    = HKDF(m, "vulti/code-piece-key/v3")  (6.23)
  └─ decoy m  = HKDF(m, "vulti/decoy/v3")           → the decoy vault's keys, derived the same way
```

The decoy vault (6.12) is a vault in its own right, so its keys follow the
same rule.

- `VaultPublic` v3 = `{E, ek, retire_ec_public, retire_pq_public,
  wrapped_m}`, about 3.3 KB.
- A locked device adds an entry by sealing to `(E, ek)`, so adding while
  locked (6.5) works with public material only.

**Retirement batches** (`sync.rs`). An ML-DSA-65 signature is 3.3 KB, so
one per record would bloat the log. A reconcile signs one **batch**
instead: a list of record ids, with both signatures (DST
`vulti/retire-batch/v3`, FIPS 204 context `vulti/retire/v3`). `VaultLog`
stores batches, and a record is retired when any valid batch lists it.

**Merging batches.** A log keeps its retirements for good, and a batch
for every save adds up (a vault of 1,300 records held 2,600 batches,
18 MB of a 23 MB log, all of it sent to every new device). So a
reconcile that finds more than 32 batches (`MERGE_BATCHES`) beyond the
full ones signs every retired record again, with what it retires itself,
in batches of at most 1,024 ids (`BATCH_IDS`), and drops the batches they
replace. One batch goes whole with any retirement in it, and must fit a
1 MiB frame. Only a retirement whose own batch is held,
lists it and verifies is signed again: the log is a plain file, and a
retirement written into it must not become a signed one. Nothing changes
on the wire. Another device takes the merged batch with the first
retirement under it that is new to it, moves the records it holds
retired under smaller batches to it (the bigger batch wins, then the
greater id; but one over 1,024 ids, which an older app makes, never
replaces one under it) and drops those; or it makes the same batches at
its own next reconcile, since a batch's id is the hash of the ids it lists. A device
from before this keeps its batches and still accepts a merged one.

### 5.3 Wrapping `m`: threshold ECDH plus a Shamir key

The threshold applies to unwrapping `m`. At creation the host knows
`m` and `k` and uses the threshold public key to create the wrapper.
See `vault3::wrap`, `VaultPublic::unlock` and `vault3::Keys`.

- Each member `j` holds its share `s_j` of `x` (P-384, Feldman
  commitments, DLEQ proofs on unlock) and **`k_j`, a 2-of-n Shamir share
  of a random scalar `k`**, over the **P-256** scalar field (32 bytes),
  reusing `lagrange_at_zero::<NistP256>` in `group.rs` (`pq_share.rs`).
  The protocol publishes commitments for `x` and none for `k`.
- `vault3::wrap_cipher` derives the wrapping key with HKDF-SHA256.
  The input key material is `x·R || k` and the info is
  `"vulti/vault-key/v3" || R || P`, with compressed P-384 points.
  The wrapper contains version byte `0x03`, `R` (49 bytes) and `m`
  encrypted using ChaCha20-Poly1305 under this key. The associated
  data is `"vulti/vault-key/v3"`.
- **Paired unlock.** Each binding sends its P-384 partial `s_j·R` with a
  DLEQ proof and its actual `k_j` inside the encrypted session. Both
  endpoints verify the P-384 contributions, combine them to obtain `x·R`,
  interpolate `k` and open `m`. The proof covers the P-384 contribution.
  An incorrect `k_j` causes authenticated decryption to fail.
- **Recovery.** A device with its own share and a valid emergency key
  produces both contributions locally. One-device restore instead uses
  two recovered shares and public material from a backup (SPEC 6.27).

These operations leave `x` distributed. Each fully unlocked session holds
the selected vault's `m`, derived keys and `k`. The real and decoy vaults
have distinct wrappers with different `R` values. A contribution for
the decoy does not open the real vault. Each wrapper reuses its `R`
across sessions, so the proof establishes no fresh approval (SPEC 6.4).

`KeyShare` carries `pq: Scalar` (the 32-byte `k_j`) beside `s_j`.
A backup contains public material and encrypted data. It supplies no
member share (SPEC 6.17).

### 5.4 How shares are dealt

- **Setup.** The DKG (6.3) runs over P-384 for `x`. The first member
  (device 1) also picks `k` and deals `k_j` to every member with no
  commitments. With three devices each runs one DKG role. With two,
  the host runs the emergency role as well and passes the emergency
  share to the guest. Both temporarily hold two shares. With one,
  the host runs all three roles. The host generates `m` in every setup
  (SPEC 6.3, 6.21, 6.27).
- **Reshare** (Add device, emergency-key export, Make new keys; 6.8, 6.18,
  6.27). Resharing preserves `x`, and in parallel each
  participant deals `λ_me · k_me` to the new members
  (`pq_share::Poly::reshare`); each new `k_j` is the sum of the parts it
  receives, so the constant term stays `k`. `x`, `k`, `m` and `wrapped_m`
  are unchanged. A reshare cannot withdraw a copy of `m` already held
  by a participant (SPEC 6.8, 10.2).

## 6. Handshake (replaces part of 6.2)

Source: `pairing.rs`. The ML-KEM ephemeral rides the existing three
messages, so there is **no extra round trip**. The ECDH ephemerals are
**P-384**, because they are software keys (3.3). The identity keys are
P-256 + ML-DSA. Devices make version 3 offers.

- **Offer (QR):** version byte 3 || purpose || session id (16) || P-256
  identity (33) || P-384 ephemeral (49) || QR secret (16). That is 116
  bytes; the QR text is `VULTI1:` and 232 hex characters, 239 in all,
  alphanumeric mode. The offer carries only the P-256 identity; the
  ML-DSA key comes in-band. On first pairing the code covers it; on every
  later session the pin does.
- **Response:** identity (33) || P-384 ephemeral (49) || ML-KEM-768
  encapsulation key `ek_r` (1184, software, one-time) || ML-DSA key (1952)
  || tag (32) || ML-DSA signature (3309) || DER ECDSA signature. `th1`
  covers the responder's keys. The tag is `HKDF(salt = QR secret, x || th1,
  "vulti/hs2/confirm/r")`, so it is checked before the KEM.
- **Finish:** ML-KEM ciphertext (1088) || ML-DSA key (1952) || tag (32) ||
  ML-DSA signature (3309) || DER ECDSA signature. `th2 = SHA-256(label ||
  th1 || ct || initiator's ML-DSA key)`, so the code binds both ML-DSA
  keys.
- **Signatures:** each side signs the same message with both identity keys;
  both must verify.
- **Keys:** the session keys, the initiator's tag and the code come from
  `HKDF(salt = QR secret, x || ss || th2)`, labels `vulti/hs2/…`. A wrong
  ciphertext fails at the initiator's tag.
- **Size:** about 13 KB more per handshake than a P-256-only one, well
  under the 1 MB frame limit. The FFI API and the app wire protocol treat
  the three messages as opaque bytes.

These mechanisms address the session and identity cases in section 2.

## 7. Where it is in the code

| Where | What |
|---|---|
| `seal3.rs` | Hybrid seal (5.1) |
| `vault3.rs`, `vault.rs` | `VaultPublic`, derivation from `m`, wrapping of `m` |
| `sync.rs` | Retirement batches (5.2) |
| `group.rs` (`VaultCurve`), `sharing.rs`, `unlock.rs` | DKG, reshare and threshold unlock, generic over the curve; P-384 for the vault |
| `pq_share.rs` | The Shamir key `k` (5.3, 5.4) |
| `pq_identity.rs`, `pairing.rs` | ML-DSA identity, handshake (section 6), pins with both keys |
| `activity.rs`, `backup.rs` | Activity box `VAB3` and backup header under the hybrid seal |
| `emergency.rs` | Emergency code version 5 (162 bytes: epoch (4) + P-384 share (48) + `k_j` (32) + the share of the Ed25519 signing root (32, SPEC 6.31)) and, in a one-device vault, version 6 (307 bytes, 622 characters, carrying the picture key's sealed share in format 4); versions 3 and 4 and format 3, the same without the root's share, are still read; `restore_pair`. The picture key holds only a 16-byte key and a check (SPEC 6.18), so its size does not depend on the curve. |
| Apple `Storage.swift`, Android `Keys.kt`, desktop `SoftKeys.kt` | The ML-DSA seed (3.2) |
| `quick.rs`, `vaults.rs`, `share.rs`, `device.rs` | P-256 device key only (4.1) |
| `passkey.rs` | ES256 (3.3) |

## 8. Formats the current code reads

The core reads v3 vaults and offers, dual-key identity pins, `VAB3`
activity boxes, emergency codes version 3 through 6 and backups version 2.
The version numbers vary by object.

## 9. Costs

Measured on an Apple M5 Max in release builds:

- opening a record takes 663 µs instead of 155 µs for P-256 ECIES, so
  1,000 records take 625 ms at unlock instead of 162 ms. Almost all of that
  is P-384: ML-KEM-768 takes 7–9 µs per operation;
- a record grows by 1,105 bytes, so a short login goes from 298 to about
  1,403 bytes;
- the hybrid seal adds 258 KB of code to the library;
- phones have not been measured.

## Sources

- Apple CryptoKit `SecureEnclave.MLKEM768`: <https://developer.apple.com/documentation/cryptokit/secureenclave/mlkem768>; quantum-secure workflows: <https://developer.apple.com/documentation/cryptokit/enhancing-your-app-s-privacy-and-security-with-quantum-secure-workflows>
- Android 17 ML-DSA in Keystore: <https://blog.google/security/security-for-the-quantum-era-implementing-post-quantum-cryptography-in-android/>
- TCG TPM 2.0 v1.85 with ML-KEM and ML-DSA: <https://trustedcomputinggroup.org/new-computing-specification-implements-pqc-measures-to-protect-users-from-quantum-attacks/>
- State of PQC in Rust: <https://www.projecteleven.com/blog/the-state-of-post-quantum-cryptography-in-rust-the-belt-is-vacant>
