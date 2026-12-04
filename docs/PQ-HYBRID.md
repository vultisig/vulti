# Hybrid post-quantum design (proposal)

Status: **steps 1 and 2 of section 10 built.** Step 1 is not used by any
format yet: `seal3.rs` (the hybrid seal, 5.1) and `group::VaultCurve`, which
runs `sharing` and `unlock` on P-256 (every current format) or P-384. Step 2
is live: the handshake in `pairing.rs` (section 6, "As built"). Tests:
`tests/seal3.rs`, `tests/curve_p384.rs`, `tests/pairing_v2.rs`. Written 2026-12-03. Section numbers
like 6.7 refer to `docs/SPEC.md`. Statements marked **[unverified]** are
about platforms and nobody has checked them on a device.

## 1. Why

On 2026-12-02 the NSA published an advisory urging an immediate move to
post-quantum cryptography. Its inventory step flags elliptic curves other
than P-384 or P-521, and EdDSA. A joint statement says AI labs disclosed
"recent discoveries" affecting some cryptographic systems, without naming
any. No break of P-256 has been published (cipher.fail, checked 2026-12-03).
Valsorda reads the advisory as meaning that P-256 and Curve25519 may be
weaker than assumed, maybe even to classical computers, and that P-384 is
only a stopgap.

This design assumes the worst case: **someone can compute discrete logs on
P-256, now or soon, and may already be recording ciphertext.** It must still
hold if ML-KEM or ML-DSA turns out to be broken, so every primitive is
**hybrid**: a classical half and a post-quantum half, and an attacker has to
break both.

## 2. What a P-256 break gives an attacker today

Ordered by how bad it is. "Harvest" means data recorded now and opened later.

| # | What the attacker holds | What a P-256 break gives | Harvest? |
|---|---|---|---|
| 1 | Any copy of a vault log and its `VaultPublic`. That includes a stolen device, a device backup (iCloud, Time Machine), a synced file or an exported backup (6.17). | `e` from `E = e·G`, so **every record, file key and backup in that vault**. `x` from `P`, so the wrapped `e` too. | **Yes** |
| 2 | Recorded automatic sync traffic. Its offer is sent in the clear (APP-PROTOCOL "sync"), so the QR secret is not secret. | Session keys from the ephemeral ECDH, so everything sent over that session. | **Yes** |
| 3 | Recorded traffic of a session started from a QR code. | Nothing new, unless the attacker also saw the QR code. The 16-byte QR secret is the HKDF salt (6.2), and it never crosses the network. | Mostly no |
| 4 | A stolen device | The device key's private half from its public half, then the quick store, the vault slots (6.9) and the key share, with no biometrics. | Needs the device |
| 5 | A live position on the network | The ability to forge identity signatures (impersonating a paired device) and to forge retirements (deleting records on other devices). | No, needs a live break |
| 6 | A user's passkeys | The ability to forge ES256 sign-ins. Relying parties set this algorithm (WebAuthn), not Vulti. | No |

Row 1 is the main problem. Encrypting entries to the public key `E` is what
makes adding while locked possible (6.5). It also means anyone holding the
public material and the log can open it once the discrete log on P-256 falls.

## 3. Choices

### 3.1 Algorithms

| Use | Classical half | Post-quantum half |
|---|---|---|
| Encrypting to a vault or a device (replaces ECIES, 6.1) | ECDH | ML-KEM-768 (FIPS 203) |
| Signatures (identity, retirements) | ECDSA | ML-DSA-65 (FIPS 204) |
| Combining the two halves into a key | HKDF-SHA256 over both shared secrets **and** both ciphertexts and public keys | n/a |
| Symmetric | ChaCha20-Poly1305 / XChaCha20-Poly1305, unchanged (256-bit keys are already post-quantum) | n/a |

