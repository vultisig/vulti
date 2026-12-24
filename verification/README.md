# Vulti verification

Machine-checked proofs, in Lean 4 with Mathlib, of the algebra the
threshold vault key rests on. Each file names the Rust it models.

| File | Models | Proves |
|---|---|---|
| `VultiProofs/Lagrange.lean` | `group.rs` `lagrange_at_zero` | The coefficients recover a polynomial's value at zero |
| `VultiProofs/Ids.lean` | `group.rs` `id_scalar` | Distinct device ids are distinct, non-zero scalars |
| `VultiProofs/Shamir.lean` | `pq_share.rs` `deal`, `interpolate` | Any `threshold` members recover `k`; with threshold 2, one share says nothing about `k` |
| `VultiProofs/Reshare.lean` | `pq_share.rs` `reshare_part`, `sum` | A reshare keeps the secret |
| `VultiProofs/Unlock.lean` | `unlock.rs` `partial_unlock`, `combine` | Partials combine to `x·R`; the DLEQ proof is complete and specially sound |

## What this does and does not show

These are theorems about a model written by hand from the Rust. They need
no cryptographic assumption. They do not show that:

- the Rust matches the model (that takes Aeneas or hax, or shared test
  vectors);
- the primitives are hard to break (ECDH, ML-KEM, HKDF, the AEAD);
- the hashed-challenge DLEQ proof is sound (random-oracle model), or the
  hybrid seal is secure if either half holds (a game-based reduction).

Not done yet: Feldman commitment checks, FROST signature correctness, the
seal/open round-trip, secrecy for thresholds above 2.

## Build

Needs [elan](https://github.com/leanprover/elan). From this folder:

```bash
lake exe cache get
```

```bash
lake build
```

The first command fetches Mathlib's prebuilt files (several GB). A build
that ends without errors means every theorem is checked. No file may
contain `sorry` or add an `axiom`.
