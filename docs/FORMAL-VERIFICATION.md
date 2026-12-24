# Proposal for formal verification of Vulti

**Status — proposed.** Keep the production core in Rust. Use Lean 4 to specify and prove the rules of locked sync. Then evaluate Aeneas on one production Rust function. Defer any port to Rattle or Bend2 until a specific component demonstrably benefits from a change of language.

The first question is narrow enough to answer precisely. **Can a peer make an honest, locked receiver discard a live record without valid retirement evidence for that record and vault?** A peer may relay previously signed evidence while locked. The authority comes from the evidence, independent of the sender's current lock state.

## Why Lean first

Vulti already ships a [shared Rust core](../README.md#architecture) through UniFFI. The apps handle sequencing, persistence and platform keys. Rewriting a core function would still leave those boundaries to check. Start with a specification that can survive a change of implementation.

| Option | What we could verify | Decision |
| --- | --- | --- |
| [Lean 4](https://lean-lang.org/doc/reference/latest/Elaboration-and-Compilation/) | Its kernel checks proofs about a model we write. [Aeneas and Charon](https://github.com/AeneasVerif/aeneas) can translate supported Rust into Lean for a separate proof of correspondence. | Choose for the pilot. Keep Lean out of release builds. Translation feasibility for Vulti remains untested. |
| [Rattle](https://github.com/anthropics/rattle) | Contracts on intermediate code with a verified compilation path to modeled x86 Linux execution. The source frontend remains trusted. | Defer. Anthropic describes an unmaintained research preview with known proof holes and advises against production use. The verified target excludes most Vulti clients. |
| [Bend 2](https://github.com/bendlang/bend) | Laws and proofs over a Bend implementation. A small executable policy model is plausible. | Defer. A second model in Bend would need its own link to Rust. Shipping Bend would add a compiler and integration work across every release target. |

Lean's advantage here is the potential to check the Rust we ship. A handwritten model alone leaves a gap in any of these languages. If translation fails, retain the model and tests and report that gap explicitly.

## Already checked: the threshold algebra

The Lean project exists under [`verification/`](../verification/README.md) and holds one finished module. It covers the arithmetic of the threshold vault key, a separate subject from locked sync. Every entry is **model-proved**: a theorem about a model written by hand from the Rust, with no link to the Rust yet.

| File | Models | Proved |
| --- | --- | --- |
| `Lagrange.lean` | `group.rs` `lagrange_at_zero` | The coefficients recover a polynomial's value at zero. |
| `Ids.lean` | `group.rs` `id_scalar` | Distinct, non-zero device ids are distinct, non-zero scalars. |
| `Shamir.lean` | `pq_share.rs` `deal`, `interpolate` | Any `threshold` members recover `k`. With threshold 2, one share says nothing about `k`. |
| `Reshare.lean` | `pq_share.rs` `reshare_part`, `sum` | A reshare keeps the secret, for `k` and for `x`. |
| `Unlock.lean` | `unlock.rs` `partial_unlock`, `combine` | Partials combine to `x·R`. The DLEQ proof is complete and specially sound. |

It builds with Lean 4.21.0 and Mathlib v4.21.0. No file contains `sorry`, and the main theorems depend only on `propext`, `Classical.choice` and `Quot.sound`. These three are the starting allowlist for the `#print axioms` check below.

The module needs no cryptographic assumption and proves no security reduction. Soundness of the hashed-challenge DLEQ proof needs the random-oracle model, and the hybrid seal needs a game-based argument. Both are out of scope here. Feldman commitment checks, FROST signature correctness, the seal and open round trip, and secrecy for thresholds above 2 are open.

## Pilot scope and assumptions

Use [the specification](SPEC.md), [the app protocol](APP-PROTOCOL.md) and [the log implementation](../crates/vulti-core/src/sync.rs) together. Review any disagreement before adopting the implementation's behavior as a requirement.

- Start with an honest receiver, a fixed vault public key and an initially empty or validated log. Allow arbitrary incoming deltas, including omissions, duplicates, reordering and invalid references. A peer can withhold data indefinitely, so convergence requires delivery.
- Treat record and batch identifiers as collision-free within a run. Model valid signatures as an abstract relation binding a vault to the exact batch contents. Assume correct verification and key custody. The model must still check that a retirement names a member of the authorized batch.
- Separate trusted in-memory state from a log loaded off disk. A deserialized cache is not evidence of validation. Trace the load paths and document where the initial invariant is established. If it cannot be established, restrict the theorem to reachable states from an empty log and track reload as an open issue.
- Exclude cryptographic strength, side channels, crash consistency, transport, plaintext reconciliation, user approval and device compromise from this pilot. In particular, preserving a ciphertext record does not prove which login the UI displays.

## The first proof

Model a log as a finite set of live record IDs, a finite set of retired IDs and evidence for each retirement. Require disjoint sets and valid evidence. Define the **logical state** as just the two sets. Different valid batch groupings can represent the same logical state.

The code does not guarantee valid evidence for every state it can hold. `proven_retired` skips a retirement whose value lacks the batch prefix or whose batch is missing, and `apply` treats a missing held batch as smaller than any incoming one. So state the evidence invariant for states reachable from an empty log, and find out separately which loaded logs break it.

`apply` can also replace the batch reference of an ID that is already retired, which can undo the rule that the bigger batch wins. The logical state is unaffected. Every obligation below is about logical state, not about which batches a log holds.

For two valid states of the same vault, define the reference merge as

```text
retired = left.retired ∪ right.retired
live    = (left.live ∪ right.live) ∖ retired
```

Define a second, executable transition that processes a summary and delta with explicit batch references and validation outcomes. Prove the following in Lean.

| Obligation | Success criterion |
| --- | --- |
| Authorization | After any finite sequence of accepted deltas, every newly retired ID has valid evidence for this vault. Every previously live ID that disappears is retired. |
| No resurrection | Once retired, an ID stays retired and cannot become live through replay or a later add. |
| Rejection | Invalid retirement evidence leaves logical state unchanged. Establish separately what remains unchanged on malformed record input. |
| Agreement | Applying the delta computed from an honest sender and receiver summary yields the reference merge of their starting states. |
| Convergence | Reference merge is associative, commutative and idempotent. With no further writes, replicas that receive the same information agree on logical state. |

Prove preservation for one transition first, then induct over traces. Prove the merge laws separately. A proof of set union alone says nothing about which retirement requests the receiver accepts.

### Two implementation details to settle first

1. **Cached batches.** `VaultLog::apply` checks the batch ID and skips repeated signature verification for known IDs. Model the invariant that a cached ID refers to the previously validated contents for this vault. Include a reload test with altered cache contents. Review `proven_retired` separately because it rechecks evidence before signing a merged batch.
2. **One error after metadata updates.** Every `BadRetirement` check in `apply` runs before any mutation. The hex decoding of incoming records is the exception: it runs after `apply` has inserted batches and moved references, and it can return `Malformed`. The live and retired sets are unchanged in that case, and only the batch bookkeeping differs. Test a valid new batch followed by malformed record data, and compare both `summary()` and the complete log before and after the error. Then move the decoding above the first mutation in a separately reviewed Rust change, so that every error is atomic.

These observations come from source inspection. They are test targets, not confirmed security defects.

## Connecting the proofs to production

1. **Build a shared test corpus.** Start from [sync tests](../crates/vulti-core/tests/sync.rs) and [retirement tests](../crates/vulti-core/tests/vault_v3.rs). Use synthetic vaults. Cover replay, stale adds, concurrent writes, wrong-vault evidence, missing batch members, overlapping batches, malformed records and split deltas. Compare the final result of complete split delivery with unsplit delivery. Check safety after each individual part.
2. **Run the same traces in Lean and Rust.** Use symbolic IDs and independently specified evidence outcomes in Lean. Have the Rust harness construct corresponding signed fixtures and map actual IDs back to symbols. Compare acceptance, live IDs and retired IDs after each step. Keep minimized mismatches as regression tests. Never derive the expected verdict from Rust's output.
3. **Try extraction early.** Start with the decision in `VaultLog::add` that prevents a retired ID from returning. Expect the first attempt to block: `add` uses `BTreeMap<String, String>`, `hex` and SHA-2, and Aeneas needs a hand-written Lean model for each external definition. When collections or hashing block translation, isolate a pure decision function called by production Rust. Prove the generated Lean function agrees with the specification for all inputs under explicit preconditions and cannot fail on those inputs. Record which caller checks, data conversions and external functions remain assumed. A proof over a Boolean alone leaves the membership lookup unchecked.
4. **Test the value of extraction.** Require a meaningful second case covering retirement membership and authorization before expanding the approach. If only trivial helpers translate, stop refactoring and keep differential testing. Consider a Rust-native verifier before authorizing a language port.

A successful extraction proof still relies on the Rust translation toolchain and its models of external operations. It does not cover the release compiler, native bindings or platform code.

## Delivery and review

Budget **two engineer-weeks for an initial feasibility decision**, subject to proof experience and tool compatibility. This is a proposed timebox, not an estimate for completing all proofs.

| When | Deliverable | Decision |
| --- | --- | --- |
| Days 1–2 | Reviewed threat model, cache and error characterization tests, first Aeneas translation attempt | Identify unsupported Rust features and settle the error contract. |
| Days 3–5 | Lean state model, reference merge laws and a one-step authorization proof | Have a second reviewer check that the premises do not assume the conclusion. |
| Days 6–10 | Trace induction, differential harness, extraction result and list of remaining assumptions | Continue only if proofs rebuild reproducibly and the harness catches a deliberately introduced behavioral mismatch in a test copy. Record incomplete obligations. |

The Lean project is under `verification/` with a pinned toolchain, a Lake manifest and the threshold algebra module. Add the sync model, its proofs, the trace runner and an assumptions register beside it. Keep test keys and fixtures synthetic. Run a separate CI job on changes to the model, sync implementation, fixtures or translation configuration.

- Build from a clean checkout. Reject unfinished proofs, check theorem dependencies with `#print axioms` against a reviewed allowlist and regenerate translated code from the tested Rust revision.
- Publish a coverage table mapping each theorem to its assumptions, Rust revision, corresponding tests and any translated functions. Mark each claim as model-proved, implementation-proved under stated assumptions, tested or open.
- Require review of changed specifications and assumptions alongside code changes. A green build cannot tell us whether a weakened requirement still protects users.

## Expansion criteria

If the pilot succeeds, take on locked proposals and pending-save approval in `UnlockedVault::reconcile` next. Then model locked retrieval authorization across the Rust and app boundary, followed by unlock and recovery state transitions. Keep cryptographic primitives behind explicit interfaces and retain independent security review.

Revisit a production port only for a small, pure component with a clear assurance gain over verified Rust. Require a maintained toolchain, reviewed trust assumptions, all supported CPU and OS targets, binding and serialization compatibility, measured performance and a rollback plan. Retain the Lean specification as the acceptance criterion.

**Permitted claim after a model-only success** — The Lean model of locked sync preserves retirement authorization under documented assumptions. The Rust implementation was compared against that model on the published traces. Limit any stronger claim to the exact functions and revisions covered by implementation proofs.

**Permitted claim for the threshold algebra today** — The arithmetic of Vulti's threshold key (share recovery, reshare, combining unlock partials and the algebra of the DLEQ proof) is machine-checked in a Lean model. This says nothing yet about the Rust matching that model or about the strength of any primitive.