**Curve for the classical half.** The rule (decided 2026-12-03): **P-256
is never what stands between an attacker and anything.** Every adversarial
function uses P-384, or is hybrid with a post-quantum or symmetric half that
holds on its own if P-256 is broken. Section 3.3 lists every remaining use of
P-256 and why each is allowed.
- **P-384 for every key the core holds in software:** the threshold key `x`,
  the entry key `e`, the retire key, the decoy vault's keys, the seal
  ephemerals and the handshake ephemerals. The NSA still approves P-384, and
  every format changes anyway, so moving costs little extra. The RustCrypto
  `p384` crate has the same API as `p256`.
- **P-256 only where hardware forces it, and never alone:** the identity key
  and the device key. The Secure Enclave, StrongBox and TPM keys are P-256
  (5.1). Each is paired with an ML-DSA or ML-KEM key that holds by itself
  (section 4).

**Parameter sets.** Use ML-KEM-768 and ML-DSA-65, the sets Apple's Secure
Enclave and X-Wing use. CNSA 2.0 asks National Security Systems for 1024 and
87. That would add about 480 bytes per sealed record and 1.3 KB per
signature, and Vulti is not an NSS. This is a decision to make (section 9).

**Rust crates.**
- Use `libcrux-ml-kem`, which is formally verified, and `libcrux-ml-dsa`.
- RustCrypto's `ml-kem` is a pre-release (0.3.0-pre) and its `ml-dsa` is at
  0.1. No independent audit of either was found.
- Pin exact versions and keep the known-answer tests from FIPS 203 and 204
  in `crates/vulti-core/tests`.

### 3.2 Platform post-quantum keys

| Platform | ML-KEM in hardware | ML-DSA in hardware | Fallback |
|---|---|---|---|
| Apple (iOS / macOS 26+) | `SecureEnclave.MLKEM768` | `SecureEnclave.MLDSA65` | none needed. The Enclave has no one-time keys, so ephemerals stay in software. |
| Android 17+ | not exposed to apps | ML-DSA-65 / 87 in Keystore (TEE). StrongBox support is unconfirmed **[unverified]**. | ML-KEM key in software, wrapped under a Keystore AES-256-GCM key that requires user authentication (StrongBox if present) |
| Android ≤ 16 | no | no | Both keys in software, wrapped as above |
| TPM 2.0 v1.85 | ML-KEM | ML-DSA | n/a |
| Older TPM (almost every machine today) | no | no | Both keys in software, sealed to the TPM under the same policy as the device key |

The wrapping key is AES, which is already post-quantum. So a software
post-quantum key at rest is as safe as the hardware gate around it. While in
use it sits in process memory, like the key share today (5.1). That is weaker
than the Enclave on Apple, but malware inside the app is already outside
the threat model (4.2).

### 3.3 Where P-256 remains

Each use of P-256 in the new design, checked against the rule in 3.1. "If
P-256 falls" says what an attacker who can compute discrete logs on P-256
gains from that use alone.

| Use | Why P-256 | If P-256 falls | Allowed because |
|---|---|---|---|
| Identity key, ECDSA (`pairing.rs`) | The only signing curve in the Secure Enclave, StrongBox and most TPMs | Nothing: a handshake also needs the ML-DSA signature | Hardware-forced, hybrid with AND |
| Device key, ECDH: quick tier, vault slots, unsynced notes, share packages, device packages (`quick.rs`, `vaults.rs`, `share.rs`, `device.rs`) | The only key-agreement curve in that hardware | Nothing: each derivation also needs `K_q` or the ML-KEM half (4.1, 4.2) | Hardware-forced, hybrid |
| Software fallbacks of those two keys (Apple, Windows, Linux without the hardware) | One curve per role, so the protocol has no second path | As above | Same as the hardware key they stand in for |
| Hash-to-curve onto P-256 for the quick tier and vault slots | It feeds the P-256 device key | Nothing: the point is a public hash of the input (6.7) | Not a secret; input to a hardware-forced key |
| Shamir shares `k_j` (5.3) | The P-256 scalar field is a 256-bit prime field the code already has | Nothing: this is modular arithmetic, not a curve. No discrete-log assumption is involved, and no point `k·G` is ever formed | No curve is used |
| Passkeys, ES256 (`passkey.rs`) | WebAuthn: the website picks the algorithm, and ES256 is what sites accept | Forged sign-ins to sites, from the public key the site holds. This is true of every passkey, in any app. | **The one exception**, outside Vulti's control. Revisit when WebAuthn and sites take ML-DSA. |

