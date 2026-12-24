import VultiProofs.Lagrange

/-!
# Threshold unlock

Models `crates/vulti-core/src/unlock.rs` (docs/PQ-HYBRID.md 5.3).

The curve group is taken as a vector space `G` over its scalar field `F`,
which is what a group of prime order is. `B` is the generator, `R` the
wrapper's ephemeral point.

* `combine_partials`: the partials `s_j • R`, weighted by the Lagrange
  coefficients, add up to `x • R` with `x` never assembled.
* `dleq_complete`: an honest proof passes both checks of `combine`.
* `dleq_extract`: two accepting proofs with the same commitments and
  different challenges give one scalar `w` with `VS = w • B` and
  `point = w • R`. This is special soundness, the algebraic core of the
  claim that an accepted partial was made with the member's own share.
  Turning it into soundness of the hashed-challenge proof needs the
  random-oracle model, which is not modelled here.
-/

open Polynomial

namespace Vulti

variable {F : Type*} [Field F] {ι : Type*} [DecidableEq ι]
variable {G : Type*} [AddCommGroup G] [Module F G]

/-- **Partials combine to `x • R`.** `f` is the sharing polynomial of `x`:
member `i` holds `f.eval (x i)` and sends `f.eval (x i) • R`. -/
theorem combine_partials {s : Finset ι} {x : ι → F} (hx : Set.InjOn x s)
    (f : F[X]) (hf : f.degree < s.card) (R : G) :
    ∑ i ∈ s, lagrangeAtZero s x i • (f.eval (x i) • R) = f.eval 0 • R := by
  simp_rw [smul_smul]
  rw [← Finset.sum_smul, interpolate_at_zero hx f hf]

/-- An honest prover's answer `s = k + c·secret` passes both checks. -/
theorem dleq_complete (B R : G) (secret k c : F) :
    (k + c * secret) • B = k • B + c • (secret • B) ∧
    (k + c * secret) • R = k • R + c • (secret • R) := by
  constructor <;> rw [add_smul, mul_smul]

private theorem extract {B V A : G} {c c' s s' : F} (hc : c ≠ c')
    (h : s • B = A + c • V) (h' : s' • B = A + c' • V) :
    V = ((s - s') / (c - c')) • B := by
  have hsub : (s - s') • B = (c - c') • V := by
    rw [sub_smul, sub_smul, h, h']
    abel
  rw [div_eq_inv_mul, mul_smul, hsub, smul_smul,
    inv_mul_cancel₀ (sub_ne_zero.mpr hc), one_smul]

/-- **Special soundness.** Two accepting transcripts that share the
commitments `A1`, `A2` and differ in the challenge give the same discrete
log for the verification share and for the partial. -/
theorem dleq_extract {B R VS P A1 A2 : G} {c c' s s' : F} (hc : c ≠ c')
    (h1 : s • B = A1 + c • VS) (h1' : s' • B = A1 + c' • VS)
    (h2 : s • R = A2 + c • P) (h2' : s' • R = A2 + c' • P) :
    VS = ((s - s') / (c - c')) • B ∧ P = ((s - s') / (c - c')) • R :=
  ⟨extract hc h1 h1', extract hc h2 h2'⟩

end Vulti