Everything else that uses P-256 today moves to P-384 + ML-KEM / ML-DSA in
version 3:
- the threshold key, the DKG, partials and DLEQ proofs;
- the entry key, records, the backup header and activity cells;
- the retire key;
- the decoy vault's key;
- the emergency share `s_4` and its restore (`emergency::restore_pair`);
- the handshake ephemerals.

## 4. Per-device keys

Every device gains two keys and keeps its P-256 keys:

- **Identity key** = P-256 ECDSA (as now) **+ ML-DSA-65**. A handshake
  signature is valid only if **both** signatures verify. The roster stores
  both public keys (about 2 KB per device).
- **Device key** = P-256 ECDH (as now) **+ ML-KEM-768**, gated on approval
  the same way.

### 4.1 Quick tier and vault slots (6.7, 6.9)

When the device key is created, the device encapsulates to its own ML-KEM
key once and stores the ciphertext `c_q`. Then:

```text
K_q   = ML-KEM.Decaps(device KEM key, c_q)              (one approval, as now)
z_ec  = x( device P-256 key · HashToCurve(input) )      (as now, P-256 hardware)
z_pq  = HMAC-SHA256(K_q, dst || input)
tag   = HKDF(z_ec || z_pq, "vulti/quick/tag/v3")        (likewise key, host-tag, host-key)
```

The vault slot derivation (6.9) does the same with its own DST. With the
P-256 key intact, each lookup still needs one hardware operation per site,
as now. If P-256 falls, a stolen device still needs `K_q`, and getting it
takes the device passcode or biometrics. The cost: during an approval `K_q`
is in app memory and could compute every site's `z_pq`. That only matters
to malware present at the moment of approval, which 10.1 already excludes.

On Android and TPM, a hardware **HMAC** key with user authentication would
keep one hardware operation per site even for the post-quantum half. This
improvement is optional (section 9).

### 4.2 Sealing to a device

`share::seal_to_device` (share packages, unsynced notes) uses the hybrid
seal of section 5.1 to the device's P-256 key and its ML-KEM key.

## 5. Vault keys (version 3)

### 5.1 Hybrid seal (replaces 6.1)

To seal `m` to a hybrid public key `(Q, ek)`:

1. Random `r`, `R = r·G`, `Z = r·Q` (P-384, or P-256 for a device key).
2. `(ct, ss) = ML-KEM.Encaps(ek)`.
3. `k = HKDF-SHA256(salt none, ikm = Z || ss, info = "vulti/seal/v3" ||
   R || ct || Q || SHA-256(ek))`.
4. Output `0x03 || R || ct || ChaCha20-Poly1305(k, nonce 0, m, aad)`.

This adds about 1.1 KB per seal. A record grows from about 33 + n bytes to
about 1.2 KB + n.

### 5.2 Vault secret and what is derived from it

The single random scalar `e` becomes a random 32-byte **vault secret `m`**.
Every vault key is derived from it:

```text
m (32 random bytes)
  ├─ e        = hash_to_scalar_P384("vulti/entry-key/v3", m)  → E = e·G
  ├─ (dk, ek) = ML-KEM.KeyGen(seed = HKDF(m, "vulti/entry-kem/v3", 64 bytes))
  ├─ retire   = ECDSA-P384(HKDF(m, "vulti/retire-ec/v3")) + ML-DSA-65(seed = HKDF(m, "vulti/retire-pq/v3"))
  ├─ author   = HKDF(m, "vulti/author-key/v3")      (HMAC, symmetric, already PQ)
  ├─ local    = HKDF(m, "vulti/local/v3/" || label)
  └─ decoy m  = HKDF(m, "vulti/decoy/v3")           → the decoy vault's keys, derived the same way
```

The decoy vault (6.12) is a vault in its own right, so its keys follow the
same rule. Today its scalar is P-256 and its `E` is public, so a P-256 break
would open the decoy and show it to be one.

- `VaultPublic` v3 = `{E, ek, retire_ec_public, retire_pq_public, wrapped_m}`,
  about 3.3 KB.
- A locked device adds an entry by sealing to `(E, ek)`. Adding while locked
  works as before.

**Retirement batches.** An ML-DSA-65 signature is 3.3 KB, so one per record
would bloat the log. A reconcile signs one **batch** instead: a list of
record ids plus a counter, with both signatures. `VaultLog` stores batches,
and a record is retired when any valid batch lists it.

### 5.3 Wrapping `m`: threshold ECDH plus a Shamir key

No practical threshold ML-KEM exists. Shamir secret sharing itself is
information-theoretic, though: it holds even against a quantum computer.

- Each member `j` gets, as now, its share `s_j` of `x` (P-384, Feldman
  commitments, DLEQ proofs on unlock). It also gets **`k_j`, a 2-of-n Shamir
  share of a random scalar `k`**, over the **P-256** scalar field (32 bytes),
  reusing `lagrange_at_zero::<NistP256>` in `group.rs`. Shamir is secure
  in any field large enough for the secret, so 256 bits is plenty; the
  smaller field keeps the emergency picture at 84 bytes, not 100.
- **No commitments to `k` are ever published.** `k·G` would give `k` away
  under the attack being defended against.
- `wrapped_m = 0x03 || R || ChaCha20-Poly1305(KDF(x·R || k || R || P,
  "vulti/vault-key/v3"), m)`.
- **Unlock:** the companion sends its DLEQ-proved partial `s_j·R`, as now,
  **and** its `k_j`, inside a hybrid session (section 6). The requesting
  device combines both and opens `m`.
- A wrong `k_j` makes the AEAD fail. It cannot be attributed, but with a
  threshold of 2 the requester knows its own share is right.

What the requester learns is `k`, and today it already learns `e`, which
gives more. So this grants nothing new. A captured `k_j` can be reused until
the next rekey, just as a captured partial can be reused until the next
reshare (issue 3).

`KeyShare` gains `pq: Scalar` (32 bytes). It goes wherever `s_j` goes: the
vault slot, the emergency key and the backup.

### 5.4 Rekey: how shares are dealt (replaces DKG and reshare for `k`)

Every flow that deals shares has an unlocked host: setup (the creating
device), Add device, emergency-key export, Make new keys. That host already
holds `m` and could do anything with it, so it acts as a **trusted dealer**:

1. It picks fresh `x'` and `k'`, and keeps or rotates `m` (section 8).
2. It deals `s'_j` with Feldman commitments, as setup does now, and `k'_j`
   with no commitments, to every member, inside hybrid sessions. A member
   that is not present gets its shares sealed to its device's hybrid key
   (section 4.2), delivered at its next sync.
3. It writes the new `wrapped_m` and bumps the epoch.
4. Each member checks its `s'_j` against the commitments. The pair present
   does a test unlock before the old material is deleted.

Old shares become useless because `wrapped_m` changed, not just because the
epoch did. This replaces the two-dealer reshare (6.8) for the new format.
The commitment check in 6.8 that stops a participant from dealing a wrong
share is no longer needed: the dealer is the unlocked host, which the threat
model already trusts (4.2, "compromised device at creation").

## 6. Handshake (replaces part of 6.2)

The ML-KEM ephemeral rides the existing three messages, so there is **no
extra round trip**. The ECDH ephemerals move to **P-384**, because they are
software keys (3.3). The identity keys stay P-256 + ML-DSA.

- **Offer (QR), version 0x02:** the 33-byte identity key is replaced by a
  32-byte `id_fp = SHA-256("vulti/id/v3" || P-256 identity || ML-DSA
  identity)`. The full keys come in-band. On first pairing, the responder
  checks them against `id_fp` from the QR it scanned. The initiator's
  ephemeral is a 49-byte P-384 point. The offer goes from 100 to 115 bytes:
  230 hex characters, and the QR stays in alphanumeric mode.
- **Response:** as now, plus the responder's full identity keys and a fresh
  ML-KEM-768 encapsulation key `ek_r` (software, one-time). `th1` covers them.
  The responder signs `th1` with **both** identity keys.
- **Finish:** the initiator encapsulates to `ek_r` and sends `ct` and its
  full identity keys. It signs `th2 = SHA-256(th1 || ct)` with both keys.
- **Session keys:** `HKDF(salt = QR secret, ikm = ECDH_x (P-384) || ss_kem
  || th2)`.
  The confirm values are derived as now from the pre-KEM keys, and both
  sides also check `th2` through the signatures. Nothing is sent before the
  finish except handshake data.

This fixes row 2 (automatic sync) and adds post-quantum strength to row 3.

**As built (step 2).** The confidentiality half, which is what traffic
recorded today needs:
- **Offer:** version byte 2 || purpose || session id (16) || P-256 identity
  (33) || P-384 ephemeral (49) || QR secret (16). That's 116 bytes; the QR
  text is `VULTI1:` and 232 hex characters, 239 in all.
- **Response:** identity (33) || P-384 ephemeral (49) || ML-KEM-768 key
  (1184) || tag (32) || DER signature. The tag is
  `HKDF(salt = QR secret, x || th1, "vulti/hs2/confirm/r")`, so it is
  checked before the KEM.
- **Finish:** ML-KEM ciphertext (1088) || tag || DER signature.
- **Keys:** the session keys, the initiator's tag and the code come from
  `HKDF(salt = QR secret, x || ss || th2)`, labels `vulti/hs2/…`. A wrong
  ciphertext fails at the initiator's tag.
- **`id_fp` was dropped** (step 3, below): the offer keeps the 33-byte
  P-256 identity, so it is 116 bytes, not the 115 planned above.
- **Compatibility:**
  - `Initiator::new` makes version 2 offers.
  - A responder still answers version 1 offers, until every device has
    updated; then that path can be removed.
  - An older build cannot read a version 2 code. It refuses it as
    malformed, so all of a vault's devices need this build.
  - The FFI API and the app wire protocol are unchanged: the three
    messages are still opaque bytes, now about 2.3 KB more per handshake,
    well under the 1 MB frame limit.

**As built (step 3).** The identity half. Decided 2026-12-03: the
post-quantum private keys are software keys on every platform, kept wrapped
by what already protects that platform's identity key (the apps support
iOS 17, macOS 14 and Android 12, where the hardware has no ML-DSA). Hardware
ML-DSA and ML-KEM can come later.
- **Key:** ML-DSA-65 from `libcrux-ml-dsa` 0.0.12 (pinned), cross-checked
  in tests against RustCrypto `ml-dsa`. The platform keeps the 32-byte seed
  `ξ`; the key pair is regenerated from it to sign. Signatures are hedged
  and use the FIPS 204 context `vulti/id/v3`.
- **Version 3 handshake:** version 2 plus, in the response and the finish,
  the sender's ML-DSA key (1952) and an ML-DSA signature (3309) over the
  same message the ECDSA signature covers. `th1` covers the responder's
  ML-DSA key and `th2` the initiator's, so the code binds both. The offer
  is version 2's with version byte 3: same QR, 239 characters. About 10.5 KB
  more per handshake than version 2.
  - Response: identity (33) || P-384 ephemeral (49) || ML-KEM key (1184) ||
    ML-DSA key (1952) || tag (32) || ML-DSA signature (3309) || DER.
  - Finish: ML-KEM ciphertext (1088) || ML-DSA key (1952) || tag (32) ||
    ML-DSA signature (3309) || DER.
- **`id_fp` dropped:** the offer keeps the P-256 identity and the ML-DSA
  key comes in-band. On first pairing the code covers it; on every later
  session the pin does.
- **Pins:** an identity is 65 bytes of X9.63 P-256, then 1952 of ML-DSA once
  known (2017). A pin with an ML-DSA key needs both signatures, so it is
  refused on version 1 or 2, and a broken P-256 key alone opens nothing. A
  65-byte pin (paired before step 3) still links by ECDSA alone; the
  session's `peer_identity` is then the 2017-byte pin to upgrade to. That
  path is removed after the one-shot migration (section 8).
- **The device key's ML-KEM half** is not built yet. Nothing uses it before
  step 5 (quick tier `K_q`, sealing to a device), so it comes with step 5,
  with the storage policy that needs.

## 7. Other places that change

| Where | Change |
|---|---|
| `seal.rs`, everything that calls it (records, activity cells 6.19, share packages 6.11, backup header 6.17, emergency key payload) | Hybrid seal 5.1 |
| `vault.rs`, `sync.rs` | v3 `VaultPublic`, derivation from `m`, retirement batches |
| `unlock.rs`, `sharing.rs`, `group.rs` | Made generic over the curve (P-384 for the vault); `KeyShare.pq`; trusted-dealer rekey |
| `pairing.rs` | Section 6; roster with two keys per device |
| `quick.rs`, `vaults.rs` | Section 4.1 derivation; store `"v": 3` |
| `emergency.rs`, picture | Body: epoch (4) + P-384 share `s_4` (48) + `k_4` (32) = **84 bytes**, up from 36. The picture itself stays at **160 bits**: under the hidden picture key (SPEC 6.18, branch `worktree-hidden-picture-key`) it holds only a 16-byte key `K` plus a check, and the body is sealed under `K` as sealed-share **format 2**: format byte (also in the AAD) || nonce (12) || ciphertext || tag (16) = 113 bytes, kept on the devices. Format 1 is today's 36-byte body (65 bytes). This is defined in SPEC 6.18 "Sealing" on that branch, spec only so far. The one-device QR code grows to about 400–450 bytes at P-384 (around QR version 20, level M). |
| Apple `DeviceKeys.swift` | Add `SecureEnclave.MLKEM768`, `SecureEnclave.MLDSA65` |
| Android `Keys.kt` | Android 17+: ML-DSA via `KeyPairGenerator`; otherwise software keys wrapped by Keystore AES |
| Desktop `TpmWire.kt`, `WindowsKeys.kt` | v1.85 commands where present, else software keys sealed to the TPM |
| `passkey.rs` | No change. ES256 stays until relying parties accept ML-DSA. |

## 8. Migration of an existing vault

**Decided 2026-12-03: one-shot, then removed.** Every new vault is made
post-quantum, with no upgrade step in the app. The only existing vault is
the owner's own, so it is migrated once by code written for that, after
steps 3–5 are built. Then the migration code is deleted, with every legacy
path: the version 1 handshake responder, P-256 vault and record formats,
quick and slot v2 derivation, and the format 1 emergency key. The app never
offers "Upgrade vault security", never advertises versions in `hello`, and
never keeps the old `e`. The plan below is kept for what a migration must
do; points 0, 4 and the in-app wording do not apply.

Old vaults cannot be fixed in place. Every copy of `E` and `P` that already
exists exposes `e` and `x`, so the vault secret must be **rotated**, not
re-wrapped.

0. **All of a vault's devices run v3-capable code** before any of them
   migrates. Peers advertise this in `hello`. A v2 device cannot read a v3
   vault.
1. **Hybrid handshake first.** It can ship before anything else, and it
   protects everything sent from then on, automatic sync included.
2. **Device keys.** Each device creates its ML-KEM and ML-DSA keys. The new
   identity keys are pinned at the next linked session, signed by the old
   P-256 identity key, which is still trusted today.
3. **"Upgrade vault security"**, in one ceremony at a full unlock:
   - new `m'`, a rekey (5.4) to every member, every record re-sealed to the
     v3 keys, and one retirement batch for every old record;
   - **the emergency key, or both keys of a one-device vault, are made again
     in the same flow.** The old keys hold no `k_j`, so they cannot open a
     v3 vault. Leaving the v1 wrapping in place to keep them working would
     leave row 1 open.
4. **Proposals in flight.** For 90 days the v3 unlocked state also keeps the
   old `e`, inside the `m'` payload, so proposals sealed to the old `E` by a
   device that was offline can still be read. Then it is dropped.
5. **Quick stores and vault slots** are rebuilt and rewritten with the v3
   derivation at each device's next unlock.

**What migration cannot fix:**
- Copies of old vault material made before the upgrade stay open to a
  P-256 break: device backups, exported backups (6.17), old synced files.
- The app should tell the user this and offer to delete old exported
  backups it knows about.
- The old printed or picture emergency keys still open old backups. The app
  should tell the user to destroy them.

## 9. Decisions

Decided 2026-12-03: P-384 for the software classical half, ML-KEM-768 /
ML-DSA-65, libcrux (`libcrux-ml-kem` 0.0.12, pinned). Items 3 and 4 are
still open.

1. **Classical half for software keys:** P-384 (decided).
   P-384 makes the group code generic, but the migration needs a rekey
   either way.
2. **Parameter sets:** ML-KEM-768 / ML-DSA-65 (decided).
3. **Emergency keys must be made again during the upgrade.** This is
   required, not optional. The decision is the wording, and whether to
   block other vault use until it is done.
4. **Android and TPM:** a hardware HMAC for the quick tier's post-quantum
   half (stronger), or the uniform `K_q` design of 4.1 (simpler).
5. **Crates:** libcrux (decided). RustCrypto `ml-kem` is a dev-dependency
   only, as an independent implementation the tests cross-check against.
6. **P-256 only where it is not what stands between an attacker and
   anything** (decided). See 3.1 and 3.3. Records stay on P-384 + ML-KEM.
   The cost was measured on an Apple M5 Max in release builds, before the
   decision:
   - opening a record takes 663 µs instead of 155 µs, so 1,000 records take
     625 ms at unlock instead of 162 ms. Almost all of that is P-384:
     ML-KEM-768 takes 7–9 µs per operation;
   - a record grows by 1,105 bytes, so a short login goes from 298 to about
     1,403 bytes;
   - the hybrid seal adds 258 KB of code to the library;
   - phones have not been measured.

## 10. Order of work

1. The hybrid seal, the KEM combiner and the known-answer tests in the core;
   making the group generic over the curve.
2. The handshake (section 6), all platforms. This can ship by itself.
3. Platform post-quantum identity keys (ML-DSA) and pins with both halves
   (built; the ML-KEM device key moved to step 5).
4. Vault v3: derivation, batches, the `k` shares, rekey, migration,
   re-issuing the emergency key. Built for every vault size: three
   devices, two devices and their key (members 1, 2, 4) and one device
   with its code and key (1, 4, 5, with the code as version 4 and
   `restore_pair_v3` for a restore from a backup). Shares are still dealt
   by the DKG and the two-dealer reshare, with `k` dealt beside them, not
   by the trusted-dealer rekey of 5.4.
5. The ML-KEM device key; quick and slot v3 derivation; sealing to a device.
6. Update `docs/SPEC.md` and `docs/APP-PROTOCOL.md`, then remove this file.

## Sources

- NSA advisory, through F. Valsorda, "What to Make of the NSA Advisory", <https://words.filippo.io/nsa-advisory/>
- Is Crypto Broken Yet, P-256: <https://cipher.fail/ecc-p256/>
- Apple CryptoKit `SecureEnclave.MLKEM768`: <https://developer.apple.com/documentation/cryptokit/secureenclave/mlkem768>; quantum-secure workflows: <https://developer.apple.com/documentation/cryptokit/enhancing-your-app-s-privacy-and-security-with-quantum-secure-workflows>
- Android 17 ML-DSA in Keystore: <https://blog.google/security/security-for-the-quantum-era-implementing-post-quantum-cryptography-in-android/>
- TCG TPM 2.0 v1.85 with ML-KEM and ML-DSA: <https://trustedcomputinggroup.org/new-computing-specification-implements-pqc-measures-to-protect-users-from-quantum-attacks/>
- State of PQC in Rust: <https://www.projecteleven.com/blog/the-state-of-post-quantum-cryptography-in-rust-the-belt-is-vacant>
